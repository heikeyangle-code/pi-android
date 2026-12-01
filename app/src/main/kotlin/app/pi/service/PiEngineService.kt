package app.pi.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pi.MainActivity
import app.pi.PiApplication
import app.pi.R
import app.pi.bridge.MediaJobManager
import app.pi.i18n.PiStrings

/**
 * Keeps a running turn or background native media/GPU render job alive.
 *
 * Why this exists: a pi turn (or hardware Media3 / AGSL / WebView video export) is
 * CPU/GPU-bound. With the screen off, Android suspends background execution or reaps the
 * process tree. This foreground service acquires a WakeLock while work or media jobs are
 * active and renders a live progress notification (using Android 16 `Notification.ProgressStyle`
 * where supported) with one-tap Cancel / Stop controls.
 */
class PiEngineService : Service() {

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var foregroundStarted: Boolean = false
    private val wakeLockLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (PiEngineLifecyclePolicy.startCommand(intent?.action, systemRestart = intent == null)) {
            PiEngineLifecyclePolicy.StartCommand.StopEngine -> {
                if (!foregroundStarted) {
                    runCatching { startForegroundWithNotification() }
                }
                MediaJobManager.cancelAllActive()
                stopEngineAndSelf()
            }
            PiEngineLifecyclePolicy.StartCommand.CancelMediaJobs -> {
                if (!foregroundStarted) {
                    runCatching { startForegroundWithNotification() }
                }
                MediaJobManager.cancelAllActive()
                activeMediaJob = MediaJobManager.activeSnapshot()
                if (!engineRequestsForeground && !desiredWorkActive && activeMediaJob == null) {
                    stopServiceOnlyInternal()
                } else {
                    applyCombinedState()
                }
            }
            PiEngineLifecyclePolicy.StartCommand.MediaJobUpdate -> {
                if (activeMediaJob == null && !engineRequestsForeground && !desiredWorkActive) {
                    if (!foregroundStarted) {
                        runCatching { startForegroundWithNotification() }
                    }
                    stopServiceOnlyInternal()
                } else {
                    startForegroundWithNotification()
                }
            }
            PiEngineLifecyclePolicy.StartCommand.StartEngine -> {
                engineRequestsForeground = true
                startForegroundWithNotification()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val active = desiredWorkActive || activeMediaJob != null
        if (active) acquireWakeLock() else releaseWakeLock()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            type,
        )
        foregroundStarted = true
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopServiceOnlyInternal()
    }

