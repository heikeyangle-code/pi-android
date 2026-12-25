package app.pi.bridge.studio

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.webkit.WebView
import app.pi.bridge.MediaPathResolver
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated out-of-process worker service for parallel direct HTML chunk encoding.
 *
 * Each worker runs in its own Linux process (`:studio_worker_1`, `:studio_worker_2`) with its own
 * Chromium WebView data directory suffix, own VirtualDisplay (`TYPE_PRIVATE_PRESENTATION`, zero
 * special permission), own EGL14 context, and own hardware VPU MediaCodec instance.
 */
abstract class StudioHtmlChunkWorkerService(
    private val workerIndex: Int,
) : Service() {

    private val cancelled = AtomicBoolean(false)
    private val activeThread = AtomicReference<Thread?>(null)
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("studio_w$workerIndex") }
        }
        messenger = Messenger(IncomingHandler(this))
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        cancelled.set(true)
        activeThread.getAndSet(null)?.interrupt()
        super.onDestroy()
    }

    private fun handleEncodeChunk(data: Bundle, replyTo: Messenger?) {
        cancelled.set(false)
        val workerThread = Thread(
            {
                try {
                    val htmlPath = data.getString(KEY_HTML_PATH)
                        ?: throw IllegalArgumentException("Missing htmlPath")
                    val outPath = data.getString(KEY_OUT_PATH)
                        ?: throw IllegalArgumentException("Missing outPath")
                    val htmlFile = File(htmlPath)
                    val html = htmlFile.readText(Charsets.UTF_8)
                    val baseDir = data.getString(KEY_BASE_DIR)?.takeIf { it.isNotBlank() }?.let { File(it) }
                    val maxB = data.getInt(KEY_MAX_B_FRAMES, -1).takeIf { it >= 0 }

                    val params = StudioDirectHtmlEncoder.EncodeParams(
                        html = html,
                        baseDir = baseDir,
                        authoredWidth = data.getInt(KEY_AUTHORED_W, 1080),
                        authoredHeight = data.getInt(KEY_AUTHORED_H, 1920),
                        width = data.getInt(KEY_WIDTH, 1080),
                        height = data.getInt(KEY_HEIGHT, 1920),
                        fps = data.getInt(KEY_FPS, 30),
                        durationMs = data.getLong(KEY_DURATION_MS, 3000L),
                        startFrame = data.getInt(KEY_START_FRAME, 0),
                        endFrame = data.getInt(KEY_END_FRAME, 1),
                        videoMime = data.getString(KEY_VIDEO_MIME) ?: "video/avc",
                        bitrateBps = data.getInt(KEY_BITRATE_BPS, 6_000_000),
                        iFrameIntervalSec = data.getFloat(KEY_IFRAME_SEC, 2.0f),
                        maxBFrames = maxB,
                        bgColorArgb = data.getInt(KEY_BG_COLOR, Color.BLACK),
                        outputFile = File(outPath),
                        usePrivatePresentationType = true,
                        requestCwd = data.getString(KEY_REQUEST_CWD),
                        isCancelled = { cancelled.get() },
                        onProgress = { rendered, total ->
                            runCatching {
                                replyTo?.send(Message.obtain(null, MSG_PROGRESS, rendered, total))
                            }
                        },
                    )
                    val res = StudioDirectHtmlEncoder.encodeChunk(applicationContext, params)
                    runCatching {
                        replyTo?.send(Message.obtain(null, MSG_DONE, res.renderedFrames, res.skippedRepaintFrames))
                    }
                } catch (t: Throwable) {
                    runCatching {
                        val errMsg = Message.obtain(null, MSG_ERROR).apply {
                            this.data = Bundle().apply {
                                putString(KEY_ERROR, t.message ?: t.javaClass.simpleName)
                            }
                        }
                        replyTo?.send(errMsg)
                    }
                }
            },
            "PiStudioHtmlWorker-$workerIndex",
        ).apply {
            isDaemon = true
        }
        activeThread.set(workerThread)
        workerThread.start()
    }

    private fun handleCancel() {
        cancelled.set(true)
        activeThread.get()?.interrupt()
    }

    private class IncomingHandler(
        private val service: StudioHtmlChunkWorkerService,
    ) : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_ENCODE_CHUNK -> service.handleEncodeChunk(Bundle(msg.data), msg.replyTo)
                MSG_CANCEL -> service.handleCancel()
                else -> super.handleMessage(msg)
            }
        }
    }

    companion object {
        internal const val MSG_ENCODE_CHUNK = 1
        internal const val MSG_CANCEL = 2
        internal const val MSG_PROGRESS = 10
        internal const val MSG_DONE = 11
        internal const val MSG_ERROR = 12

        internal const val KEY_HTML_PATH = "html_path"
        internal const val KEY_BASE_DIR = "base_dir"
        internal const val KEY_AUTHORED_W = "authored_w"
        internal const val KEY_AUTHORED_H = "authored_h"
        internal const val KEY_WIDTH = "width"
        internal const val KEY_HEIGHT = "height"
        internal const val KEY_FPS = "fps"
        internal const val KEY_DURATION_MS = "duration_ms"
        internal const val KEY_START_FRAME = "start_frame"
        internal const val KEY_END_FRAME = "end_frame"
        internal const val KEY_VIDEO_MIME = "video_mime"
        internal const val KEY_BITRATE_BPS = "bitrate_bps"
        internal const val KEY_IFRAME_SEC = "iframe_sec"
        internal const val KEY_MAX_B_FRAMES = "max_b_frames"
        internal const val KEY_BG_COLOR = "bg_color"
        internal const val KEY_OUT_PATH = "out_path"
        internal const val KEY_REQUEST_CWD = "request_cwd"
        internal const val KEY_ERROR = "error"
    }
}

