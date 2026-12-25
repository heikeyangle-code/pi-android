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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated pure-renderer Service hosting a hardware-accelerated System [WebView] inside a
 * standard [Presentation] backed by a cross-process [Surface] received from
 * the main process's single Media3 encoder pipeline.
 *
 * Strictly render-only:
 * - Zero `MediaCodec` instances.
 * - Zero MP4 files or disk splicing.
 * - Zero CPU pixel readback (frames flow directly over Android's GPU `BufferQueue`).
 */
abstract class StudioSurfaceRendererService(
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
    private val msgChannel = StudioGpuEffects.StudioWebMessageChannel()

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
            putString(KEY_ERROR_MESSAGE, error)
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

        val baseDirPath = data.getString(KEY_BASE_DIR)
        val baseDir = baseDirPath?.takeIf { it.isNotBlank() }?.let { File(it) }
        val capturedCwd = data.getString(KEY_CWD)
        val tileW = data.getInt(KEY_TILE_W, 1920).coerceIn(64, 4096)
        val tileH = data.getInt(KEY_TILE_H, 1080).coerceIn(64, 4096)
        val authoredW = data.getInt(KEY_AUTHORED_W, tileW).coerceAtLeast(1)
        val authoredH = data.getInt(KEY_AUTHORED_H, tileH).coerceAtLeast(1)
        val cols = data.getInt(KEY_ATLAS_COLS, 1).coerceIn(1, 2)
        val rows = data.getInt(KEY_ATLAS_ROWS, 1).coerceIn(1, 2)
        val bgColor = data.getInt(KEY_BG_COLOR, Color.BLACK)
        val initTimes = data.getDoubleArray(KEY_INIT_TIMES_MS) ?: doubleArrayOf(0.0)

        val layout = StudioTileAtlas.AtlasLayout(cols = cols, rows = rows, tileW = tileW, tileH = tileH)
        atlasLayout = layout

        preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
            html = rawHtml,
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
        val maxHz = StudioRenderBoost.queryMaxDisplayRefreshRate(this)
        val vd = runCatching {
            StudioGpuEffects.createRenderVirtualDisplay(
                dm = dm,
                name = "PiStudioR${workerIndex}_${System.nanoTime()}",
                w = layout.atlasW,
                h = layout.atlasH,
                surface = surface,
                requestedRefreshRateHz = maxHz,
            )
        }.getOrNull()
        if (vd == null) {
            sendError(replyTo, "createVirtualDisplay failed in :studio_render_$workerIndex")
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
                        context = this@StudioSurfaceRendererService,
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
                    msgChannel.close()
                    if (readySignaled.compareAndSet(false, true)) {
                        sendError(replyTo, "Remote WebView render process exited (didCrash=${detail?.didCrash() == true})")
                    }
                    teardownAll()
                    return true
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    val tv = view ?: return
                    postDelayed(5_000L) {
                        if (!readySignaled.get()) waitAssetsReady(tv, initTimes, readySignaled, replyTo)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    val tv = view ?: return
                    waitAssetsReady(tv, initTimes, readySignaled, replyTo)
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
                    val hostHtml = StudioTileAtlas.buildAtlasHostHtml(layout, tileUrl, bgColor)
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
        initTimes: DoubleArray,
        readySignaled: AtomicBoolean,
        replyTo: Messenger?,
    ) {
        if (readySignaled.get() || disposed.get() || renderProcessDead.get()) return
        msgChannel.attach(targetView, mainHandler)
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
                        cleaned == "1" -> primeDoubleBarrier(targetView, initTimes, readySignaled, replyTo)
                        else -> postDelayed(16L) { pollOnce() }
                    }
                }
            }
            postDelayed(8L) { pollOnce() }
        }
    }

    private fun commitWithVisualState(wv: WebView, watchdogMs: Long = 150L, onDone: () -> Unit) {
        val done = AtomicBoolean(false)
        fun finish() {
            if (done.compareAndSet(false, true)) onDone()
        }
        runCatching { wv.invalidate() }
        postDelayed(watchdogMs) { finish() }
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

    /**
     * Double-barrier prime ensures Chromium tile rasterization and shader compile finish AND at
     * least one real GPU buffer is posted into the cross-process [Surface] before `MSG_READY`.
     */
    private fun primeDoubleBarrier(
        wv: WebView,
        initTimes: DoubleArray,
        readySignaled: AtomicBoolean,
        replyTo: Messenger?,
    ) {
        val script = buildSeekScript(initTimes, forceRepaint = true)
        wv.evaluateJavascript(script) {
            fun waitPrimeAsync(tries: Int) {
                if (disposed.get() || renderProcessDead.get() || readySignaled.get()) return
                if (tries > 500) {
                    if (readySignaled.compareAndSet(false, true)) {
                        sendError(replyTo, "Remote prime async seek timed out")
                    }
                    return
                }
                wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                    if (doneStr?.contains("1") == true) {
                        commitWithVisualState(wv, 300L) {
                            if (disposed.get() || renderProcessDead.get() || readySignaled.get()) return@commitWithVisualState
                            wv.evaluateJavascript(
                                "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return '1';})()",
                            ) {
                                commitWithVisualState(wv, 300L) {
                                    if (readySignaled.compareAndSet(false, true) && !disposed.get() && !renderProcessDead.get()) {
                                        sendReply(replyTo, MSG_READY)
                                    }
                                }
                            }
                        }
                    } else {
                        postDelayed(4L) { waitPrimeAsync(tries + 1) }
                    }
                }
            }
            waitPrimeAsync(0)
        }
    }

    private fun buildSeekScript(timesMs: DoubleArray, forceRepaint: Boolean): String {
        val forceLit = if (forceRepaint) "true" else "false"
        val nudge = if (forceRepaint) {
            "if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();"
        } else {
            ""
        }
        return if (atlasLayout.isTiled) {
            val arrLit = timesMs.joinToString(prefix = "[", postfix = "]", separator = ",") {
                String.format(Locale.US, "%.3f", it)
            }
            "(function(){${nudge}return window.__piStudioSeekBatch?window.__piStudioSeekBatch($arrLit,$forceLit):'0';})()"
        } else {
            val t = if (timesMs.isNotEmpty()) timesMs[0] else 0.0
            val tLit = String.format(Locale.US, "%.3f", t)
            "(function(){${nudge}return window.__piStudioSeek?window.__piStudioSeek($tLit,$forceLit):'1';})()"
        }
    }

    private fun handleRenderBatch(data: Bundle?, replyTo: Messenger?) {
        val wv = webView
        val batchId = data?.getInt(KEY_BATCH_ID, -1) ?: -1
        val timesMs = data?.getDoubleArray(KEY_TIMES_MS)
        if (wv == null || disposed.get() || renderProcessDead.get() || batchId < 0 || timesMs == null || timesMs.isEmpty()) {
            sendError(replyTo, "Renderer unavailable for batch $batchId", batchId = batchId)
            return
        }
        val onSeekResult: (String?) -> Unit = onSeek@{ raw ->
            if (disposed.get() || renderProcessDead.get()) {
                sendError(replyTo, "Renderer disposed during batch $batchId", batchId = batchId)
                return@onSeek
            }
            if (raw != null && raw.startsWith("ERR:")) {
                sendError(replyTo, raw.removePrefix("ERR:"), batchId = batchId)
                return@onSeek
            }
            val cleaned = raw?.trim()?.removeSurrounding("\"").orEmpty()
            if (cleaned == "0") {
                wv.evaluateJavascript("window.__piBatchError || 'Batch seek failed'") { errRaw ->
                    sendError(replyTo, errRaw?.trim()?.removeSurrounding("\"") ?: "Batch seek failed", batchId = batchId)
                }
                return@onSeek
            }
            val unchanged = cleaned == "3"
            val isAsync = cleaned == "2"

            fun finishBatch(forceChanged: Boolean) {
                val replyUnchanged = !forceChanged && unchanged
                if (replyUnchanged) {
                    sendReply(
                        replyTo,
                        MSG_BATCH_DONE,
                        Bundle().apply {
                            putInt(KEY_BATCH_ID, batchId)
                            putBoolean(KEY_UNCHANGED, true)
                        },
                    )
                } else {
                    commitWithVisualState(wv, 150L) {
                        sendReply(
                            replyTo,
                            MSG_BATCH_DONE,
                            Bundle().apply {
                                putInt(KEY_BATCH_ID, batchId)
                                putBoolean(KEY_UNCHANGED, false)
                            },
                        )
                    }
                }
            }

            if (!isAsync) {
                finishBatch(forceChanged = false)
            } else {
                var tries = 0
                fun pollAsync() {
                    if (disposed.get() || renderProcessDead.get()) {
                        sendError(replyTo, "Renderer exited during async batch $batchId", batchId = batchId)
                        return
                    }
                    if (tries >= 2500) {
                        sendError(replyTo, "Async seek timed out (5s) in batch $batchId", batchId = batchId)
                        return
                    }
                    tries++
                    msgChannel.pollPending(wv) { doneStr ->
                        if (doneStr?.contains("1") == true) {
                            finishBatch(forceChanged = true)
                        } else {
                            postDelayed(2L) { pollAsync() }
                        }
                    }
                }
                postDelayed(2L) { pollAsync() }
            }
        }
        if (atlasLayout.isTiled) {
            msgChannel.seekBatch(wv, timesMs, forceRepaint = false, onResult = onSeekResult)
        } else {
            msgChannel.seek(wv, timesMs[0], forceRepaint = false, onResult = onSeekResult)
        }
    }

    private fun teardownAll() {
        disposed.set(true)
        msgChannel.close()
        mainHandler.removeCallbacksAndMessages(callbackToken)
        runCatching { presentation?.dismiss() }
        presentation = null
        runCatching {
            webView?.let {
                it.stopLoading()
                it.onPause()
                it.destroy()
            }
        }
        webView = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { targetSurface?.release() }
        targetSurface = null
        preparedTileHtml = ""
    }

    companion object {
        const val MSG_INIT = 1
        const val MSG_RENDER_BATCH = 2
        const val MSG_SHUTDOWN = 3
        const val MSG_READY = 10
        const val MSG_BATCH_DONE = 11
        const val MSG_ERROR = 12

        const val KEY_SURFACE = "surface"
        const val KEY_HTML_PATH = "htmlPath"
        const val KEY_BASE_DIR = "baseDir"
        const val KEY_CWD = "cwd"
        const val KEY_TILE_W = "tileW"
        const val KEY_TILE_H = "tileH"
        const val KEY_AUTHORED_W = "authoredW"
        const val KEY_AUTHORED_H = "authoredH"
        const val KEY_ATLAS_COLS = "atlasCols"
        const val KEY_ATLAS_ROWS = "atlasRows"
        const val KEY_BG_COLOR = "bgColor"
        const val KEY_INIT_TIMES_MS = "initTimesMs"
        const val KEY_BATCH_ID = "batchId"
        const val KEY_TIMES_MS = "timesMs"
        const val KEY_UNCHANGED = "unchanged"
        const val KEY_ERROR_MESSAGE = "errorMessage"
    }
}

class StudioSurfaceRendererService1 : StudioSurfaceRendererService(1)
class StudioSurfaceRendererService2 : StudioSurfaceRendererService(2)
