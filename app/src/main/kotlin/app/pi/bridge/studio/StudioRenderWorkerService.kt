package app.pi.bridge.studio

import android.app.Presentation
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.Surface
import android.view.View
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
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated render-only worker process hosting one WebView + VirtualDisplay + Presentation that
 * draws HTML batches into a cross-process Surface owned by the main process.
 *
 * Strictly render-only: no MediaCodec, no file writes, no pixel readback. The worker answers
 * deterministic RENDER requests (batch id + exact start frame); the main process owns the frame
 * schedule (fixed batch partition, no work stealing) and waits for the freshly posted frame.
 */
abstract class StudioRenderWorkerService(
    private val workerIndex: Int,
) : Service() {

    companion object {
        const val MSG_INIT = 1
        const val MSG_RENDER = 2
        const val MSG_SHUTDOWN = 3
        const val MSG_READY = 10
        const val MSG_RENDERED = 11
        const val MSG_ERROR = 12

        const val KEY_SURFACE = "surface"
        const val KEY_HTML_PATH = "htmlPath"
        const val KEY_BASE_DIR = "baseDir"
        const val KEY_CWD = "cwd"
        const val KEY_TILE_W = "tileW"
        const val KEY_TILE_H = "tileH"
        const val KEY_AUTHORED_W = "authoredW"
        const val KEY_AUTHORED_H = "authoredH"
        const val KEY_COLS = "cols"
        const val KEY_ROWS = "rows"
        const val KEY_FPS = "fps"
        const val KEY_TIME_OFFSET_MS = "timeOffsetMs"
        const val KEY_BG_COLOR = "bgColor"
        const val KEY_TRANSPARENT = "transparent"
        const val KEY_BATCH_ID = "batchId"
        const val KEY_START_FRAME = "startFrame"
        const val KEY_BATCH_SIZE = "batchSize"
        const val KEY_ERROR = "error"
        const val KEY_UNCHANGED = "unchanged"
        const val KEY_VIDEO_FX = "videoFx"
        const val KEY_VIDEO_NATURAL = "videoNatural"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackToken = Any()
    private val visualStateSeq = AtomicLong(0L)
    private val disposed = AtomicBoolean(false)
    private val renderProcessDead = AtomicBoolean(false)

    private var webView: WebView? = null
    private var presentation: Presentation? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, 1920, 1080)
    private var replyMessenger: Messenger? = null
    private var preparedTileHtml: String = ""

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_INIT -> handleInit(msg.data, msg.replyTo)
                MSG_RENDER -> handleRender(msg.data, msg.replyTo)
                MSG_SHUTDOWN -> teardownAll()
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("studio_r$workerIndex") }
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
        val msg = Message.obtain(mainHandler, block)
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

        val htmlPath = data.getString(KEY_HTML_PATH).orEmpty()
        val rawHtml = runCatching {
            val f = File(htmlPath)
            if (!f.isFile) throw IllegalStateException("HTML cache file missing: $htmlPath")
            f.readText(Charsets.UTF_8)
        }.getOrElse { err ->
            sendError(replyTo, "Failed to read HTML cache: ${err.message}")
            return
        }
        val baseDirPath = data.getString(KEY_BASE_DIR)
        val baseDir = baseDirPath?.takeIf { it.isNotBlank() }?.let { File(it) }
        val capturedCwd = data.getString(KEY_CWD)
        val tileW = data.getInt(KEY_TILE_W, 1920).coerceIn(64, 4096)
        val tileH = data.getInt(KEY_TILE_H, 1080).coerceIn(64, 4096)
        val authoredW = data.getInt(KEY_AUTHORED_W, tileW).coerceAtLeast(1)
        val authoredH = data.getInt(KEY_AUTHORED_H, tileH).coerceAtLeast(1)
        val cols = data.getInt(KEY_COLS, 1).coerceIn(1, 3)
        val rows = data.getInt(KEY_ROWS, 1).coerceIn(1, 3)
        val bgColor = data.getInt(KEY_BG_COLOR, Color.BLACK)
        val transparent = data.getBoolean(KEY_TRANSPARENT, false)
        lastFps = data.getInt(KEY_FPS, 30).coerceIn(1, 120)
        lastTimeOffsetMs = data.getLong(KEY_TIME_OFFSET_MS, 0L)
        val videoNaturalJson = data.getString(KEY_VIDEO_NATURAL).orEmpty()

        val layout = StudioTileAtlas.AtlasLayout(cols = cols, rows = rows, tileW = tileW, tileH = tileH)
        atlasLayout = layout
        preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
            html = rawHtml,
            authoredW = authoredW,
            authoredH = authoredH,
            renderW = tileW,
            renderH = tileH,
            transparentBg = transparent,
            disableWillChange = false,
            reportDirtyBand = false,
            videoNaturalJson = videoNaturalJson,
        )

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm == null) {
            sendError(replyTo, "DisplayManager unavailable")
            return
        }
        val vd = runCatching {
            StudioGpuEffects.createRenderVirtualDisplay(
                dm = dm,
                name = "PiStudioR${workerIndex}_${System.nanoTime()}",
                w = layout.atlasW,
                h = layout.atlasH,
                surface = surface,
            )
        }.getOrNull()
        if (vd == null) {
            sendError(replyTo, "createVirtualDisplay failed in worker $workerIndex")
            return
        }
        virtualDisplay = vd

        val presCtx = StudioGpuEffects.create160DpiContext(this, vd.display)
        val hwWvHolder = AtomicReference<WebView?>(null)
        val pres = runCatching {
            object : Presentation(
                presCtx,
                vd.display,
                android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
            ) {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    val contentWv = hwWvHolder.get() ?: return
                    setContentView(
                        contentWv,
                        android.view.ViewGroup.LayoutParams(layout.atlasW, layout.atlasH),
                    )
                    StudioGpuEffects.configurePresentationWindow(
                        window = window,
                        w = layout.atlasW,
                        h = layout.atlasH,
                        translucent = false,
                    )
                }
            }
        }.getOrElse { err ->
            teardownAll()
            sendError(replyTo, "Presentation creation failed: ${err.message}")
            return
        }
        presentation = pres

        PiWebViewBootstrap.ensureWholeDocumentDraw()
        val wvHostCtx = StudioGpuEffects.presentationWebViewContext(pres)
        val readySignaled = AtomicBoolean(false)
        val wv = WebView(wvHostCtx).apply {
            setBackgroundColor(bgColor)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.textZoom = 100
            settings.offscreenPreRaster = true
            setLayerType(View.LAYER_TYPE_NONE, null)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val req = request ?: return null
                    val reqUrl = req.url
                    if (
                        layout.isTiled &&
                        reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                        reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH
                    ) {
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                        )
                    }
                    return WebViewLocalMediaResponder.intercept(
                        context = this@StudioRenderWorkerService,
                        request = req,
                        baseDir = baseDir,
                        allowLocalMedia = true,
                        requestCwd = capturedCwd,
                    )
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    renderProcessDead.set(true)
                    if (readySignaled.compareAndSet(false, true)) {
                        sendError(replyTo, "Remote WebView render process exited (didCrash=${detail?.didCrash() == true})")
                    }
                    return true
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    val tv = view ?: return
                    postDelayed(5_000L) {
                        if (!readySignaled.get()) waitAssetsReady(tv, readySignaled, replyTo)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    val tv = view ?: return
                    waitAssetsReady(tv, readySignaled, replyTo)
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
            sendError(replyTo, "Presentation.show() failed: ${err.message}")
            return
        }
        if (!shown) {
            teardownAll()
            sendError(replyTo, "Presentation.show() returned false")
            return
        }

        val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
        val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
        StudioGpuEffects.awaitPresentationLayoutThen(
            wv = wv,
            targetW = layout.atlasW,
            targetH = layout.atlasH,
            mainHandler = mainHandler,
            callbackToken = callbackToken,
            isDisposed = { disposed.get() || renderProcessDead.get() },
        ) {
            runCatching {
                if (layout.isTiled) {
                    val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                        layout = layout,
                        tileUrl = tileUrl,
                        bgColorArgb = bgColor,
                        transparentBackground = transparent,
                    )
                    wv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                } else {
                    wv.loadDataWithBaseURL(tileUrl, preparedTileHtml, "text/html", "UTF-8", null)
                }
            }.onFailure { err ->
                if (readySignaled.compareAndSet(false, true)) {
                    sendError(replyTo, "loadDataWithBaseURL failed: ${err.message}")
                }
            }
        }
    }

    private fun waitAssetsReady(
        targetView: WebView,
        readySignaled: AtomicBoolean,
        replyTo: Messenger?,
    ) {
        if (readySignaled.get() || disposed.get() || renderProcessDead.get()) return
        postDelayed(10_000L) {
            if (readySignaled.compareAndSet(false, true) && !disposed.get()) {
                sendError(replyTo, "Remote WebView assets/fonts timed out after 10s")
            }
        }
        targetView.evaluateJavascript(
            "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
        ) {
            var tries = 0
            fun pollOnce() {
                if (readySignaled.get() || disposed.get() || renderProcessDead.get()) return
                if (tries >= 600) {
                    if (readySignaled.compareAndSet(false, true)) {
                        sendError(replyTo, "Remote WebView assets did not settle within 10s")
                    }
                    return
                }
                tries++
                targetView.evaluateJavascript(
                    "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                ) { res ->
                    val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                    when {
                        cleaned.startsWith("ERR:") -> {
                            if (readySignaled.compareAndSet(false, true)) {
                                sendError(replyTo, cleaned.removePrefix("ERR:"))
                            }
                        }
                        cleaned == "1" -> {
                            if (readySignaled.compareAndSet(false, true)) {
                                // Prime once so the first real batch does not include cold raster cost.
                                targetView.evaluateJavascript(
                                    "(function(){try{return window.__piStudioSeekBatch?window.__piStudioSeekBatch([0],false):'0';}catch(e){return '0';}})();",
                                ) {
                                    postDelayed(64L) {
                                        runCatching { targetView.invalidate() }
                                        postDelayed(64L) {
                                            sendReply(replyTo, MSG_READY)
                                        }
                                    }
                                }
                            }
                        }
                        else -> postDelayed(16L) { pollOnce() }
                    }
                }
            }
            postDelayed(8L) { pollOnce() }
        }
    }

    private fun handleRender(data: Bundle?, replyTo: Messenger?) {
        val wv = webView
        val batchId = data?.getInt(KEY_BATCH_ID, -1) ?: -1
        val startFrame = data?.getInt(KEY_START_FRAME, -1) ?: -1
        val batchSize = data?.getInt(KEY_BATCH_SIZE, 1) ?: 1
        if (wv == null || disposed.get() || renderProcessDead.get()) {
            sendError(replyTo, "Worker not ready", batchId)
            return
        }
        val fps = lastFps
        val times = (0 until batchSize).joinToString(",") { i ->
            String.format(Locale.US, "%.3f", StudioTileAtlas.frameTimeMs(startFrame + i, fps, lastTimeOffsetMs))
        }
        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$times],false):'0';})()"
        wv.evaluateJavascript(js) { rawRes ->
            if (disposed.get() || renderProcessDead.get()) {
                sendError(replyTo, "Worker disposed", batchId)
                return@evaluateJavascript
            }
            val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, 1)
            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
            val status = directive.statusCode
            val fxPayload = directive.videoBatchPayload ?: directive.videoPayload.orEmpty()
            if (status == 0) {
                sendError(replyTo, "Atlas batch seek failed: ${cleaned.ifBlank { "0" }}", batchId)
                return@evaluateJavascript
            }
            if (status == 3) {
                val out = Bundle().apply {
                    putInt(KEY_BATCH_ID, batchId)
                    putBoolean(KEY_UNCHANGED, true)
                    putString(KEY_VIDEO_FX, fxPayload)
                }
                sendReply(replyTo, MSG_RENDERED, out)
                return@evaluateJavascript
            }
            fun commit() {
                if (disposed.get() || renderProcessDead.get()) {
                    sendError(replyTo, "Worker disposed", batchId)
                    return
                }
                val done = AtomicBoolean(false)
                fun finish() {
                    if (done.compareAndSet(false, true)) {
                        runCatching { wv.invalidate() }
                        val out = Bundle().apply {
                            putInt(KEY_BATCH_ID, batchId)
                            putBoolean(KEY_UNCHANGED, false)
                            putString(KEY_VIDEO_FX, fxPayload)
                        }
                        sendReply(replyTo, MSG_RENDERED, out)
                    }
                }
                postDelayed(150L) { finish() }
                try {
                    wv.postVisualStateCallback(
                        visualStateSeq.incrementAndGet(),
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                finish()
                            }
                        },
                    )
                } catch (_: Throwable) {
                    finish()
                }
            }
            if (status != 2) {
                commit()
            } else {
                var tries = 0
                fun pollPending() {
                    if (disposed.get() || renderProcessDead.get()) {
                        sendError(replyTo, "Worker disposed", batchId)
                        return
                    }
                    if (tries >= 500) {
                        sendError(replyTo, "Atlas batch async seek timed out", batchId)
                        return
                    }
                    tries++
                    wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                        if (doneStr?.contains("1") == true) commit() else postDelayed(8L) { pollPending() }
                    }
                }
                postDelayed(4L) { pollPending() }
            }
        }
    }

    private var lastFps: Int = 30
    private var lastTimeOffsetMs: Long = 0L

    private fun teardownAll() {
        disposed.set(true)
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
    }
}

class StudioRenderWorkerService1 : StudioRenderWorkerService(1)

class StudioRenderWorkerService2 : StudioRenderWorkerService(2)
