package app.pi.bridge.studio

import android.app.Presentation
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated render-only Service (`:studio_worker_1`, `:studio_worker_2`) hosting a hardware-accelerated
 * System [WebView] + [StudioTileAtlas] inside a [Presentation] backed by a cross-process [Surface]
 * received from [StudioDirectHtmlEncoder]'s single EGL14 + MediaCodec pipeline.
 *
 * Strictly render-only (single-encoder architecture):
 * - ZERO `MediaCodec` instances in workers.
 * - ZERO MP4 files or disk splicing.
 * - ZERO CPU pixel readback — GPU `AHardwareBuffer`s flow straight over Android's `BufferQueue`.
 */
abstract class StudioHtmlChunkWorkerService(
    private val workerIndex: Int,
) : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackToken = Any()
    private val visualStateSeq = AtomicLong(0L)
    private val disposed = AtomicBoolean(false)
    private val renderProcessDead = AtomicBoolean(false)

    private var webView: WebView? = null
    private var presentation: Presentation? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var targetSurface: Surface? = null
    private var atlasLayout: StudioTileAtlas.AtlasLayout = StudioTileAtlas.AtlasLayout(1, 1, 1920, 1080)
    private var replyMessenger: Messenger? = null
    private var preparedTileHtml: String = ""
    private var externalizedAssets: Map<String, Pair<String, ByteArray>> = emptyMap()
    private var seekBridge: StudioGpuEffects.WebMessageSeekBridge = StudioGpuEffects.WebMessageSeekBridge()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_INIT -> handleInit(msg.data, msg.replyTo)
                MSG_RENDER_BATCH -> handleRenderBatch(msg.data, msg.replyTo)
                MSG_SHUTDOWN -> teardownAll()
            }
        }
    }
    private val messenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("studio_w$workerIndex") }
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        teardownAll()
        return false
    }

    override fun onDestroy() {
        teardownAll()
        super.onDestroy()
    }

    private fun postDelayed(delayMs: Long, block: () -> Unit) {
        if (disposed.get()) return
        val msg = Message.obtain(mainHandler) {
            if (!disposed.get()) block()
        }
        msg.obj = callbackToken
        mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
    }

    private fun sendReply(replyTo: Messenger?, what: Int, data: Bundle = Bundle()) {
        val target = replyTo ?: replyMessenger ?: return
        runCatching {
            val out = Message.obtain(null, what)
            out.arg1 = workerIndex
            out.data = data
            target.send(out)
        }
    }

    private fun sendError(replyTo: Messenger?, error: String, batchId: Int = -1) {
        val data = Bundle().apply {
            putString(KEY_ERROR, error)
            if (batchId >= 0) putInt(KEY_BATCH_ID, batchId)
        }
        sendReply(replyTo, MSG_ERROR, data)
    }

    private fun handleInit(data: Bundle?, replyTo: Messenger?) {
        teardownAll()
        disposed.set(false)
        renderProcessDead.set(false)
        seekBridge = StudioGpuEffects.WebMessageSeekBridge()
        replyMessenger = replyTo
        if (data == null) {
            sendError(replyTo, "Missing init bundle")
            return
        }
        val surface: Surface? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelable(KEY_SURFACE, Surface::class.java)
        } else {
            @Suppress("DEPRECATION")
            data.getParcelable(KEY_SURFACE)
        }
        if (surface == null || !surface.isValid) {
            sendError(replyTo, "Invalid cross-process Surface")
            return
        }
        targetSurface = surface
        val htmlPath = data.getString(KEY_HTML_PATH).orEmpty()
        val rawHtml = runCatching {
            val f = File(htmlPath)
            if (!f.isFile) throw IllegalStateException("HTML cache file missing: $htmlPath")
            f.readText(Charsets.UTF_8)
        }.getOrElse { err ->
            sendError(replyTo, "Failed to read HTML cache: ${err.message}")
            return
        }
        val baseDir = data.getString(KEY_BASE_DIR)?.takeIf { it.isNotBlank() }?.let { File(it) }
        val capturedCwd = data.getString(KEY_REQUEST_CWD)
        val tileW = data.getInt(KEY_WIDTH, 1920).coerceIn(64, 4096)
        val tileH = data.getInt(KEY_HEIGHT, 1080).coerceIn(64, 4096)
        val authoredW = data.getInt(KEY_AUTHORED_W, tileW).coerceAtLeast(1)
        val authoredH = data.getInt(KEY_AUTHORED_H, tileH).coerceAtLeast(1)
        val cols = data.getInt(KEY_ATLAS_COLS, 1).coerceIn(1, 3)
        val rows = data.getInt(KEY_ATLAS_ROWS, 1).coerceIn(1, 3)
        val bgColor = data.getInt(KEY_BG_COLOR, Color.BLACK)
        val layout = StudioTileAtlas.AtlasLayout(cols = cols, rows = rows, tileW = tileW, tileH = tileH)
        atlasLayout = layout

        val externalized = StudioGpuEffects.externalizeInlineBase64Images(rawHtml)
        externalizedAssets = externalized.assets
        preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
            html = externalized.html,
            authoredW = authoredW,
            authoredH = authoredH,
            renderW = tileW,
            renderH = tileH,
            transparentBg = false,
            disableWillChange = false,
            reportDirtyBand = false,
        )

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm == null) {
            sendError(replyTo, "DisplayManager unavailable")
            return
        }
        val maxHz = StudioHardwareOptimizer.queryMaxDisplayRefreshRate(this)
        val vd = runCatching {
            StudioGpuEffects.createRenderVirtualDisplay(
                dm = dm,
                name = "PiStudioW${workerIndex}_${System.nanoTime()}",
                w = layout.atlasW,
                h = layout.atlasH,
                surface = surface,
                requestedRefreshRateHz = maxHz,
            )
        }.getOrNull()
        if (vd == null) {
            sendError(replyTo, "createVirtualDisplay failed in :studio_worker_$workerIndex")
            return
        }
        virtualDisplay = vd

        val baseWindowCtx: Context = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> runCatching {
                createWindowContext(vd.display, WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION, null)
            }.getOrElse { createDisplayContext(vd.display) }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> runCatching {
                createDisplayContext(vd.display).createWindowContext(
                    WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION,
                    null,
                )
            }.getOrElse { createDisplayContext(vd.display) }
            else -> createDisplayContext(vd.display)
        }
        val presCtx = StudioGpuEffects.create160DpiContext(baseWindowCtx)
        val hwWvHolder = AtomicReference<WebView?>(null)
        val pres = runCatching {
            object : Presentation(
                presCtx,
                vd.display,
                android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
            ) {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    StudioGpuEffects.configurePresentationWindow(
                        window = window,
                        w = layout.atlasW,
                        h = layout.atlasH,
                        translucent = false,
                        usePrivatePresentationType = true,
                    )
                    val contentWv = hwWvHolder.get() ?: return
                    setContentView(contentWv, android.view.ViewGroup.LayoutParams(layout.atlasW, layout.atlasH))
                }
            }
        }.getOrElse { err ->
            teardownAll()
            sendError(replyTo, "Presentation creation failed: ${err.message}")
            return
        }
        presentation = pres
        PiWebViewBootstrap.ensureWholeDocumentDraw()

        val readySignaled = AtomicBoolean(false)
        fun signalReadyOnce(wv: WebView) {
            if (!readySignaled.compareAndSet(false, true) || disposed.get()) return
            // Warm-up compositor prime BEFORE announcing MSG_READY so first stolen batch NEVER blanks!
            val primeDone = AtomicBoolean(false)
            fun finishPrime() {
                if (primeDone.compareAndSet(false, true) && !disposed.get()) {
                    sendReply(replyTo, MSG_READY)
                }
            }
            wv.evaluateJavascript("window.__piStudioNudgeCompositor && window.__piStudioNudgeCompositor();") {
                if (disposed.get()) return@evaluateJavascript
                StudioGpuEffects.commitWebViewFrameSync(
                    wv = wv,
                    visualStateSeq = visualStateSeq,
                    mainHandler = mainHandler,
                    callbackToken = callbackToken,
                    isDisposed = { disposed.get() || renderProcessDead.get() },
                    hasNewFrame = { false },
                    onFrameSubmitted = { finishPrime() },
                )
            }
        }

        fun waitAssetsReady(targetView: WebView) {
            if (readySignaled.get() || disposed.get()) return
            seekBridge.attach(targetView, mainHandler)
            postDelayed(25_000L) {
                if (!readySignaled.get() && !disposed.get()) {
                    sendError(replyTo, "Worker $workerIndex WebView assets timed out after 25s")
                }
            }
            targetView.evaluateJavascript(
                "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
            ) {
                var tries = 0
                fun pollOnce() {
                    if (readySignaled.get() || disposed.get() || renderProcessDead.get()) return
                    if (tries >= 1000) {
                        sendError(replyTo, "Worker $workerIndex WebView assets did not settle")
                        return
                    }
                    tries++
                    targetView.evaluateJavascript(
                        "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                    ) { res ->
                        val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                        when {
                            cleaned.startsWith("ERR:") -> {
                                sendError(replyTo, "Worker $workerIndex startup error: ${cleaned.removePrefix("ERR:")}")
                            }
                            cleaned == "1" -> postDelayed(12L) { signalReadyOnce(targetView) }
                            else -> postDelayed(24L) { pollOnce() }
                        }
                    }
                }
                postDelayed(16L) { pollOnce() }
            }
        }

        val wv = WebView(StudioGpuEffects.presentationWebViewContext(pres)).apply {
            setBackgroundColor(bgColor)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.textZoom = 100
            settings.offscreenPreRaster = true
            setLayerType(View.LAYER_TYPE_NONE, null)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val req = request ?: return null
                    val urlStr = req.url?.toString()
                    if (layout.isTiled && req.url?.path == StudioTileAtlas.ATLAS_TILE_PATH) {
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                        )
                    }
                    StudioGpuEffects.interceptExternalizedAsset(urlStr, externalizedAssets)?.let { return it }
                    return WebViewLocalMediaResponder.intercept(
                        applicationContext,
                        req,
                        baseDir,
                        allowLocalMedia = true,
                        requestCwd = capturedCwd,
                    )
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    renderProcessDead.set(true)
                    sendError(replyTo, "Worker $workerIndex render process exited (didCrash=${detail?.didCrash() == true})")
                    return true
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    val tv = view ?: return
                    postDelayed(4500L) { waitAssetsReady(tv) }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    val tv = view ?: return
                    waitAssetsReady(tv)
                }
            }
        }
        hwWvHolder.set(wv)
        webView = wv

        val shown = runCatching {
            pres.show()
            true
        }.getOrElse { err ->
            teardownAll()
            sendError(replyTo, "Worker $workerIndex Presentation.show failed: ${err.message}")
            false
        }
        if (!shown) return

        StudioGpuEffects.awaitPresentationLayoutThen(
            wv = wv,
            targetW = layout.atlasW,
            targetH = layout.atlasH,
            mainHandler = mainHandler,
            callbackToken = callbackToken,
            isDisposed = { disposed.get() },
        ) {
            try {
                if (layout.isTiled) {
                    val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                    val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
                    val hostHtml = StudioTileAtlas.buildAtlasHostHtml(layout, tileUrl, bgColor)
                    wv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                } else {
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    wv.loadDataWithBaseURL(baseUrl, preparedTileHtml, "text/html", "UTF-8", null)
                }
            } catch (t: Throwable) {
                sendError(replyTo, "Worker $workerIndex loadData failed: ${t.message}")
            }
        }
    }

    private fun handleRenderBatch(data: Bundle?, replyTo: Messenger?) {
        val wv = webView
        if (disposed.get() || renderProcessDead.get() || wv == null || data == null) {
            sendError(replyTo, "Worker $workerIndex unavailable", data?.getInt(KEY_BATCH_ID, -1) ?: -1)
            return
        }
        val batchId = data.getInt(KEY_BATCH_ID, -1)
        val timesMs = data.getDoubleArray(KEY_TIMES_MS) ?: doubleArrayOf(0.0)
        val forceRepaint = data.getBoolean(KEY_FORCE_REPAINT, false)

        val onSeekResult: (String?) -> Unit = { rawRes ->
            if (disposed.get() || renderProcessDead.get()) {
                sendError(replyTo, "Worker $workerIndex disposed during batch $batchId", batchId)
            } else if (rawRes != null && rawRes.startsWith("ERR:")) {
                sendError(replyTo, rawRes.removePrefix("ERR:"), batchId)
            } else {
                val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, atlasLayout.atlasH)
                if (directive.statusCode == 0) {
                    sendError(replyTo, "Worker $workerIndex batch seek returned error status 0", batchId)
                } else if (directive.statusCode == 3 && !forceRepaint) {
                    sendReply(
                        replyTo,
                        MSG_BATCH_DONE,
                        Bundle().apply {
                            putInt(KEY_BATCH_ID, batchId)
                            putBoolean(KEY_UNCHANGED, true)
                        },
                    )
                } else {
                    fun commitHw() {
                        if (disposed.get() || renderProcessDead.get()) {
                            sendError(replyTo, "Worker $workerIndex exited before commit", batchId)
                            return
                        }
                        StudioGpuEffects.commitWebViewFrameSync(
                            wv = wv,
                            visualStateSeq = visualStateSeq,
                            mainHandler = mainHandler,
                            callbackToken = callbackToken,
                            isDisposed = { disposed.get() || renderProcessDead.get() },
                            hasNewFrame = { false },
                            onFrameSubmitted = {
                                sendReply(
                                    replyTo,
                                    MSG_BATCH_DONE,
                                    Bundle().apply {
                                        putInt(KEY_BATCH_ID, batchId)
                                        putBoolean(KEY_UNCHANGED, false)
                                    },
                                )
                            },
                        )
                    }

                    if (directive.statusCode != 2) {
                        commitHw()
                    } else {
                        var tries = 0
                        fun pollAsync() {
                            if (disposed.get() || renderProcessDead.get()) {
                                sendError(replyTo, "Worker $workerIndex exited during async batch", batchId)
                                return
                            }
                            if (tries >= 500) {
                                sendError(replyTo, "Worker $workerIndex async batch timed out", batchId)
                                return
                            }
                            tries++
                            seekBridge.pollPending(wv) { doneStr ->
                                if (doneStr?.contains("1") == true) {
                                    commitHw()
                                } else {
                                    postDelayed(6L) { pollAsync() }
                                }
                            }
                        }
                        postDelayed(4L) { pollAsync() }
                    }
                }
            }
        }

        if (atlasLayout.isTiled) {
            seekBridge.seekBatch(wv, timesMs, forceRepaint = forceRepaint, onResult = onSeekResult)
        } else {
            seekBridge.seek(wv, timesMs.firstOrNull() ?: 0.0, forceRepaint = forceRepaint, onResult = onSeekResult)
        }
    }

    private fun teardownAll() {
        disposed.set(true)
        seekBridge.close()
        mainHandler.removeCallbacksAndMessages(callbackToken)
        runCatching { presentation?.dismiss() }
        presentation = null
        runCatching {
            webView?.let { wv ->
                wv.stopLoading()
                wv.onPause()
                wv.destroy()
            }
        }
        webView = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { targetSurface?.release() }
        targetSurface = null
        externalizedAssets = emptyMap()
    }

    companion object {
        internal const val MSG_INIT = 1
        internal const val MSG_RENDER_BATCH = 2
        internal const val MSG_SHUTDOWN = 3

        internal const val MSG_READY = 10
        internal const val MSG_BATCH_DONE = 11
        internal const val MSG_ERROR = 12

        internal const val KEY_SURFACE = "surface"
        internal const val KEY_HTML_PATH = "html_path"
        internal const val KEY_BASE_DIR = "base_dir"
        internal const val KEY_AUTHORED_W = "authored_w"
        internal const val KEY_AUTHORED_H = "authored_h"
        internal const val KEY_WIDTH = "width"
        internal const val KEY_HEIGHT = "height"
        internal const val KEY_ATLAS_COLS = "atlas_cols"
        internal const val KEY_ATLAS_ROWS = "atlas_rows"
        internal const val KEY_BG_COLOR = "bg_color"
        internal const val KEY_REQUEST_CWD = "request_cwd"
        internal const val KEY_BATCH_ID = "batch_id"
        internal const val KEY_TIMES_MS = "times_ms"
        internal const val KEY_FORCE_REPAINT = "force_repaint"
        internal const val KEY_UNCHANGED = "unchanged"
        internal const val KEY_ERROR = "error"
    }
}

