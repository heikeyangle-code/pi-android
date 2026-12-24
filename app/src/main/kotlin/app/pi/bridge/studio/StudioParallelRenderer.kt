package app.pi.bridge.studio

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multi-process isolated WebView parallel chunk renderer for Tier-2 HyperFrames HTML videos.
 *
 * Why multi-process instead of multi-WebView in one process:
 * - Android WebView binds every in-process WebView to a single UI main thread and a single
 *   Chromium renderer process. Spawning 2–3 isolated worker processes (`:studio_worker_1..4`),
 *   each with its own `WebView.setDataDirectorySuffix(...)`, gives every chunk its own UI thread,
 *   Chromium renderer process, VirtualDisplay, and hardware `MediaCodec` encoder.
 * - Zero component migration: all 461 HyperFrames HTML/CSS/SVG/GSAP/Lottie/Three.js components
 *   run unmodified.
 * - Zero audio seams: workers emit video-only MP4 chunks; the coordinator splices video tracks
 *   losslessly (`MediaExtractor` + `MediaMuxer`, zero re-encode) and muxes the full continuous
 *   audio timeline in a single Media3 pass.
 */
@OptIn(UnstableApi::class)
internal object StudioParallelRenderer {

    const val MAX_WORKERS = 4
    const val DEFAULT_MAX_AUTO_WORKERS = 3
    const val MIN_DURATION_FOR_2_WORKERS_MS = 4_500L
    const val WARM_MIN_DURATION_FOR_2_WORKERS_MS = 3_000L
    const val MIN_DURATION_FOR_3_WORKERS_MS = 15_000L
    const val WARM_WORKER_IDLE_TTL_MS = 45_000L

    private const val RAM_RESERVE_BYTES = 600L * 1024L * 1024L
    private const val RAM_PER_WORKER_BYTES = 350L * 1024L * 1024L

    // IPC message codes between coordinator and StudioRenderWorkerService
    internal const val MSG_START_SEGMENT = 1
    internal const val MSG_CANCEL = 2
    internal const val MSG_PROGRESS = 3
    internal const val MSG_DONE = 4
    internal const val MSG_ERROR = 5

    internal const val KEY_SPEC_PATH = "specPath"
    internal const val KEY_BASE_DIR_PATH = "baseDirPath"
    internal const val KEY_CAPTURED_CWD = "capturedCwd"
    internal const val KEY_OUTPUT_PATH = "outputPath"
    internal const val KEY_SEGMENT_OFFSET_MS = "segmentOffsetMs"
    internal const val KEY_SEGMENT_DURATION_MS = "segmentDurationMs"
    internal const val KEY_PREVIEW_MODE = "previewMode"
    internal const val KEY_WORKER_INDEX = "workerIndex"
    internal const val KEY_PROGRESS = "progress"
    internal const val KEY_ERROR_MESSAGE = "errorMessage"

    internal data class RenderSegment(
        val index: Int,
        val startFrame: Int,
        val endFrame: Int,
        val offsetMs: Long,
        val durationMs: Long,
    )

    internal class ParallelDispatchUnavailableException(message: String, cause: Throwable? = null) :
        RuntimeException(message, cause)

    private val workerServiceClasses: List<Class<out StudioRenderWorkerService>> = listOf(
        StudioRenderWorkerService1::class.java,
        StudioRenderWorkerService2::class.java,
        StudioRenderWorkerService3::class.java,
        StudioRenderWorkerService4::class.java,
    )

    private class WarmWorkerSlot(
        val workerIndex: Int,
        val serviceClass: Class<out StudioRenderWorkerService>,
        val readyLatch: CountDownLatch = CountDownLatch(1),
    ) {
        lateinit var connection: ServiceConnection
        @Volatile var messenger: Messenger? = null
        @Volatile var connected: Boolean = false
        @Volatile var alive: Boolean = true
        @Volatile var inUse: Boolean = false
        @Volatile var disconnectCallback: ((String) -> Unit)? = null
    }