class StudioHtmlChunkWorkerService1 : StudioHtmlChunkWorkerService(workerIndex = 1)

class StudioHtmlChunkWorkerService2 : StudioHtmlChunkWorkerService(workerIndex = 2)

/**
 * Coordinates single- or multi-process direct HTML encoding across the main process (chunk 0)
 * and up to 2 isolated worker processes (`:studio_worker_1`, `:studio_worker_2`), then losslessly
 * stitches chunks via [StudioChunkRemuxer.concatMp4Chunks].
 *
 * If any remote worker fails (e.g. an OEM rejects `TYPE_PRIVATE_PRESENTATION` in a service),
 * its chunk is seamlessly re-encoded locally in the main process without throwing away completed work.
 */
internal object StudioHtmlChunkCoordinator {

    internal data class ParallelEncodeOutcome(
        val workersUsed: Int,
        val renderedFrames: Int,
    )

    fun encodeVideoTrack(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        videoMime: String,
        bitrateBps: Int,
        workerCount: Int,
        outputFile: File,
        tempFiles: MutableList<File>,
        requestCwd: String? = MediaPathResolver.currentRequestCwd(),
        isCancelled: () -> Boolean = { false },
        onProgress: (renderedFrames: Int, totalFrames: Int) -> Unit = { _, _ -> },
    ): ParallelEncodeOutcome {
        val html = ir.assembledHtml
            ?: throw IllegalArgumentException("assembledHtml is required for direct HTML encode")
        val totalFrames = StudioDirectHtmlEncoder.computeTotalFrames(ir.durationMs, ir.fps)
        val iFrameSec = ir.iFrameIntervalSec ?: 2.0f
        val safeWorkers = workerCount.coerceIn(1, 3)

        if (safeWorkers == 1) {
            val res = StudioDirectHtmlEncoder.encodeChunk(
                context = context,
                params = StudioDirectHtmlEncoder.EncodeParams(
                    html = html,
                    baseDir = baseDir,
                    authoredWidth = ir.authoredWidth,
                    authoredHeight = ir.authoredHeight,
                    width = ir.width,
                    height = ir.height,
                    fps = ir.fps,
                    durationMs = ir.durationMs,
                    startFrame = 0,
                    endFrame = totalFrames,
                    videoMime = videoMime,
                    bitrateBps = bitrateBps,
                    iFrameIntervalSec = iFrameSec,
                    maxBFrames = ir.maxBFrames,
                    bgColorArgb = ir.backgroundColorArgb,
                    outputFile = outputFile,
                    usePrivatePresentationType = false,
                    requestCwd = requestCwd,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                ),
            )
            return ParallelEncodeOutcome(workersUsed = 1, renderedFrames = res.renderedFrames)
        }

        val ranges = StudioHardwareOptimizer.splitFrameRanges(totalFrames, safeWorkers)
        if (ranges.size <= 1) {
            return encodeVideoTrack(
                context = context,
                ir = ir,
                baseDir = baseDir,
                videoMime = videoMime,
                bitrateBps = bitrateBps,
                workerCount = 1,
                outputFile = outputFile,
                tempFiles = tempFiles,
                requestCwd = requestCwd,
                isCancelled = isCancelled,
                onProgress = onProgress,
            )
        }

        val runTag = "html_par_${System.nanoTime()}"
        val workDir = File(context.cacheDir, "studio_chunks").apply { mkdirs() }
        val htmlTempFile = File(workDir, "${runTag}.html").apply {
            writeText(html, Charsets.UTF_8)
        }
        synchronized(tempFiles) { tempFiles.add(htmlTempFile) }

        val chunkFiles = ranges.indices.map { idx ->
            File(workDir, "${runTag}_c$idx.mp4").also { f ->
                synchronized(tempFiles) { tempFiles.add(f) }
            }
        }
        val chunkProgress = AtomicIntegerArray(ranges.size)
        fun reportAggregatedProgress() {
            var sum = 0
            for (i in 0 until chunkProgress.length()) sum += chunkProgress.get(i)
            onProgress(sum.coerceAtMost(totalFrames), totalFrames)
        }

        val remoteWorkerClasses = listOf(
            StudioHtmlChunkWorkerService1::class.java,
            StudioHtmlChunkWorkerService2::class.java,
        )
        val chunkErrors = arrayOfNulls<Throwable>(ranges.size)
        val remoteSuccessCount = AtomicIntegerArray(ranges.size)
        val pool = Executors.newFixedThreadPool(ranges.size) { r ->
            Thread(r, "PiStudioChunkCoord").apply { isDaemon = true }
        }
        val allDone = CountDownLatch(ranges.size)

        try {
            // Launch remote workers for chunks 1..N-1
            for (chunkIdx in 1 until ranges.size) {
                val range = ranges[chunkIdx]
                val outChunk = chunkFiles[chunkIdx]
                val svcClass = remoteWorkerClasses[chunkIdx - 1]
                pool.submit {
                    try {
                        runRemoteChunk(
                            context = context,
                            serviceClass = svcClass,
                            htmlFile = htmlTempFile,
                            baseDir = baseDir,
                            ir = ir,
                            range = range,
                            videoMime = videoMime,
                            bitrateBps = bitrateBps,
                            iFrameSec = iFrameSec,
                            outputFile = outChunk,
                            requestCwd = requestCwd,
                            isCancelled = isCancelled,
                            onChunkProgress = { rendered ->
                                chunkProgress.set(chunkIdx, rendered)
                                reportAggregatedProgress()
                            },
                        )
                        remoteSuccessCount.set(chunkIdx, 1)
                    } catch (t: Throwable) {
                        chunkErrors[chunkIdx] = t
                    } finally {
                        allDone.countDown()
                    }
                }
            }

            // Launch chunk 0 directly in the main process
            pool.submit {
                try {
                    val range0 = ranges[0]
                    StudioDirectHtmlEncoder.encodeChunk(
                        context = context,
                        params = StudioDirectHtmlEncoder.EncodeParams(
                            html = html,
                            baseDir = baseDir,
                            authoredWidth = ir.authoredWidth,
                            authoredHeight = ir.authoredHeight,
                            width = ir.width,
                            height = ir.height,
                            fps = ir.fps,
                            durationMs = ir.durationMs,
                            startFrame = range0.first,
                            endFrame = range0.last + 1,
                            videoMime = videoMime,
                            bitrateBps = bitrateBps,
                            iFrameIntervalSec = iFrameSec,
                            maxBFrames = ir.maxBFrames,
                            bgColorArgb = ir.backgroundColorArgb,
                            outputFile = chunkFiles[0],
                            usePrivatePresentationType = false,
                            requestCwd = requestCwd,
                            isCancelled = isCancelled,
                            onProgress = { rendered, _ ->
                                chunkProgress.set(0, rendered)
                                reportAggregatedProgress()
                            },
                        ),
                    )
                    remoteSuccessCount.set(0, 1)
                } catch (t: Throwable) {
                    chunkErrors[0] = t
                } finally {
                    allDone.countDown()
                }
            }

            allDone.await(15, TimeUnit.MINUTES)
        } finally {
            pool.shutdownNow()
        }

        if (isCancelled()) {
            throw InterruptedException("Parallel direct HTML render cancelled")
        }

        // If main process chunk 0 failed, propagate immediately so caller can fall back to Media3
        chunkErrors[0]?.let { throw it }

        // If any remote worker failed (e.g. OEM blocked Presentation in service), seamlessly
        // render its chunk locally in the main process without losing chunk 0's completed work!
        var actualParallelWorkers = 1
        for (chunkIdx in 1 until ranges.size) {
            if (remoteSuccessCount.get(chunkIdx) == 1 && chunkFiles[chunkIdx].isFile && chunkFiles[chunkIdx].length() > 0L) {
                actualParallelWorkers++
            } else {
                val range = ranges[chunkIdx]
                if (chunkFiles[chunkIdx].exists()) chunkFiles[chunkIdx].delete()
                StudioDirectHtmlEncoder.encodeChunk(
                    context = context,
                    params = StudioDirectHtmlEncoder.EncodeParams(
                        html = html,
                        baseDir = baseDir,
                        authoredWidth = ir.authoredWidth,
                        authoredHeight = ir.authoredHeight,
                        width = ir.width,
                        height = ir.height,
                        fps = ir.fps,
                        durationMs = ir.durationMs,
                        startFrame = range.first,
                        endFrame = range.last + 1,
                        videoMime = videoMime,
                        bitrateBps = bitrateBps,
                        iFrameIntervalSec = iFrameSec,
                        maxBFrames = ir.maxBFrames,
                        bgColorArgb = ir.backgroundColorArgb,
                        outputFile = chunkFiles[chunkIdx],
                        usePrivatePresentationType = false,
                        requestCwd = requestCwd,
                        isCancelled = isCancelled,
                        onProgress = { rendered, _ ->
                            chunkProgress.set(chunkIdx, rendered)
                            reportAggregatedProgress()
                        },
                    ),
                )
            }
        }

        StudioChunkRemuxer.concatMp4Chunks(
            videoChunks = chunkFiles,
            outputFile = outputFile,
            externalAudioFile = null,
            fpsHint = ir.fps,
        )
        return ParallelEncodeOutcome(workersUsed = actualParallelWorkers, renderedFrames = totalFrames)
    }

