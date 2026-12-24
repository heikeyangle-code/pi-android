package app.pi.bridge.studio

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated secondary-process render worker for [StudioParallelRenderer].
 *
 * Each concrete subclass (`StudioRenderWorkerService1..4`) is bound to its own
 * `android:process=":studio_worker_N"` in `AndroidManifest.xml`, giving each parallel chunk
 * an independent UI main thread, independent Chromium renderer process (isolated via
 * `WebView.setDataDirectorySuffix` in `PiApplication.onCreate`), and independent hardware
 * `MediaCodec` video encoder.
 */
@OptIn(UnstableApi::class)
abstract class StudioRenderWorkerService : Service() {

    private val activeJobRef = AtomicReference<MediaJobManager.JobHandle?>(null)
    private val workerThreadRef = AtomicReference<Thread?>(null)

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                StudioParallelRenderer.MSG_START_SEGMENT -> {
                    val replyTo = msg.replyTo ?: return
                    val data = msg.data ?: return
                    startSegmentAsync(data, replyTo)
                }
                StudioParallelRenderer.MSG_CANCEL -> {
                    activeJobRef.get()?.cancel()
                    workerThreadRef.get()?.interrupt()
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        activeJobRef.get()?.cancel()
        workerThreadRef.get()?.interrupt()
        stopSelf()
        return false
    }

    override fun onDestroy() {
        activeJobRef.get()?.cancel()
        workerThreadRef.get()?.interrupt()
        super.onDestroy()
    }

    private fun startSegmentAsync(data: Bundle, replyTo: Messenger) {
        val specPath = data.getString(StudioParallelRenderer.KEY_SPEC_PATH).orEmpty()
        val baseDirPath = data.getString(StudioParallelRenderer.KEY_BASE_DIR_PATH).orEmpty()
        val capturedCwd = data.getString(StudioParallelRenderer.KEY_CAPTURED_CWD)?.ifBlank { null }
        val outputPath = data.getString(StudioParallelRenderer.KEY_OUTPUT_PATH).orEmpty()
        val segmentOffsetMs = data.getLong(StudioParallelRenderer.KEY_SEGMENT_OFFSET_MS, 0L)
        val segmentDurationMs = data.getLong(StudioParallelRenderer.KEY_SEGMENT_DURATION_MS, 0L)
        val previewMode = data.getBoolean(StudioParallelRenderer.KEY_PREVIEW_MODE, false)
        val workerIndex = data.getInt(StudioParallelRenderer.KEY_WORKER_INDEX, 0)

        val thread = Thread({
            val tempFiles = Collections.synchronizedList(ArrayList<File>())
            val job = MediaJobManager.create("studio_worker_$workerIndex")
            activeJobRef.set(job)
            var lastReportedPct = -1

            // Forward worker progress snapshots to coordinator without flooding Binder.
            val progressPoller = Thread({
                while (!Thread.currentThread().isInterrupted && activeJobRef.get() === job) {
                    val pct = runCatching { job.toJson().optInt("progress", 0) }.getOrDefault(0)
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        runCatching {
                            replyTo.send(
                                Message.obtain(
                                    null,
                                    StudioParallelRenderer.MSG_PROGRESS,
                                    workerIndex,
                                    pct,
                                ),
                            )
                        }
                    }
                    try {
                        Thread.sleep(300L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "PiStudioWorkerProgress-$workerIndex").apply {
                isDaemon = true
                start()
            }

            try {
                val appCtx = applicationContext
                val specFile = File(specPath)
                if (!specFile.isFile) {
                    throw IllegalStateException("Worker $workerIndex missing spec file: $specPath")
                }
                val spec = JSONObject(specFile.readText(Charsets.UTF_8))
                val outFile = File(outputPath).apply { parentFile?.mkdirs() }

                MediaPathResolver.withRequestCwd(appCtx, capturedCwd) {
                    val compiled = PiStudioEngine.compileAndPlan(appCtx, spec, previewMode = previewMode)
                    val baseDir = baseDirPath.takeIf { it.isNotBlank() }?.let { File(it) } ?: compiled.baseDir
                    var renderedDirect = false
                    if (StudioDirectHtmlEncoder.isEligible(
                            ir = compiled.ir,
                            plan = compiled.plan,
                            container = PiMuxerFactory.OutputContainer.MP4,
                            spec = spec,
                        )
                    ) {
                        try {
                            StudioDirectHtmlEncoder.renderToMp4(
                                context = appCtx,
                                ir = compiled.ir,
                                plan = compiled.plan,
                                baseDir = baseDir,
                                outFile = outFile,
                                job = job,
                                progressMin = 0,
                                progressMax = 100,
                                segmentOffsetMs = segmentOffsetMs,
                                segmentDurationMs = segmentDurationMs,
                                omitAudio = true,
                            )
                            renderedDirect = true
                        } catch (_: StudioDirectHtmlEncoder.DirectHtmlUnavailableException) {
                            // Fall back seamlessly to Media3 hardware pipeline.
                        }
                    }
                    if (!renderedDirect) {
                        val composition = StudioMedia3Pipeline.buildMedia3Composition(
                            context = appCtx,
                            ir = compiled.ir,
                            plan = compiled.plan,
                            baseDir = baseDir,
                            container = PiMuxerFactory.OutputContainer.MP4,
                            tempFiles = tempFiles,
                            frameTap = null,
                            segmentOffsetMs = segmentOffsetMs,
                            segmentDurationMs = segmentDurationMs,
                            omitAudio = true,
                        )
                        StudioMedia3Pipeline.runTransformerSync(
                            context = appCtx,
                            composition = composition,
                            ir = compiled.ir,
                            plan = compiled.plan,
                            container = PiMuxerFactory.OutputContainer.MP4,
                            outFile = outFile,
                            job = job,
                            progressMin = 0,
                            progressMax = 100,
                            omitAudio = true,
                        )
                    }
                }

                runCatching {
                    replyTo.send(Message.obtain(null, StudioParallelRenderer.MSG_DONE, workerIndex, 100))
                }
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                runCatching {
                    val msg = Message.obtain(null, StudioParallelRenderer.MSG_ERROR, workerIndex, 0).apply {
                        this.data = Bundle().apply {
                            putString(StudioParallelRenderer.KEY_ERROR_MESSAGE, "Worker $workerIndex: $errMsg")
                        }
                    }
                    replyTo.send(msg)
                }
            } finally {
                activeJobRef.compareAndSet(job, null)
                workerThreadRef.compareAndSet(Thread.currentThread(), null)
                progressPoller.interrupt()
                val snapshot = synchronized(tempFiles) { ArrayList(tempFiles) }
                for (f in snapshot) runCatching { if (f.exists()) f.delete() }
            }
        }, "PiStudioWorker-$workerIndex").apply {
            isDaemon = true
        }
        workerThreadRef.set(thread)
        thread.start()
    }
}

class StudioRenderWorkerService1 : StudioRenderWorkerService()
class StudioRenderWorkerService2 : StudioRenderWorkerService()
class StudioRenderWorkerService3 : StudioRenderWorkerService()
class StudioRenderWorkerService4 : StudioRenderWorkerService()