class StudioHtmlChunkWorkerService1 : StudioHtmlChunkWorkerService(workerIndex = 1)

class StudioHtmlChunkWorkerService2 : StudioHtmlChunkWorkerService(workerIndex = 2)

/**
 * Pure-JVM symmetric peer work-stealing scheduler guaranteeing zero gaps, zero duplicates,
 * and automatic requeue recovery across `R0` (in-process Direct EGL14) and remote render-only
 * `Surface` peers `R1` / `R2` feeding ONE single hardware `MediaCodec`.
 */
internal class PeerFrameScheduler(
    private val totalFrames: Int,
) {
    private val lock = Any()
    private var nextUnassignedFrame = 0
    private val remoteCounts = HashMap<Int, Int>()
    private val requeuedRanges = ArrayList<IntRange>()

    fun seedInitialAssigned(frameCount: Int) {
        synchronized(lock) {
            nextUnassignedFrame = maxOf(nextUnassignedFrame, frameCount.coerceAtLeast(0))
        }
    }

    private fun popRequeuedLocked(desiredCount: Int): IntRange? {
        if (requeuedRanges.isEmpty()) return null
        val head = requeuedRanges.removeAt(0)
        val count = minOf(desiredCount.coerceAtLeast(1), head.last - head.first + 1)
        val splitStart = head.first + count
        if (splitStart <= head.last) {
            requeuedRanges.add(0, splitStart..head.last)
        }
        return head.first until splitStart
    }

    fun claimNextForLocal(desiredCount: Int): IntRange? = synchronized(lock) {
        popRequeuedLocked(desiredCount)?.let { return it }
        if (nextUnassignedFrame >= totalFrames) return null
        val start = nextUnassignedFrame
        val count = minOf(desiredCount.coerceAtLeast(1), totalFrames - start)
        nextUnassignedFrame = start + count
        start until (start + count)
    }

    fun claimNextForRemote(desiredCount: Int): IntRange? = synchronized(lock) {
        popRequeuedLocked(desiredCount)?.let { range ->
            remoteCounts[range.first] = range.last - range.first + 1
            return range
        }
        if (nextUnassignedFrame >= totalFrames) return null
        val start = nextUnassignedFrame
        val count = minOf(desiredCount.coerceAtLeast(1), totalFrames - start)
        nextUnassignedFrame = start + count
        remoteCounts[start] = count
        start until (start + count)
    }

    fun releaseRemoteOwnership(startFrame: Int) {
        synchronized(lock) {
            remoteCounts.remove(startFrame)
        }
    }

    fun requeueRange(startFrame: Int, frameCount: Int) {
        synchronized(lock) {
            remoteCounts.remove(startFrame)
            if (frameCount <= 0 || startFrame < 0 || startFrame >= totalFrames) return
            val endExclusive = minOf(totalFrames, startFrame + frameCount)
            if (endExclusive <= startFrame) return
            requeuedRanges.add(startFrame until endExclusive)
            requeuedRanges.sortBy { it.first }
            val merged = ArrayList<IntRange>(requeuedRanges.size)
            for (seg in requeuedRanges) {
                val prev = merged.lastOrNull()
                if (prev != null && prev.last + 1 >= seg.first) {
                    merged[merged.lastIndex] = prev.first..maxOf(prev.last, seg.last)
                } else {
                    merged.add(seg)
                }
            }
            requeuedRanges.clear()
            requeuedRanges.addAll(merged)
        }
    }

    fun maxFallbackSpanAt(frameIdx: Int, desiredCount: Int): Int = synchronized(lock) {
        val safeDesired = desiredCount.coerceAtLeast(1)
        val remaining = (totalFrames - frameIdx).coerceAtLeast(1)
        var cap = minOf(safeDesired, remaining)
        for ((rStart, _) in remoteCounts) {
            if (rStart > frameIdx) {
                cap = minOf(cap, rStart - frameIdx)
            }
        }
        cap.coerceAtLeast(1)
    }

    /**
     * Atomically claims a contiguous fallback span starting at [frameIdx] for local synchronous
     * rendering (never overlapping any active remote batch), removing it from [requeuedRanges] and
     * advancing [nextUnassignedFrame] so no remote worker can duplicate those frames.
     */
    fun claimExplicitForLocal(frameIdx: Int, desiredCount: Int): IntRange = synchronized(lock) {
        val cap = maxFallbackSpanAt(frameIdx, desiredCount)
        val endExclusive = minOf(totalFrames, frameIdx + cap)
        val updated = ArrayList<IntRange>(requeuedRanges.size)
        for (seg in requeuedRanges) {
            if (seg.last < frameIdx || seg.first >= endExclusive) {
                updated.add(seg)
            } else {
                if (seg.first < frameIdx) updated.add(seg.first until frameIdx)
                if (seg.last >= endExclusive) updated.add(endExclusive..seg.last)
            }
        }
        requeuedRanges.clear()
        requeuedRanges.addAll(updated)
        if (nextUnassignedFrame < endExclusive) {
            nextUnassignedFrame = endExclusive
        }
        frameIdx until endExclusive
    }
}