    private fun runRemoteChunk(
        context: Context,
        serviceClass: Class<out StudioHtmlChunkWorkerService>,
        htmlFile: File,
        baseDir: File?,
        ir: StudioTimelineIr.TimelineIr,
        range: IntRange,
        videoMime: String,
        bitrateBps: Int,
        iFrameSec: Float,
        outputFile: File,
        requestCwd: String?,
        isCancelled: () -> Boolean,
        onChunkProgress: (renderedFrames: Int) -> Unit,
    ) {
        val replyThread = HandlerThread("PiStudioWorkerReply").apply { start() }
        val connectedLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val remoteMessengerRef = AtomicReference<Messenger?>(null)
        val remoteError = AtomicReference<Throwable?>(null)

        val replyMessenger = Messenger(
            object : Handler(replyThread.looper) {
                override fun handleMessage(msg: Message) {
                    when (msg.what) {
                        StudioHtmlChunkWorkerService.MSG_PROGRESS -> onChunkProgress(msg.arg1)
                        StudioHtmlChunkWorkerService.MSG_DONE -> {
                            onChunkProgress(range.last - range.first + 1)
                            doneLatch.countDown()
                        }
                        StudioHtmlChunkWorkerService.MSG_ERROR -> {
                            val err = msg.data?.getString(StudioHtmlChunkWorkerService.KEY_ERROR) ?: "Remote worker error"
                            remoteError.compareAndSet(null, IllegalStateException(err))
                            doneLatch.countDown()
                        }
                    }
                }
            },
        )

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) {
                    remoteMessengerRef.set(Messenger(service))
                }
                connectedLatch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remoteError.compareAndSet(null, IllegalStateException("Worker service disconnected unexpectedly"))
                connectedLatch.countDown()
                doneLatch.countDown()
            }
        }

        val appCtx = context.applicationContext
        val intent = Intent(appCtx, serviceClass)
        val bound = runCatching {
            appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)

        if (!bound) {
            replyThread.quitSafely()
            throw IllegalStateException("Failed to bind ${serviceClass.simpleName}")
        }

        try {
            if (!connectedLatch.await(4, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out binding ${serviceClass.simpleName}")
            }
            val remote = remoteMessengerRef.get()
                ?: throw IllegalStateException("Remote messenger null for ${serviceClass.simpleName}")

            val req = Message.obtain(null, StudioHtmlChunkWorkerService.MSG_ENCODE_CHUNK).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putString(StudioHtmlChunkWorkerService.KEY_HTML_PATH, htmlFile.absolutePath)
                    putString(StudioHtmlChunkWorkerService.KEY_BASE_DIR, baseDir?.absolutePath)
                    putInt(StudioHtmlChunkWorkerService.KEY_AUTHORED_W, ir.authoredWidth)
                    putInt(StudioHtmlChunkWorkerService.KEY_AUTHORED_H, ir.authoredHeight)
                    putInt(StudioHtmlChunkWorkerService.KEY_WIDTH, ir.width)
                    putInt(StudioHtmlChunkWorkerService.KEY_HEIGHT, ir.height)
                    putInt(StudioHtmlChunkWorkerService.KEY_FPS, ir.fps)
                    putLong(StudioHtmlChunkWorkerService.KEY_DURATION_MS, ir.durationMs)
                    putInt(StudioHtmlChunkWorkerService.KEY_START_FRAME, range.first)
                    putInt(StudioHtmlChunkWorkerService.KEY_END_FRAME, range.last + 1)
                    putString(StudioHtmlChunkWorkerService.KEY_VIDEO_MIME, videoMime)
                    putInt(StudioHtmlChunkWorkerService.KEY_BITRATE_BPS, bitrateBps)
                    putFloat(StudioHtmlChunkWorkerService.KEY_IFRAME_SEC, iFrameSec)
                    putInt(StudioHtmlChunkWorkerService.KEY_MAX_B_FRAMES, ir.maxBFrames ?: -1)
                    putInt(StudioHtmlChunkWorkerService.KEY_BG_COLOR, ir.backgroundColorArgb)
                    putString(StudioHtmlChunkWorkerService.KEY_OUT_PATH, outputFile.absolutePath)
                    putString(StudioHtmlChunkWorkerService.KEY_REQUEST_CWD, requestCwd)
                }
            }
            remote.send(req)

            while (!doneLatch.await(250, TimeUnit.MILLISECONDS)) {
                if (isCancelled()) {
                    runCatching { remote.send(Message.obtain(null, StudioHtmlChunkWorkerService.MSG_CANCEL)) }
                    throw InterruptedException("Remote HTML chunk cancelled")
                }
            }
            remoteError.get()?.let { throw it }
            if (!outputFile.isFile || outputFile.length() <= 0L) {
                throw IllegalStateException("Remote worker produced empty output file")
            }
        } finally {
            runCatching { appCtx.unbindService(conn) }
            replyThread.quitSafely()
        }
    }
}