    private fun buildNotification(): Notification {
        val mediaJob = activeMediaJob
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, PiEngineService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (mediaJob != null) {
            val cancelJobs = PendingIntent.getService(
                this,
                2,
                Intent(this, PiEngineService::class.java).setAction(ACTION_CANCEL_MEDIA_JOBS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val title = PiStrings.get(R.string.media_job_title)
            val stageLabel = formatMediaStageLabel(mediaJob)
            val progress = mediaJob.progress.coerceIn(0, 100)
            val indeterminate = progress <= 0 && mediaJob.stage == "queued"
            val text = if (mediaJob.activeCount > 1) {
                PiStrings.get(R.string.media_job_text_multi, stageLabel, progress, mediaJob.activeCount - 1)
            } else {
                PiStrings.get(R.string.media_job_text, stageLabel, progress)
            }

            if (Build.VERSION.SDK_INT >= 36) {
                val style = Notification.ProgressStyle()
                    .addProgressSegment(Notification.ProgressStyle.Segment(100))
                    .setStyledByProgress(true)
                if (indeterminate) {
                    style.setProgressIndeterminate(true)
                } else {
                    style.setProgress(progress)
                }
                val builder = Notification.Builder(this, PiApplication.CHANNEL_ENGINE)
                    .setSmallIcon(R.drawable.ic_launcher_monochrome)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(open)
                    .setStyle(style)
                    .addAction(
                        Notification.Action.Builder(
                            null,
                            PiStrings.get(R.string.action_cancel_jobs),
                            cancelJobs,
                        ).build(),
                    )
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (engineRequestsForeground || desiredWorkActive) {
                    builder.addAction(
                        Notification.Action.Builder(
                            null,
                            PiStrings.get(R.string.action_stop),
                            stop,
                        ).build(),
                    )
                }
                return builder.build()
            }

            val compat = NotificationCompat.Builder(this, PiApplication.CHANNEL_ENGINE)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setProgress(100, progress, indeterminate)
                .addAction(0, PiStrings.get(R.string.action_cancel_jobs), cancelJobs)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            if (engineRequestsForeground || desiredWorkActive) {
                compat.addAction(0, PiStrings.get(R.string.action_stop), stop)
            }
            return compat.build()
        }

        val runningTasks = if (desiredWorkActive) 1 else 0
        return NotificationCompat.Builder(this, PiApplication.CHANNEL_ENGINE)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(PiStrings.get(R.string.engine_running_title))
            .setContentText(PiStrings.get(R.string.engine_running_text, runningTasks))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, PiStrings.get(R.string.action_stop), stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun formatMediaStageLabel(snapshot: MediaJobManager.ActiveJobSnapshot): String {
        val kindLabel = when (snapshot.kind) {
            "video_compose" -> "Video"
            "gpu_agsl_video" -> "AGSL"
            "gpu_web_video" -> "WebGPU/Canvas"
            "extract_frames" -> "Frames"
            "shizuku_exec" -> "Shizuku"
            else -> snapshot.kind
        }
        return if (snapshot.stage.isNotBlank() && snapshot.stage != snapshot.kind) {
            "$kindLabel · ${snapshot.stage}"
        } else {
            kindLabel
        }
    }

    /** Re-post the current live notification. */
    fun updateNotification() {
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun applyCombinedState() {
        val active = desiredWorkActive || activeMediaJob != null
        if (active) acquireWakeLock() else releaseWakeLock()
        updateNotification()
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockLock) {
            if (wakeLock?.isHeld == true) return
            val power = getSystemService(PowerManager::class.java) ?: return
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun stopEngineAndSelf() {
        engineRequestsForeground = false
        desiredWorkActive = false
        PiEngineController.stop()
        stopServiceOnlyInternal()
    }

    /** Stop the foreground service and release WakeLock WITHOUT stopping the engine process. */
    private fun stopServiceOnlyInternal() {
        releaseWakeLock()
        val stopBlock = {
            if (!foregroundStarted) {
                runCatching { startForegroundWithNotification() }
            }
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopBlock()
        } else {
            mainHandler.post(stopBlock)
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
            wakeLock = null
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        instance = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = PiEngineLifecyclePolicy.ACTION_STOP
        const val ACTION_CANCEL_MEDIA_JOBS = PiEngineLifecyclePolicy.ACTION_CANCEL_MEDIA_JOBS
        const val ACTION_MEDIA_JOB_UPDATE = PiEngineLifecyclePolicy.ACTION_MEDIA_JOB_UPDATE

        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "pi:engine"
        private val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

        @Volatile
        private var instance: PiEngineService? = null

        /** Latest requested engine WakeLock/work state. */
        @Volatile
        private var desiredWorkActive: Boolean = false

        /** Whether the engine ViewModel currently requests foreground protection (keepAlive / turn / boot). */
        @Volatile
        private var engineRequestsForeground: Boolean = false

        /** Latest snapshot of active native media/GPU jobs, or null when none are running. */
        @Volatile
        private var activeMediaJob: MediaJobManager.ActiveJobSnapshot? = null

        /** Whether the service exists right now. */
        fun isRunning(): Boolean = instance != null

        fun reportWork(active: Boolean) {
            desiredWorkActive = active
            instance?.applyCombinedState()
        }

        /**
         * Keeps the foreground service and WakeLock active whenever any native media/GPU render job
         * is running, updating the notification progress bar in real time, and releasing protection
         * automatically once the last job completes (if the engine itself is idle).
         */
        fun reportMediaJob(context: Context, snapshot: MediaJobManager.ActiveJobSnapshot?) {
            activeMediaJob = snapshot
            val live = instance
            if (snapshot != null) {
                if (live != null) {
                    live.applyCombinedState()
                } else {
                    runCatching {
                        ContextCompat.startForegroundService(
                            context.applicationContext,
                            Intent(context.applicationContext, PiEngineService::class.java)
                                .setAction(ACTION_MEDIA_JOB_UPDATE),
                        )
                    }
                }
            } else if (live != null) {
                if (!engineRequestsForeground && !desiredWorkActive) {
                    live.stopServiceOnlyInternal()
                } else {
                    live.applyCombinedState()
                }
            }
        }

        /** Stop the foreground service + WakeLock ONLY (never kills the engine process). */
        fun stopServiceOnly() {
            engineRequestsForeground = false
            desiredWorkActive = false
            val live = instance ?: return
            if (activeMediaJob != null) {
                // Keep foreground protection alive until in-flight native media jobs finish.
                live.applyCombinedState()
            } else {
                live.stopServiceOnlyInternal()
            }
        }

        /** Stop the service **and the engine it exists for**, if it is running. */
        fun stopIfRunning() {
            engineRequestsForeground = false
            desiredWorkActive = false
            instance?.stopEngineAndSelf()
        }

        fun isWakeLockHeld(): Boolean = instance?.wakeLock?.isHeld == true
    }
}