/**
 * Zero-copy cross-process `Surface` pool for [StudioDirectHtmlEncoder]'s single hardware encoder.
 *
 * Pre-allocates up to 2 EGL14 OES `SurfaceTexture`s on the direct encoder's GL thread and transfers
 * their `Surface`s via Binder to `:studio_worker_1` and `:studio_worker_2`. Workers render full
 * `StudioTileAtlas` batches directly into GPU `AHardwareBuffer`s consumed with zero CPU copy.
 */
internal class StudioHtmlSurfacePool(
    private val appContext: Context,
    private val strippedHtml: String,
    private val baseDir: File?,
    private val requestCwd: String?,
    private val tileW: Int,
    private val tileH: Int,
    private val authoredW: Int,
    private val authoredH: Int,
    private val fps: Int,
    private val totalFrames: Int,
    private val bgColorArgb: Int,
    private val maxRemoteWorkers: Int,
    private val preferredLayout: StudioTileAtlas.AtlasLayout? = null,
) {
    internal class AssignedBatch(
        val batchId: Int,
        val slot: RemoteSlot,
        val startFrame: Int,
        val frameCount: Int,
        val baselineSeq: Long,
        val doneLatch: CountDownLatch = CountDownLatch(1),
        @Volatile var unchanged: Boolean = false,
        @Volatile var errorMessage: String? = null,
    )

    internal class RemoteSlot(
        val slotIndex: Int,
        val serviceClass: Class<out StudioHtmlChunkWorkerService>,
        val layout: StudioTileAtlas.AtlasLayout,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
        val stMatrix: FloatArray,
        val oesSync: StudioGpuEffects.OesFrameSync,
    ) {
        @Volatile var bound: Boolean = false
        @Volatile var ready: Boolean = false
        @Volatile var dead: Boolean = false
        @Volatile var busy: Boolean = false
        @Volatile var hasRendered: Boolean = false
        @Volatile var messenger: Messenger? = null
        @Volatile var connection: ServiceConnection? = null
        @Volatile var currentBatch: AssignedBatch? = null
    }

    private val remoteLayout: StudioTileAtlas.AtlasLayout = preferredLayout ?: StudioTileAtlas.selectAtlasLayout(
        tileW = tileW,
        tileH = tileH,
        html = strippedHtml,
        totalFrames = totalFrames,
        staticSingleFrame = false,
        transparentBackground = false,
        maxTiles = 9,
        availableRamBytes = StudioHardwareOptimizer.queryMemorySnapshot(appContext).effectiveAvailableBytes(),
    )

    private val scheduler = PeerFrameScheduler(totalFrames)
    private val poolLock = Any()
    private val slots = ArrayList<RemoteSlot>(2)
    private val inFlightByStart = HashMap<Int, AssignedBatch>()
    private val inFlightById = HashMap<Int, AssignedBatch>()
    private val nextBatchId = AtomicInteger(1)
    private val released = AtomicBoolean(false)
    private val activeRemoteCountPeak = AtomicInteger(0)

    private val callbackThread = HandlerThread("PiStudioRemoteOesCb").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val replyThread = HandlerThread("PiStudioRemoteReply").apply { start() }
    private val replyHandler = Handler(replyThread.looper) { msg ->
        handleReply(msg)
        true
    }
    private val replyMessenger = Messenger(replyHandler)
    @Volatile private var htmlCacheFile: File? = null
    @Volatile private var maxActiveRemoteSlots: Int = maxRemoteWorkers.coerceIn(0, 2)

    fun peakTotalRenderers(): Int = 1 + activeRemoteCountPeak.get()

    fun peakRemoteRenderers(): Int = activeRemoteCountPeak.get()

    /**
     * Live closed-loop thermal/memory governor control: dynamically caps how many remote workers
     * may steal NEW batches (`0..maxRemoteWorkers`) without aborting any in-flight batch.
     */
    fun setMaxActiveWorkers(limit: Int) {
        val clamped = limit.coerceIn(0, maxRemoteWorkers.coerceIn(0, 2))
        val prev = maxActiveRemoteSlots
        maxActiveRemoteSlots = clamped
        if (clamped > prev && !released.get()) {
            val idleReady = synchronized(poolLock) {
                slots.filter { it.ready && !it.dead && !it.busy && it.slotIndex <= clamped }
            }
            for (slot in idleReady) {
                dispatchNextBatchToSlot(slot)
            }
        }
    }

    fun seedInitialLocalBatch(frameCount: Int) {
        scheduler.seedInitialAssigned(frameCount)
    }

    fun claimNextLocalBatch(desiredCount: Int): IntRange? =
        scheduler.claimNextForLocal(desiredCount)

    fun requeueLocalBatch(startFrame: Int, frameCount: Int) {
        scheduler.requeueRange(startFrame, frameCount)
    }

    fun maxLocalFallbackSpan(frameIdx: Int, desiredCount: Int): Int =
        scheduler.maxFallbackSpanAt(frameIdx, desiredCount)

    fun claimLocalFallbackRange(frameIdx: Int, desiredCount: Int): IntRange =
        scheduler.claimExplicitForLocal(frameIdx, desiredCount)

    /**
     * Allocates EGL OES `SurfaceTexture`s on [StudioDirectHtmlEncoder]'s GL thread and eagerly
     * boots 1..2 remote render-only peers when video length & RAM/thermal headroom justify it.
     */
    fun allocateAndStartOnGlThread() {
        val targetCount = maxRemoteWorkers.coerceIn(0, 2)
        if (targetCount <= 0 || released.get()) return
        val dir = File(appContext.cacheDir, "studio_chunks").apply { mkdirs() }
        val htmlFile = File(dir, "pool_${System.nanoTime()}.html").apply {
            writeText(strippedHtml, Charsets.UTF_8)
        }
        htmlCacheFile = htmlFile

        val classes = listOf(
            StudioHtmlChunkWorkerService1::class.java,
            StudioHtmlChunkWorkerService2::class.java,
        )
        for (i in 0 until targetCount) {
            val oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = remoteLayout.isTiled)
            val st = SurfaceTexture(oesTexId)
            st.setDefaultBufferSize(remoteLayout.atlasW, remoteLayout.atlasH)
            val sync = StudioGpuEffects.OesFrameSync()
            st.setOnFrameAvailableListener({ sync.onFrameAvailable() }, callbackHandler)
            val surface = Surface(st)
            val matrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
            val slot = RemoteSlot(
                slotIndex = i + 1,
                serviceClass = classes[i],
                layout = remoteLayout,
                oesTexId = oesTexId,
                surfaceTexture = st,
                surface = surface,
                stMatrix = matrix,
                oesSync = sync,
            )
            synchronized(poolLock) { slots.add(slot) }
            bindSlot(slot, htmlFile)
        }
    }

    private fun bindSlot(slot: RemoteSlot, htmlFile: File) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (released.get() || service == null) return
                val remote = Messenger(service)
                slot.messenger = remote
                val initMsg = Message.obtain(null, StudioHtmlChunkWorkerService.MSG_INIT).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putParcelable(StudioHtmlChunkWorkerService.KEY_SURFACE, slot.surface)
                        putString(StudioHtmlChunkWorkerService.KEY_HTML_PATH, htmlFile.absolutePath)
                        putString(StudioHtmlChunkWorkerService.KEY_BASE_DIR, baseDir?.absolutePath)
                        putInt(StudioHtmlChunkWorkerService.KEY_AUTHORED_W, authoredW)
                        putInt(StudioHtmlChunkWorkerService.KEY_AUTHORED_H, authoredH)
                        putInt(StudioHtmlChunkWorkerService.KEY_WIDTH, tileW)
                        putInt(StudioHtmlChunkWorkerService.KEY_HEIGHT, tileH)
                        putInt(StudioHtmlChunkWorkerService.KEY_ATLAS_COLS, slot.layout.cols)
                        putInt(StudioHtmlChunkWorkerService.KEY_ATLAS_ROWS, slot.layout.rows)
                        putInt(StudioHtmlChunkWorkerService.KEY_BG_COLOR, bgColorArgb)
                        putString(StudioHtmlChunkWorkerService.KEY_REQUEST_CWD, requestCwd)
                    }
                }
                val sent = runCatching {
                    remote.send(initMsg)
                    true
                }.getOrDefault(false)
                if (!sent) {
                    markSlotDead(slot, "Failed to send MSG_INIT")
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                markSlotDead(slot, "Worker disconnected")
            }
        }
        slot.connection = conn
        val bound = runCatching {
            appContext.bindService(
                Intent(appContext, slot.serviceClass),
                conn,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
        }.getOrDefault(false)
        slot.bound = bound
        if (!bound) {
            slot.dead = true
        }
    }

    private fun handleReply(msg: Message) {
        if (released.get()) return
        val slotIdx = msg.arg1
        val slot = synchronized(poolLock) { slots.firstOrNull { it.slotIndex == slotIdx } } ?: return
        when (msg.what) {
            StudioHtmlChunkWorkerService.MSG_READY -> {
                if (slot.dead) return
                slot.ready = true
                val readyCount = synchronized(poolLock) { slots.count { it.ready && !it.dead } }
                activeRemoteCountPeak.updateAndGet { prev -> maxOf(prev, readyCount) }
                dispatchNextBatchToSlot(slot)
            }
            StudioHtmlChunkWorkerService.MSG_BATCH_DONE -> {
                val batchId = msg.data?.getInt(StudioHtmlChunkWorkerService.KEY_BATCH_ID, -1) ?: -1
                val unchanged = msg.data?.getBoolean(StudioHtmlChunkWorkerService.KEY_UNCHANGED, false) ?: false
                val batch = synchronized(poolLock) { inFlightById[batchId] } ?: return
                batch.unchanged = unchanged
                batch.doneLatch.countDown()
            }
            StudioHtmlChunkWorkerService.MSG_ERROR -> {
                val err = msg.data?.getString(StudioHtmlChunkWorkerService.KEY_ERROR) ?: "Remote render error"
                markSlotDead(slot, err)
            }
        }
    }

    private fun markSlotDead(slot: RemoteSlot, reason: String) {
        slot.dead = true
        slot.ready = false
        slot.oesSync.wakeAll()
        val failedBatch: AssignedBatch? = synchronized(poolLock) {
            val b = slot.currentBatch
            slot.currentBatch = null
            slot.busy = false
            if (b != null) {
                inFlightByStart.remove(b.startFrame)
                inFlightById.remove(b.batchId)
            }
            b
        }
        if (failedBatch != null) {
            failedBatch.errorMessage = reason
            scheduler.requeueRange(failedBatch.startFrame, failedBatch.frameCount)
            failedBatch.doneLatch.countDown()
        }
    }

    private fun dispatchNextBatchToSlot(slot: RemoteSlot) {
        if (released.get() || slot.dead || !slot.ready) return
        if (slot.slotIndex > maxActiveRemoteSlots) return
        val remote = slot.messenger ?: return
        val assigned: AssignedBatch = synchronized(poolLock) {
            if (slot.busy || slot.dead || released.get() || slot.slotIndex > maxActiveRemoteSlots) return
            val range = scheduler.claimNextForRemote(slot.layout.batchSize) ?: return
            val count = range.last - range.first + 1
            val batchId = nextBatchId.getAndIncrement()
            val batch = AssignedBatch(
                batchId = batchId,
                slot = slot,
                startFrame = range.first,
                frameCount = count,
                baselineSeq = slot.oesSync.currentProducedSeq(),
            )
            slot.busy = true
            slot.currentBatch = batch
            inFlightByStart[batch.startFrame] = batch
            inFlightById[batchId] = batch
            batch
        }
        val timesMs = DoubleArray(assigned.frameCount) { i ->
            StudioTileAtlas.frameTimeMsExact(assigned.startFrame + i, fps)
        }
        val msg = Message.obtain(null, StudioHtmlChunkWorkerService.MSG_RENDER_BATCH).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putInt(StudioHtmlChunkWorkerService.KEY_BATCH_ID, assigned.batchId)
                putDoubleArray(StudioHtmlChunkWorkerService.KEY_TIMES_MS, timesMs)
                putBoolean(StudioHtmlChunkWorkerService.KEY_FORCE_REPAINT, !slot.hasRendered)
            }
        }
        val sent = runCatching {
            remote.send(msg)
            true
        }.getOrDefault(false)
        if (!sent) {
            markSlotDead(slot, "Failed to send MSG_RENDER_BATCH")
        }
    }

    fun findInFlightBatchStartingAt(frameIdx: Int): AssignedBatch? = synchronized(poolLock) {
        inFlightByStart[frameIdx]
    }

    fun awaitAndLatchRemoteBatch(batch: AssignedBatch, isCancelled: () -> Boolean): Boolean {
        val completed = batch.doneLatch.await(3_500L, TimeUnit.MILLISECONDS)
        if (!completed || batch.errorMessage != null || batch.slot.dead || isCancelled()) {
            markSlotDead(batch.slot, batch.errorMessage ?: "Remote batch timeout")
            return false
        }
        if (!batch.unchanged || !batch.slot.hasRendered) {
            if (batch.slot.oesSync.currentProducedSeq() <= batch.baselineSeq) {
                val budgetMs = if (!batch.slot.hasRendered) 1200L else 180L
                batch.slot.oesSync.awaitFrameAfter(batch.baselineSeq, budgetMs) {
                    released.get() || batch.slot.dead || isCancelled()
                }
            }
            if (!batch.slot.oesSync.consumeLatestAll {
                    runCatching {
                        batch.slot.surfaceTexture.updateTexImage()
                        batch.slot.surfaceTexture.getTransformMatrix(batch.slot.stMatrix)
                    }
                }) {
                runCatching {
                    batch.slot.surfaceTexture.updateTexImage()
                    batch.slot.surfaceTexture.getTransformMatrix(batch.slot.stMatrix)
                }
            }
            batch.slot.hasRendered = true
        }
        return true
    }

    fun onRemoteBatchConsumed(batch: AssignedBatch) {
        val slot = batch.slot
        synchronized(poolLock) {
            inFlightByStart.remove(batch.startFrame)
            inFlightById.remove(batch.batchId)
            if (slot.currentBatch === batch) {
                slot.currentBatch = null
                slot.busy = false
            }
        }
        scheduler.releaseRemoteOwnership(batch.startFrame)
        dispatchNextBatchToSlot(slot)
    }

    fun releaseOnGlThread() {
        if (!released.compareAndSet(false, true)) return
        val snapshot = synchronized(poolLock) {
            val copy = ArrayList(slots)
            slots.clear()
            inFlightByStart.clear()
            inFlightById.clear()
            copy
        }
        for (slot in snapshot) {
            slot.dead = true
            slot.oesSync.wakeAll()
            slot.currentBatch?.doneLatch?.countDown()
            runCatching { slot.messenger?.send(Message.obtain(null, StudioHtmlChunkWorkerService.MSG_SHUTDOWN)) }
            if (slot.bound) {
                slot.connection?.let { c -> runCatching { appContext.unbindService(c) } }
            }
            runCatching { slot.surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { slot.surface.release() }
            runCatching { slot.surfaceTexture.release() }
            if (slot.oesTexId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(slot.oesTexId), 0) }
            }
        }
        runCatching { callbackThread.quitSafely() }
        runCatching { replyThread.quitSafely() }
        runCatching { htmlCacheFile?.let { if (it.exists()) it.delete() } }
        htmlCacheFile = null
    }
}
