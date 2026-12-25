package app.pi.bridge.studio

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.webkit.WebView
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated secondary-process bootstrap for `:studio_chunk_N` render workers.
 *
 * Isolates WebView data directories via [WebView.setDataDirectorySuffix] ONLY inside
 * `:studio_chunk_*` processes so the main app process keeps zero WebView cold-start overhead.
 */
internal object StudioChunkWorkerInit {
    const val WORKER_PROCESS_PREFIX = ":studio_chunk_"

    fun initIfWorkerProcess(app: Application): Boolean {
        val procName = currentProcessName().orEmpty()
        val markerIdx = procName.indexOf(WORKER_PROCESS_PREFIX)
        if (markerIdx < 0) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val suffix = procName.substring(markerIdx + 1).replace(Regex("[^a-zA-Z0-9._-]"), "_")
            if (suffix.isNotEmpty()) {
                runCatching { WebView.setDataDirectorySuffix(suffix) }
            }
        }
        return true
    }

    private fun currentProcessName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching { Application.getProcessName() }.getOrNull()
        }
        return runCatching {
            File("/proc/self/cmdline").readText(Charsets.US_ASCII).trimEnd('\u0000', ' ', '\n')
        }.getOrNull()
    }
}

/**
 * Lightweight remote chunk render worker bound to its own `:studio_chunk_N` process.
 *
 * Executes a single video-only frame chunk (`omitAudio = true`, `forceNoBFrames = true`,
 * `requireHardwarePresentation = true`) with its own UI thread, Chromium renderer process,
 * VirtualDisplay, and hardware MediaCodec encoder.
 */
@OptIn(UnstableApi::class)
abstract class StudioChunkWorkerService : Service() {

    private val activeJobRef = AtomicReference<MediaJobManager.JobHandle?>(null)
    private val activeThreadRef = AtomicReference<Thread?>(null)

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                StudioChunkParallelizer.MSG_RUN_CHUNK -> {
                    val replyTo = msg.replyTo ?: return
                    val data = msg.data ?: return
                    startChunk(data, replyTo)
                }
                StudioChunkParallelizer.MSG_CANCEL -> {
                    activeJobRef.get()?.cancel()
                    activeThreadRef.get()?.interrupt()
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        cancelActive()
        stopSelf()
        return false
    }

    override fun onDestroy() {
        cancelActive()
        super.onDestroy()
    }

    private fun cancelActive() {
        activeJobRef.get()?.cancel()
        activeThreadRef.get()?.interrupt()
    }

    private fun startChunk(data: Bundle, replyTo: Messenger) {
        val specPath = data.getString(StudioChunkParallelizer.KEY_SPEC_PATH).orEmpty()
        val baseDirPath = data.getString(StudioChunkParallelizer.KEY_BASE_DIR_PATH).orEmpty()
        val capturedCwd = data.getString(StudioChunkParallelizer.KEY_CAPTURED_CWD)?.ifBlank { null }
        val outputPath = data.getString(StudioChunkParallelizer.KEY_OUTPUT_PATH).orEmpty()
        val chunkIndex = data.getInt(StudioChunkParallelizer.KEY_CHUNK_INDEX, 0)
        val startFrame = data.getInt(StudioChunkParallelizer.KEY_START_FRAME, 0)
        val frameCount = data.getInt(StudioChunkParallelizer.KEY_FRAME_COUNT, 0)
        val offsetMs = data.getLong(StudioChunkParallelizer.KEY_OFFSET_MS, 0L)
        val durationMs = data.getLong(StudioChunkParallelizer.KEY_DURATION_MS, 0L)
        val previewMode = data.getBoolean(StudioChunkParallelizer.KEY_PREVIEW_MODE, false)

        val workerThread = Thread({
            val job = MediaJobManager.create("studio_chunk_$chunkIndex")
            activeJobRef.set(job)
            var lastPct = -1
            val progressThread = Thread({
                while (!Thread.currentThread().isInterrupted && activeJobRef.get() === job) {
                    val pct = runCatching { job.toJson().optInt("progress", 0) }.getOrDefault(0)
                    if (pct != lastPct) {
                        lastPct = pct
                        runCatching {
                            replyTo.send(Message.obtain(null, StudioChunkParallelizer.MSG_PROGRESS, chunkIndex, pct))
                        }
                    }
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "PiChunkProgress-$chunkIndex").apply {
                isDaemon = true
                start()
            }

            try {
                val specFile = File(specPath)
                if (!specFile.isFile) {
                    throw IllegalStateException("Missing chunk spec file: $specPath")
                }
                val spec = JSONObject(specFile.readText(Charsets.UTF_8))
                val outFile = File(outputPath).apply { parentFile?.mkdirs() }
                val baseDir = baseDirPath.takeIf { it.isNotBlank() }?.let { File(it) }
                MediaPathResolver.withRequestCwd(applicationContext, capturedCwd) {
                    val compiled = PiStudioEngine.compileAndPlan(
                        context = applicationContext,
                        spec = spec,
                        previewMode = previewMode,
                    )
                    PiStudioEngine.executeChunkRender(
                        context = applicationContext,
                        ir = compiled.ir,
                        plan = compiled.plan,
                        baseDir = baseDir ?: compiled.baseDir,
                        outFile = outFile,
                        startFrame = startFrame,
                        frameCount = frameCount,
                        offsetMs = offsetMs,
                        durationMs = durationMs,
                        requireHardwarePresentation = true,
                        job = job,
                    )
                }
                runCatching {
                    replyTo.send(Message.obtain(null, StudioChunkParallelizer.MSG_DONE, chunkIndex, 0))
                }
            } catch (t: Throwable) {
                val hwUnavailable = hasCause(t, StudioGpuEffects.HardwarePresentationUnavailableException::class.java)
                val errMsg = t.message ?: t.javaClass.simpleName
                val msg = Message.obtain(null, StudioChunkParallelizer.MSG_ERROR, chunkIndex, 0).apply {
                    this.data = Bundle().apply {
                        putString(StudioChunkParallelizer.KEY_ERROR_MESSAGE, errMsg)
                        putBoolean(StudioChunkParallelizer.KEY_HW_UNAVAILABLE, hwUnavailable)
                    }
                }
                runCatching { replyTo.send(msg) }
            } finally {
                if (activeJobRef.get() === job) {
                    activeJobRef.set(null)
                }
                progressThread.interrupt()
                if (activeThreadRef.get() === Thread.currentThread()) {
                    activeThreadRef.set(null)
                }
            }
        }, "PiChunkWorker-$chunkIndex")
        activeThreadRef.set(workerThread)
        workerThread.start()
    }

    private fun hasCause(t: Throwable, type: Class<out Throwable>): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 12) {
            if (type.isInstance(cur)) return true
            cur = cur.cause
            depth++
        }
        return false
    }
}

class StudioChunkWorkerService1 : StudioChunkWorkerService()
class StudioChunkWorkerService2 : StudioChunkWorkerService()
class StudioChunkWorkerService3 : StudioChunkWorkerService()