    private val warmPoolLock = Any()
    private val warmSlots = arrayOfNulls<WarmWorkerSlot>(MAX_WORKERS)
    private val idleReaperExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "PiStudioWarmWorkerReaper").apply { isDaemon = true }
    }
    private var idleReaperFuture: ScheduledFuture<*>? = null

    /**
     * Returns true if at least [minCount] isolated worker processes are currently bound and warm.
     */
    internal fun hasWarmWorkers(minCount: Int = 2): Boolean = synchronized(warmPoolLock) {
        var count = 0
        for (slot in warmSlots) {
            if (slot != null && slot.alive && slot.connected && slot.messenger != null) {
                count++
            }
        }
        count >= minCount
    }

    /**
     * Unbinds and releases all idle or cached warm worker processes immediately (e.g. on trimMemory or idle TTL).
     */
    internal fun releaseWarmWorkers(context: Context) {
        val appCtx = context.applicationContext
        val toUnbind = ArrayList<ServiceConnection>()
        synchronized(warmPoolLock) {
            idleReaperFuture?.cancel(false)
            idleReaperFuture = null
            for (i in warmSlots.indices) {
                val slot = warmSlots[i] ?: continue
                if (!slot.inUse) {
                    slot.alive = false
                    slot.connected = false
                    slot.messenger = null
                    slot.disconnectCallback = null
                    warmSlots[i] = null
                    toUnbind.add(slot.connection)
                }
            }
        }
        for (conn in toUnbind) {
            runCatching { appCtx.unbindService(conn) }
        }
    }

    private fun scheduleIdleRelease(appCtx: Context) {
        synchronized(warmPoolLock) {
            idleReaperFuture?.cancel(false)
            idleReaperFuture = idleReaperExecutor.schedule(
                { releaseWarmWorkers(appCtx) },
                WARM_WORKER_IDLE_TTL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun acquireWarmSlot(
        appCtx: Context,
        workerIndex: Int,
        onDisconnect: (String) -> Unit,
    ): WarmWorkerSlot {
        var staleConn: ServiceConnection? = null
        val slot = synchronized(warmPoolLock) {
            idleReaperFuture?.cancel(false)
            idleReaperFuture = null
            val existing = warmSlots[workerIndex]
            if (existing != null && existing.alive && !existing.inUse) {
                existing.inUse = true
                existing.disconnectCallback = onDisconnect
                return existing
            }
            if (existing != null && !existing.inUse) {
                staleConn = existing.connection
                warmSlots[workerIndex] = null
            }
            val serviceClass = workerServiceClasses[workerIndex]
            val created = WarmWorkerSlot(workerIndex, serviceClass).apply {
                inUse = true
                disconnectCallback = onDisconnect
            }
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        created.alive = false
                        created.connected = false
                        created.messenger = null
                        created.readyLatch.countDown()
                        created.disconnectCallback?.invoke("Worker $workerIndex returned null binder")
                        return
                    }
                    created.messenger = Messenger(service)
                    created.connected = true
                    created.readyLatch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    created.alive = false
                    created.connected = false
                    created.messenger = null
                    created.readyLatch.countDown()
                    created.disconnectCallback?.invoke("Worker $workerIndex disconnected unexpectedly")
                }

                override fun onBindingDied(name: ComponentName?) {
                    created.alive = false
                    created.connected = false
                    created.messenger = null
                    created.readyLatch.countDown()
                    created.disconnectCallback?.invoke("Worker $workerIndex process died")
                }
            }
            created.connection = conn
            warmSlots[workerIndex] = created
            created
        }
        staleConn?.let { runCatching { appCtx.unbindService(it) } }
        val intent = Intent(appCtx, slot.serviceClass)
        val bound = runCatching {
            appCtx.bindService(intent, slot.connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)
        if (!bound) {
            synchronized(warmPoolLock) {
                slot.alive = false
                slot.inUse = false
                slot.disconnectCallback = null
                if (warmSlots[workerIndex] === slot) warmSlots[workerIndex] = null
            }
            runCatching { appCtx.unbindService(slot.connection) }
            throw ParallelDispatchUnavailableException("Unable to bind ${slot.serviceClass.simpleName}")
        }
        return slot
    }

    private fun releaseWarmSlot(appCtx: Context, slot: WarmWorkerSlot, keepWarm: Boolean) {
        var connToUnbind: ServiceConnection? = null
        synchronized(warmPoolLock) {
            slot.disconnectCallback = null
            slot.inUse = false
            if (!keepWarm || !slot.alive || !slot.connected) {
                slot.alive = false
                slot.connected = false
                slot.messenger = null
                if (warmSlots[slot.workerIndex] === slot) {
                    warmSlots[slot.workerIndex] = null
                }
                connToUnbind = slot.connection
            }
        }
        connToUnbind?.let { runCatching { appCtx.unbindService(it) } }
    }

    /**
     * Computes exact frame-aligned, contiguous, non-overlapping time slices covering `[0, durationMs]`.
     */
    internal fun planSegments(
        durationMs: Long,
        fps: Int,
        workerCount: Int,
    ): List<RenderSegment> {
        val safeDur = durationMs.coerceAtLeast(1L)
        val safeFps = fps.coerceIn(1, 240)
        val totalFrames = max(1, ((safeDur.toDouble() * safeFps.toDouble()) / 1000.0).roundToInt())
        val effectiveWorkers = workerCount.coerceIn(1, min(MAX_WORKERS, totalFrames))
        if (effectiveWorkers <= 1) {
            return listOf(
                RenderSegment(
                    index = 0,
                    startFrame = 0,
                    endFrame = totalFrames,
                    offsetMs = 0L,
                    durationMs = safeDur,
                ),
            )
        }

        val out = ArrayList<RenderSegment>(effectiveWorkers)
        var prevEndMs = 0L
        for (i in 0 until effectiveWorkers) {
            val startFrame = (i * totalFrames) / effectiveWorkers
            val endFrame = ((i + 1) * totalFrames) / effectiveWorkers
            val startMs = if (i == 0) 0L else prevEndMs
            val endMs = if (i == effectiveWorkers - 1) {
                safeDur
            } else {
                ((endFrame.toLong() * 1000L + (safeFps / 2L)) / safeFps.toLong())
                    .coerceIn(startMs + 1L, safeDur - (effectiveWorkers - 1 - i))
            }
            val segDur = (endMs - startMs).coerceAtLeast(1L)
            out.add(
                RenderSegment(
                    index = i,
                    startFrame = startFrame,
                    endFrame = endFrame,
                    offsetMs = startMs,
                    durationMs = segDur,
                ),
            )
            prevEndMs = startMs + segDur
        }
        return out
    }

    /**
     * Recommends the optimal number of isolated multi-process WebView workers.
     *
     * Purely deterministic and JVM-testable (all device/OS inputs can be injected).
     */
    internal fun recommendIsolatedWorkers(
        tier: StudioTimelineIr.RenderTier,
        durationMs: Long,
        hasVideoClips: Boolean,
        container: PiMuxerFactory.OutputContainer,
        hasTargetSizeBudget: Boolean = false,
        hasResumeSource: Boolean = false,
        deterministic: Boolean = true,
        requestedWorkers: Int = 0,
        availableRamBytes: Long = -1L,
        cpuCores: Int = Runtime.getRuntime().availableProcessors(),
        apiLevel: Int = Build.VERSION.SDK_INT,
        warmWorkersReady: Boolean = hasWarmWorkers(),
        workersCanUseHardwarePresentation: Boolean = true,
    ): Int {
        // WebView.setDataDirectorySuffix requires Android 9 (API 28).
        if (apiLevel < Build.VERSION_CODES.P) return 1
        if (!deterministic) return 1
        if (tier != StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES) return 1
        if (hasVideoClips) return 1
        if (container != PiMuxerFactory.OutputContainer.MP4) return 1
        if (hasTargetSizeBudget || hasResumeSource) return 1

        val explicit = requestedWorkers.coerceIn(0, MAX_WORKERS)
        if (explicit == 1) return 1
        // Secondary worker processes have no foreground Activity; without overlay permission,
        // Android WindowManager cannot attach a hardware Presentation there and WebView would
        // degrade to slow CPU software rendering. Stay on single-process hardware EGL unless
        // overlay permission is granted or the caller explicitly requested parallel workers.
        if (explicit == 0 && !workersCanUseHardwarePresentation) return 1

        val minFor2 = if (warmWorkersReady) WARM_MIN_DURATION_FOR_2_WORKERS_MS else MIN_DURATION_FOR_2_WORKERS_MS
        val durationTarget = when {
            explicit >= 2 -> if (durationMs >= 1_500L) explicit else 1
            durationMs < minFor2 -> 1
            durationMs < MIN_DURATION_FOR_3_WORKERS_MS -> 2
            else -> DEFAULT_MAX_AUTO_WORKERS
        }
        if (durationTarget <= 1) return 1

        val cpuCap = when {
            cpuCores < 4 -> 1
            cpuCores < 6 -> 2
            explicit >= 4 && cpuCores >= 8 -> 4
            else -> DEFAULT_MAX_AUTO_WORKERS
        }

        val ramCap = if (availableRamBytes > 0L) {
            val usable = (availableRamBytes - RAM_RESERVE_BYTES).coerceAtLeast(0L)
            (1 + (usable / RAM_PER_WORKER_BYTES).toInt()).coerceIn(1, MAX_WORKERS)
        } else {
            MAX_WORKERS
        }

        return minOf(durationTarget, cpuCap, ramCap).coerceIn(1, MAX_WORKERS)
    }

    /**
     * Secondary `:studio_worker_N` processes have no foreground Activity; they can only host a
     * hardware-accelerated VirtualDisplay `Presentation` when `SYSTEM_ALERT_WINDOW` is granted.
     */
    internal fun canWorkersUseHardwarePresentation(context: Context): Boolean = runCatching {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(context.applicationContext)
    }.getOrDefault(false)

    internal fun queryAvailableRamBytes(context: Context): Long = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return -1L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.lowMemory) 0L else info.availMem
    }.getOrDefault(-1L)

    /**
     * Executes a multi-process parallel Tier-2 render:
     * 1. Dispatches `N` frame-aligned video-only segments to isolated `:studio_worker_1..N` services.
     * 2. Splices the resulting video-only MP4 chunks losslessly (`MediaExtractor` + `MediaMuxer`).
     * 3. If audio tracks exist, runs a single zero-video-reencode Media3 passthrough pass to mux
     *    the continuous full-timeline audio cleanly.
     */
    internal fun renderParallelToMp4(
        context: Context,
        spec: JSONObject,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        capturedCwd: String?,
        previewMode: Boolean,
        workerCount: Int,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
        tempFiles: MutableList<File>,
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        val segments = planSegments(ir.durationMs, ir.fps, workerCount)
        if (segments.size <= 1) {
            throw ParallelDispatchUnavailableException("Segment count collapsed to 1")
        }

        val appCtx = context.applicationContext
        val workDir = File(appCtx.cacheDir, "studio_parallel/${job.id}_${System.nanoTime()}").apply { mkdirs() }
        val specFile = File(workDir, "spec.json")
        specFile.writeText(spec.toString(), Charsets.UTF_8)

        val chunkFiles = segments.map { seg -> File(workDir, "chunk_${seg.index}.mp4") }
        val ipcThread = HandlerThread("PiStudioParallelIpc").apply { start() }
        val progressPerWorker = AtomicIntegerArray(segments.size)
        val doneLatch = CountDownLatch(segments.size)
        val completedFlags = AtomicBooleanArrayCompat(segments.size)
        val firstError = AtomicReference<Throwable?>(null)
        val cancelled = AtomicBoolean(job.isCancelled)
        val workerMessengers = arrayOfNulls<Messenger>(segments.size)
        val acquiredSlots = ArrayList<WarmWorkerSlot>(segments.size)
        var keepWorkersWarm = false

        fun cancelAllWorkers() {
            for (i in workerMessengers.indices) {
                val remote = workerMessengers[i] ?: continue
                runCatching { remote.send(Message.obtain(null, MSG_CANCEL)) }
            }
        }

        fun failAll(err: Throwable) {
            if (firstError.compareAndSet(null, err)) {
                cancelAllWorkers()
                for (i in 0 until segments.size) {
                    if (completedFlags.markDone(i)) {
                        doneLatch.countDown()
                    }
                }
            }
        }

        job.addCancelHook {
            cancelled.set(true)
            failAll(DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render")))
        }

        val replyHandler = object : Handler(ipcThread.looper) {
            override fun handleMessage(msg: Message) {
                val workerIdx = msg.arg1
                when (msg.what) {
                    MSG_PROGRESS -> {
                        if (workerIdx in 0 until segments.size) {
                            val pct = msg.arg2.coerceIn(0, 100)
                            progressPerWorker.set(workerIdx, pct)
                            var sum = 0
                            for (i in 0 until segments.size) sum += progressPerWorker.get(i)
                            val avg = sum / segments.size
                            val mapped = 5 + (avg * 83 / 100)
                            job.updateProgress(mapped.coerceIn(5, 88), "tier2_parallel_${segments.size}x")
                        }
                    }
                    MSG_DONE -> {
                        if (workerIdx in 0 until segments.size) {
                            progressPerWorker.set(workerIdx, 100)
                            if (completedFlags.markDone(workerIdx)) {
                                doneLatch.countDown()
                            }
                        }
                    }
                    MSG_ERROR -> {
                        val errMsg = msg.data?.getString(KEY_ERROR_MESSAGE).orEmpty().ifBlank {
                            "Worker $workerIdx 渲染失败"
                        }
                        failAll(ParallelDispatchUnavailableException(errMsg))
                    }
                }
            }
        }
        val replyMessenger = Messenger(replyHandler)

        try {
            if (cancelled.get()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }

            // Acquire or bind all worker slots first so cold starts happen concurrently.
            for (seg in segments) {
                val slot = acquireWarmSlot(appCtx, seg.index) { reason ->
                    if (!completedFlags.isDone(seg.index) && !cancelled.get()) {
                        failAll(ParallelDispatchUnavailableException(reason))
                    }
                }
                acquiredSlots.add(slot)
            }

            // Wait for connections and dispatch segments.
            for (seg in segments) {
                val slot = acquiredSlots[seg.index]
                if (!slot.connected && !slot.readyLatch.await(15, TimeUnit.SECONDS)) {
                    throw ParallelDispatchUnavailableException("Worker ${seg.index} bind timed out (15s)")
                }
                val remote = slot.messenger
                    ?: throw ParallelDispatchUnavailableException("Worker ${seg.index} binder unavailable")
                workerMessengers[seg.index] = remote
                if (cancelled.get() || firstError.get() != null) {
                    runCatching { remote.send(Message.obtain(null, MSG_CANCEL)) }
                    break
                }
                val startMsg = Message.obtain(null, MSG_START_SEGMENT).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putString(KEY_SPEC_PATH, specFile.absolutePath)
                        putString(KEY_BASE_DIR_PATH, baseDir?.absolutePath.orEmpty())
                        putString(KEY_CAPTURED_CWD, capturedCwd.orEmpty())
                        putString(KEY_OUTPUT_PATH, chunkFiles[seg.index].absolutePath)
                        putLong(KEY_SEGMENT_OFFSET_MS, seg.offsetMs)
                        putLong(KEY_SEGMENT_DURATION_MS, seg.durationMs)
                        putBoolean(KEY_PREVIEW_MODE, previewMode)
                        putInt(KEY_WORKER_INDEX, seg.index)
                    }
                }
                try {
                    remote.send(startMsg)
                } catch (t: Throwable) {
                    slot.alive = false
                    failAll(ParallelDispatchUnavailableException("Failed to dispatch segment ${seg.index}: ${t.message}", t))
                }
            }

            val finished = try {
                doneLatch.await(15, TimeUnit.MINUTES)
            } catch (ie: InterruptedException) {
                cancelled.set(true)
                cancelAllWorkers()
                Thread.currentThread().interrupt()
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "并行渲染被中断，任务已中止。", stage = "render"))
            }

            if (!finished) {
                cancelled.set(true)
                cancelAllWorkers()
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "并行视频渲染超时。", stage = "render"))
            }
            firstError.get()?.let { throw it }
            if (cancelled.get()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }

            for (cf in chunkFiles) {
                if (!cf.isFile || cf.length() <= 128L) {
                    throw ParallelDispatchUnavailableException("Worker chunk missing or empty: ${cf.name}")
                }
            }

            val hasAudio = StudioMedia3Pipeline.hasOutputAudio(ir, plan)
            job.updateProgress(90, "splicing_chunks")
            if (!hasAudio) {
                spliceVideoChunksToMp4(chunkFiles, outFile, ir.fps)
            } else {
                val splicedVideo = File(workDir, "spliced_video.mp4")
                spliceVideoChunksToMp4(chunkFiles, splicedVideo, ir.fps)
                job.updateProgress(92, "muxing_audio")
                muxSplicedVideoWithContinuousAudio(
                    context = appCtx,
                    splicedVideoFile = splicedVideo,
                    ir = ir,
                    plan = plan,
                    baseDir = baseDir,
                    outFile = outFile,
                    job = job,
                )
            }
            job.updateProgress(96, "finalizing")

            keepWorkersWarm = true
            return extractVerifyFramesIfRequested(appCtx, outFile, verifyTimesMs, job)
        } finally {
            for (slot in acquiredSlots) {
                releaseWarmSlot(appCtx, slot, keepWarm = keepWorkersWarm)
            }
            if (keepWorkersWarm) {
                scheduleIdleRelease(appCtx)
            }
            runCatching { ipcThread.quitSafely() }
            runCatching { workDir.deleteRecursively() }
        }
    }

    /**
     * Losslessly concatenates video-only MP4 chunks into a single MP4 with strictly monotonic PTS.
     * Zero re-encoding: copies encoded NAL packets directly via `MediaExtractor` + `MediaMuxer`.
     */
    internal fun spliceVideoChunksToMp4(
        chunkFiles: List<File>,
        outFile: File,
        fps: Int,
    ) {
        require(chunkFiles.isNotEmpty()) { "chunkFiles must not be empty" }
        if (chunkFiles.size == 1) {
            chunkFiles.first().copyTo(outFile, overwrite = true)
            return
        }
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()

        val frameDurationUs = (1_000_000L / fps.coerceIn(1, 240).toLong()).coerceAtLeast(1_000L)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var outVideoTrack = -1
        var expectedMime: String? = null
        var expectedW = -1
        var expectedH = -1
        var runningOffsetUs = 0L
        var lastWrittenPtsUs = -1L
        var buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            for ((chunkIdx, chunkFile) in chunkFiles.withIndex()) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(chunkFile.absolutePath)
                    var videoTrackIdx = -1
                    var videoFormat: MediaFormat? = null
                    for (t in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(t)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (mime.startsWith("video/")) {
                            videoTrackIdx = t
                            videoFormat = fmt
                            break
                        }
                    }
                    if (videoTrackIdx < 0 || videoFormat == null) {
                        throw ParallelDispatchUnavailableException("Chunk $chunkIdx contains no video track")
                    }
                    val mime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
                    val w = if (videoFormat.containsKey(MediaFormat.KEY_WIDTH)) videoFormat.getInteger(MediaFormat.KEY_WIDTH) else -1
                    val h = if (videoFormat.containsKey(MediaFormat.KEY_HEIGHT)) videoFormat.getInteger(MediaFormat.KEY_HEIGHT) else -1

                    if (!muxerStarted) {
                        expectedMime = mime
                        expectedW = w
                        expectedH = h
                        if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                            runCatching { muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION)) }
                        }
                        outVideoTrack = muxer.addTrack(videoFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (mime != expectedMime || w != expectedW || h != expectedH) {
                        throw ParallelDispatchUnavailableException(
                            "Chunk $chunkIdx format mismatch: $mime ${w}x${h} vs $expectedMime ${expectedW}x${expectedH}",
                        )
                    }

                    val maxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                    } else {
                        0
                    }
                    if (maxInput > buffer.capacity()) {
                        buffer = ByteBuffer.allocateDirect(maxInput)
                    }

                    extractor.selectTrack(videoTrackIdx)
                    var chunkFirstPtsUs = -1L
                    var chunkMaxPtsUs = -1L

                    while (true) {
                        buffer.clear()
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break

                        val sampleFlags = extractor.sampleFlags
                        val isCodecConfig = (sampleFlags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isCodecConfig) {
                            val rawPtsUs = extractor.sampleTime.coerceAtLeast(0L)
                            if (chunkFirstPtsUs < 0L) chunkFirstPtsUs = rawPtsUs
                            if (rawPtsUs > chunkMaxPtsUs) chunkMaxPtsUs = rawPtsUs

                            var adjustedPtsUs = runningOffsetUs + (rawPtsUs - chunkFirstPtsUs)
                            if (adjustedPtsUs <= lastWrittenPtsUs) {
                                adjustedPtsUs = lastWrittenPtsUs + 1L
                            }
                            lastWrittenPtsUs = adjustedPtsUs

                            var muxFlags = 0
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                            }
                            bufferInfo.offset = 0
                            bufferInfo.size = sampleSize
                            bufferInfo.presentationTimeUs = adjustedPtsUs
                            bufferInfo.flags = muxFlags
                            muxer.writeSampleData(outVideoTrack, buffer, bufferInfo)
                        }
                        extractor.advance()
                    }

                    if (chunkFirstPtsUs >= 0L && chunkMaxPtsUs >= chunkFirstPtsUs) {
                        val chunkSpanUs = (chunkMaxPtsUs - chunkFirstPtsUs) + frameDurationUs
                        runningOffsetUs = max(runningOffsetUs + chunkSpanUs, lastWrittenPtsUs + frameDurationUs)
                    }
                } finally {
                    runCatching { extractor.release() }
                }
            }
        } catch (t: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw t
        } finally {
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }

    /**
     * Muxes the losslessly spliced video track (zero video re-encode via Media3 passthrough)
     * with the continuous full-timeline audio tracks so audio has zero splice seams.
     */
    internal fun muxSplicedVideoWithContinuousAudio(
        context: Context,
        splicedVideoFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ) {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val videoItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(splicedVideoFile)))
            .setRemoveAudio(true)
            .build()
        sequences.add(
            EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                .addItem(videoItem)
                .build(),
        )
        StudioMedia3Pipeline.appendAudioTrackSequences(context, ir, baseDir, sequences)

        val compBuilder = Composition.Builder(sequences)
        val audioProcs = if (ir.audioEffects.isNotEmpty()) {
            StudioMedia3Effects.buildAudioProcessors(ir.audioEffects)
        } else {
            emptyList()
        }
        if (audioProcs.isNotEmpty()) {
            compBuilder.setEffects(Effects(audioProcs, emptyList()))
        }

        val passthroughPlan = plan.copy(
            tier = StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH,
            passthrough = StudioSmartPlanner.PassthroughDecision(
                canTransmuxVideo = true,
                canTransmuxAudio = false,
                canSmartTrim = false,
                reason = "parallel_video_transmux_continuous_audio",
            ),
        )
        StudioMedia3Pipeline.runTransformerSync(
            context = context,
            composition = compBuilder.build(),
            ir = ir,
            plan = passthroughPlan,
            container = PiMuxerFactory.OutputContainer.MP4,
            outFile = outFile,
            job = job,
            progressMin = 92,
            progressMax = 96,
        )
    }

    internal fun extractVerifyFramesIfRequested(
        context: Context,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        if (verifyTimesMs.isEmpty() || !outFile.isFile) return emptyList()
        val tapDir = File(context.cacheDir, "studio_verify/${job.id}").apply { mkdirs() }
        val targets = verifyTimesMs.distinct().sorted()
        val extracted = StudioStillAndPdfRenderer.extractVerifyFramesBatch(context, outFile, targets, maxWidth = 480)
        val out = ArrayList<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>(targets.size)
        for ((idx, reqMs) in targets.withIndex()) {
            val bmp = extracted[reqMs] ?: continue
            try {
                val targetW = min(bmp.width, 480).coerceAtLeast(64)
                val targetH = ((bmp.height.toDouble() * targetW) / bmp.width.coerceAtLeast(1).toDouble())
                    .roundToInt().coerceAtLeast(64)
                val scaled = if (bmp.width == targetW && bmp.height == targetH) {
                    bmp
                } else {
                    android.graphics.Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                }
                val f = File(tapDir, "verify_${idx}_${reqMs}ms.jpg")
                java.io.FileOutputStream(f).use { fos -> scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos) }
                if (scaled !== bmp) scaled.recycle()
                out.add(
                    StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame(
                        requestedMs = reqMs,
                        actualMs = reqMs,
                        file = f,
                        width = targetW,
                        height = targetH,
                    ),
                )
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }
        return out
    }

    private class AtomicBooleanArrayCompat(size: Int) {
        private val arr = AtomicIntegerArray(size)
        fun markDone(index: Int): Boolean = arr.compareAndSet(index, 0, 1)
        fun isDone(index: Int): Boolean = arr.get(index) != 0
    }
}
