package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.Clock
import androidx.media3.common.util.Size as Media3Size
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.PiActivityTracker
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.WebViewPdfExporter
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong


/**
 * Still-frame compositor, Blink layout auditor, and PDF exporter extracted from [PiStudioEngine].
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioStillAndPdfRenderer {

    internal fun captureHtmlStillBitmap(
        context: Context,
        html: String,
        baseDir: File?,
        authoredW: Int,
        authoredH: Int,
        outW: Int,
        outH: Int,
        timeMs: Long,
        transparentBg: Boolean = false,
        bgColorArgb: Int = Color.BLACK,
        demuxSession: StudioBinaryDemuxer.StudioDemuxSession? = null,
    ): Bitmap {
        var out: Bitmap? = null
        captureHtmlStillBatch(
            context, html, baseDir, authoredW, authoredH, outW, outH,
            listOf(timeMs), transparentBg, bgColorArgb, demuxSession,
        ) { _, _, bmp -> out = bmp }
        return out ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
    }

    internal fun captureHtmlStillBatch(
        context: Context,
        html: String,
        baseDir: File?,
        authoredW: Int,
        authoredH: Int,
        outW: Int,
        outH: Int,
        timesMs: List<Long>,
        transparentBg: Boolean = false,
        bgColorArgb: Int = Color.BLACK,
        demuxSession: StudioBinaryDemuxer.StudioDemuxSession? = null,
        onFrame: (index: Int, timeMs: Long, bitmap: Bitmap) -> Unit,
    ) {
        if (timesMs.isEmpty()) return
        // Do NOT call WebView.enableSlowWholeDocumentDraw() here: stills render a fixed
        // overflow:hidden viewport (outW x outH), and enabling whole-document draw is a permanent
        // process-wide Chromium flag that disables tile culling and causes cc::TileManager OOM
        // on subsequent multi-tile Atlas renders in the same app session!
        if (!PiStudioEngine.webViewSemaphore.tryAcquire(25, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染队列繁忙，请稍后重试。", stage = "still"))
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val readyLatch = CountDownLatch(1)
        val readyTriggered = AtomicBoolean(false)
        val errRef = AtomicReference<Throwable?>(null)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val copyThreadRef = AtomicReference<HandlerThread?>(null)
        val copyHandlerRef = AtomicReference<Handler?>(null)
        val pooledHostRef = AtomicReference<StudioStillWebViewPool.PooledStillHost?>(null)
        val reusedWarmHostRef = AtomicBoolean(false)
        val hostHealthyRef = AtomicBoolean(true)
        val useHardwareRef = AtomicBoolean(false)
        val visualSeq = AtomicLong(1L)
        val pendingStillSeeks = ConcurrentHashMap<Int, CountDownLatch>()
        val stillSeekSeq = AtomicInteger(0)

        val hasUnifiedVideo = demuxSession != null && demuxSession.hasVideoClips()
        val stripped = if (hasUnifiedVideo) {
            html
        } else {
            StudioTimelineParsingHelpers.stripManagedMediaSrcForOverlay(html, stripVideo = transparentBg, stripAudio = true)
        }
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun postMain(delayMs: Long = 0L, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) { if (!disposed.get()) block() }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun evalSync(wv: WebView, js: String, timeoutMs: Long = 5_000L): String? {
            val l = CountDownLatch(1)
            val res = AtomicReference<String?>(null)
            postMain {
                runCatching { wv.evaluateJavascript(js) { v -> res.set(v); l.countDown() } }
                    .onFailure { l.countDown() }
            }
            l.await(timeoutMs, TimeUnit.MILLISECONDS)
            return res.get()
        }

        /**
         * Forces a non-empty Blink main-thread commit (so Chromium never short-circuits with
         * `COMMIT_NO_UPDATE`) and waits for `WebView.postVisualStateCallback` (`DidActivate()`),
         * proving style/layout/paint/commit and `cc` sync->active tree activation are complete.
         */
        fun awaitCommit(wv: WebView, nudge: Boolean) {
            val l = CountDownLatch(1)
            val done = AtomicBoolean(false)
            fun finish() { if (done.compareAndSet(false, true)) l.countDown() }
            postMain {
                val fireCommit = {
                    postMain(1_500L) { finish() }
                    runCatching {
                        wv.postVisualStateCallback(visualSeq.incrementAndGet(), object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                finish()
                            }
                        })
                    }.onFailure { finish() }
                }
                if (nudge) {
                    runCatching {
                        wv.evaluateJavascript("window.__piStudioNudgeCompositor&&window.__piStudioNudgeCompositor();") { fireCommit() }
                    }.onFailure { fireCommit() }
                } else {
                    fireCommit()
                }
            }
            l.await(1_800L, TimeUnit.MILLISECONDS)
        }

        /**
         * Triggers a real UI-thread draw pass AFTER `DidActivate()` and unblocks strictly AFTER
         * `ViewRootImpl.draw()` has finished `WebView.onDraw()` (`BrowserViewRenderer::OnDrawHardware()`)
         * and `ThreadedRenderer.draw()` has enqueued `DrawFrameTask` onto HWUI `RenderThread`.
         */
        fun awaitNextViewDraw(wv: WebView, timeoutMs: Long = 1_500L) {
            val l = CountDownLatch(1)
            val done = AtomicBoolean(false)
            fun finish() { if (done.compareAndSet(false, true)) l.countDown() }
            postMain {
                val vto = wv.viewTreeObserver
                if (!vto.isAlive) {
                    runCatching { wv.invalidate() }
                    postMain(32L) { finish() }
                    return@postMain
                }
                var listener: ViewTreeObserver.OnDrawListener? = null
                val detach = {
                    listener?.let { ln ->
                        runCatching {
                            val cur = wv.viewTreeObserver
                            if (cur.isAlive) cur.removeOnDrawListener(ln)
                        }
                    }
                    listener = null
                }
                listener = ViewTreeObserver.OnDrawListener {
                    // Posting from inside dispatchOnDraw() executes on the next main-looper turn,
                    // strictly AFTER ViewRootImpl.draw() returns and DrawFrameTask is on RenderThread.
                    postMain {
                        detach()
                        finish()
                    }
                }
                vto.addOnDrawListener(listener)
                postMain(timeoutMs) {
                    detach()
                    finish()
                }
                runCatching { wv.invalidate() }
            }
            l.await(timeoutMs + 200L, TimeUnit.MILLISECONDS)
        }

        /**
         * Deterministic hardware still capture:
         * 1. `awaitCommit(nudge=true)` guarantees Blink commit + `cc` tree activation (`DidActivate()`).
         * 2. `awaitNextViewDraw(wv)` guarantees `ViewRootImpl.draw()` ran `BrowserViewRenderer::OnDrawHardware()`
         *    and enqueued `DrawFrameTask` (`HardwareRenderer::DrawAndSwap()` + `eglSwapBuffers()`) onto `RenderThread`.
         * 3. `PixelCopy.request(pres.window)` posts `Readback::copySurfaceInto(window)` to the exact same
         *    `RenderThread` FIFO queue strictly AFTER `DrawFrameTask`, waits on the GPU render fence
         *    (`sync_wait`), and copies the freshly-swapped `AHardwareBuffer` with zero ImageReader race.
         */
        fun captureHardwareFrame(pres: android.app.Presentation, wv: WebView, copyHandler: Handler): Bitmap {
            awaitCommit(wv, nudge = true)
            awaitNextViewDraw(wv)
            val win = pres.window ?: throw IllegalStateException("Presentation window unavailable")
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val copyLatch = CountDownLatch(1)
            val copyStatus = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
            val copyErr = AtomicReference<Throwable?>(null)
            postMain {
                try {
                    PixelCopy.request(
                        win,
                        bmp,
                        { status ->
                            copyStatus.set(status)
                            copyLatch.countDown()
                        },
                        copyHandler,
                    )
                } catch (t: Throwable) {
                    copyErr.set(t)
                    copyLatch.countDown()
                }
            }
            val finished = copyLatch.await(3_000L, TimeUnit.MILLISECONDS)
            copyErr.get()?.let {
                runCatching { bmp.recycle() }
                throw it
            }
            if (!finished || copyStatus.get() != PixelCopy.SUCCESS) {
                runCatching { bmp.recycle() }
                throw IllegalStateException("PixelCopy 采集静帧失败（finished=$finished, status=${copyStatus.get()}）")
            }
            return bmp
        }

        fun captureSoftwareFrame(wv: WebView): Bitmap {
            awaitCommit(wv, nudge = false)
            val l = CountDownLatch(1)
            val out = AtomicReference<Bitmap?>(null)
            val drawErr = AtomicReference<Throwable?>(null)
            postMain {
                try {
                    if (wv.width != outW || wv.height != outH) {
                        wv.measure(View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY))
                        wv.layout(0, 0, outW, outH)
                        StudioWebViewRuntime.applyDeterministicScale(wv)
                    }
                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(if (transparentBg) Color.TRANSPARENT else Color.BLACK)
                    wv.draw(Canvas(bmp))
                    out.set(bmp)
                } catch (t: Throwable) {
                    drawErr.set(t)
                } finally {
                    l.countDown()
                }
            }
            l.await(5_000L, TimeUnit.MILLISECONDS)
            drawErr.get()?.let { throw it }
            return out.get() ?: throw IllegalStateException("Software WebView draw timed out")
        }

        try {
            postMain {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = if (transparentBg) null else context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var wv: WebView? = null

                    if (!transparentBg && activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val pooled = StudioStillWebViewPool.acquireOnMain(
                            context = context,
                            activity = activity,
                            dm = dm,
                            outW = outW,
                            outH = outH,
                            bgColorArgb = bgColorArgb,
                        )
                        if (pooled != null) {
                            pooledHostRef.set(pooled)
                            reusedWarmHostRef.set(pooled.isWarm)
                            wv = pooled.webView
                            wvRef.set(pooled.webView)
                            presRef.set(pooled.presentation)
                            vdRef.set(pooled.virtualDisplay)
                            readerRef.set(pooled.imageReader)
                            copyThreadRef.set(pooled.copyThread)
                            copyHandlerRef.set(pooled.copyHandler)
                            usePresentation = true
                        }
                    }

                    if (wv == null) {
                        val hostContext = StudioWebViewRuntime.create160DpiContext(context)
                        wv = WebView(hostContext).apply {
                            setBackgroundColor(if (transparentBg) Color.TRANSPARENT else bgColorArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        }
                        wvRef.set(wv)
                    }
                    val activeWv = wv
                    val stillBridge = object {
                        @JavascriptInterface
                        fun onAssetsReady(errorMsg: String?) {
                            if (disposed.get()) return
                            if (!errorMsg.isNullOrBlank()) {
                                errRef.compareAndSet(null, IllegalStateException(errorMsg))
                            }
                            readyLatch.countDown()
                        }

                        @JavascriptInterface
                        fun onSeekDone(token: Int, statusCode: Int) {
                            pendingStillSeeks.remove(token)?.countDown()
                        }
                    }
                    activeWv.addJavascriptInterface(stillBridge, "__piStudioNative")

                    fun triggerAssetsReady() {
                        if (!readyTriggered.compareAndSet(false, true) || disposed.get()) return
                        activeWv.evaluateJavascript("(function(){try{if(window.__piStudioAssetsReady===true)return '1';if(window.__piStudioWaitReady){window.__piStudioWaitReady();return '2';}return '1';}catch(e){return '1';}})();") { initial ->
                            if (initial?.contains("1") == true) {
                                readyLatch.countDown()
                                return@evaluateJavascript
                            }
                            // Event-push onAssetsReady() normally wakes readyLatch immediately;
                            // keep a gentle safety fallback poll in case a bare page omitted the shim.
                            var tries = 0
                            fun pollAssetsFallback() {
                                if (disposed.get() || readyLatch.count == 0L || tries >= 80) { readyLatch.countDown(); return }
                                tries++
                                activeWv.evaluateJavascript("window.__piStudioAssetsReady === true ? '1' : '0'") { res ->
                                    if (res?.contains("1") == true) readyLatch.countDown() else postMain(100L) { pollAssetsFallback() }
                                }
                            }
                            postMain(120L) { pollAssetsFallback() }
                        }
                    }

                    val useScaledIframe = StudioTileAtlas.needsViewportScale(authoredW, authoredH, outW, outH) &&
                        !StudioTileAtlas.htmlUsesParentWindow(stripped)
                    val stillSessionPrefix = if (useScaledIframe) StudioWebViewRuntime.nextRenderCacheSessionPrefix() else ""
                    val stillInnerPath = "${stillSessionPrefix}index.html"
                    val stillHostPath = "${stillSessionPrefix}__pi_scaled_host.html"
                    val preparedInnerHtmlRef = AtomicReference<String>("")

                    activeWv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            demuxSession?.intercept(req)?.let { return it }
                            val innerHtml = preparedInnerHtmlRef.get()
                            if (
                                useScaledIframe &&
                                innerHtml.isNotEmpty() &&
                                req.url?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                req.url?.path == stillInnerPath
                            ) {
                                return WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    200,
                                    "OK",
                                    mapOf("Cache-Control" to "no-store"),
                                    java.io.ByteArrayInputStream(innerHtml.toByteArray(Charsets.UTF_8)),
                                )
                            }
                            return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            hostHealthyRef.set(false)
                            errRef.compareAndSet(null, IllegalStateException("WebView render process exited during still capture"))
                            for (k in ArrayList(pendingStillSeeks.keys)) {
                                pendingStillSeeks.remove(k)?.countDown()
                            }
                            val pooled = pooledHostRef.getAndSet(null)
                            if (pooled != null) {
                                StudioStillWebViewPool.destroyOnMain(pooled)
                                wvRef.set(null); presRef.set(null); vdRef.set(null); readerRef.set(null)
                                copyThreadRef.set(null); copyHandlerRef.set(null)
                            } else if (view != null && wvRef.compareAndSet(view, null)) {
                                runCatching { view.destroy() }
                            }
                            readyLatch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            if (url.isNullOrBlank() || url == "about:blank") return
                            postMain(5000L) { triggerAssetsReady() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (url.isNullOrBlank() || url == "about:blank") return
                            triggerAssetsReady()
                        }
                    }

                    val videoHubManifestJson = if (hasUnifiedVideo) demuxSession!!.buildJsClipsManifestJson() else ""
                    val maxVideoCanvasDim = max(outW, outH).coerceIn(360, 3840)

                    fun startDocumentLoad() {
                        if (useScaledIframe) {
                            val innerPrepared = StudioWebViewClockShim.injectDeterministicClockShim(
                                html = stripped, authoredW = authoredW, authoredH = authoredH,
                                renderW = authoredW, renderH = authoredH, transparentBg = transparentBg,
                                disableWillChange = !usePresentation,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasUnifiedVideo,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                            )
                            preparedInnerHtmlRef.set(innerPrepared)
                            val innerUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$stillInnerPath"
                            val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$stillHostPath"
                            val hostHtml = StudioTileAtlas.buildScaledViewportHostHtml(
                                authoredW = authoredW,
                                authoredH = authoredH,
                                renderW = outW,
                                renderH = outH,
                                innerUrl = innerUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBg,
                            )
                            activeWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                        } else {
                            val prepared = StudioWebViewClockShim.injectDeterministicClockShim(
                                html = stripped, authoredW = authoredW, authoredH = authoredH,
                                renderW = outW, renderH = outH, transparentBg = transparentBg,
                                disableWillChange = !usePresentation,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasUnifiedVideo,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                            )
                            activeWv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
                        }
                    }

                    if (usePresentation) {
                        useHardwareRef.set(true)
                        if (reusedWarmHostRef.get()) {
                            startDocumentLoad()
                        } else {
                            StudioWebViewRuntime.awaitPresentationLayoutThen(
                                wv = activeWv,
                                targetW = outW,
                                targetH = outH,
                                mainHandler = mainHandler,
                                callbackToken = callbackToken,
                                isDisposed = { disposed.get() },
                            ) {
                                startDocumentLoad()
                            }
                        }
                    } else {
                        useHardwareRef.set(false)
                        activeWv.measure(View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY))
                        activeWv.layout(0, 0, outW, outH)
                        StudioWebViewRuntime.applyDeterministicScale(activeWv)
                        startDocumentLoad()
                    }
                } catch (t: Throwable) {
                    hostHealthyRef.set(false)
                    errRef.set(t)
                    readyLatch.countDown()
                }
            }

            if (!readyLatch.await(18, TimeUnit.SECONDS)) {
                hostHealthyRef.set(false)
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧页面初始化超时（18s）。", stage = "still"))
            }
            errRef.get()?.let {
                hostHealthyRef.set(false)
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still"))
            }
            val wv = wvRef.get() ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧 WebView 不可用。", stage = "still"))
            val activePres = presRef.get()
            val copyHandler = copyHandlerRef.get()
            val useHardware = useHardwareRef.get() && !transparentBg && activePres != null && copyHandler != null

            // Prime HardwareRenderer once on cold Presentation hosts so BrowserViewRenderer populates
            // external_draw_constraints_ and cc::TileManager memory budget BEFORE first capture.
            if (useHardware && !reusedWarmHostRef.get()) {
                awaitCommit(wv, nudge = true)
                awaitNextViewDraw(wv)
            }

            var cachedOverlay: Bitmap? = null
            val seekWaitTimeoutMs = if (hasUnifiedVideo) 12_000L else 6_000L
            fun runSeekAndWait(timeMs: Long, forceRepaint: Boolean): Int {
                val tok = stillSeekSeq.incrementAndGet()
                val latch = CountDownLatch(1)
                pendingStillSeeks[tok] = latch
                val raw = evalSync(wv, "window.__piStudioSeek ? window.__piStudioSeek($timeMs, $forceRepaint, $tok) : '1';")
                val status = StudioWebViewClockShim.parseSeekFrameDirective(raw, outH).statusCode
                if (status == 2) {
                    val woke = latch.await(seekWaitTimeoutMs, TimeUnit.MILLISECONDS)
                    pendingStillSeeks.remove(tok)
                    if (!woke && !disposed.get() && errRef.get() == null) {
                        // Safety fallback if native push missed
                        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000L)
                        while (!disposed.get() && errRef.get() == null && System.nanoTime() < deadline) {
                            if (evalSync(wv, "window.__piStudioSeekPending === 0 ? '1' : '0'", 500L)?.contains("1") == true) break
                            Thread.sleep(12L)
                        }
                    }
                } else {
                    pendingStillSeeks.remove(tok)
                }
                return status
            }
            try {
                for ((idx, timeMs) in timesMs.withIndex()) {
                    errRef.get()?.let { throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still")) }
                    // Batch fast path: if the HTML visual state is unchanged from the previous
                    // captured frame (JS returns status 3), reuse the cached bitmap and skip the whole
                    // seek/commit/PixelCopy chain. Only enabled for multi-frame batches.
                    val reusable = timesMs.size > 1 && cachedOverlay?.isRecycled == false
                    var pass1Done = false
                    if (reusable) {
                        val probeStatus = runSeekAndWait(timeMs, forceRepaint = false)
                        if (probeStatus == 3) {
                            val copy = cachedOverlay!!.copy(Bitmap.Config.ARGB_8888, false)
                                ?: throw IllegalStateException("静帧复用复制失败")
                            try {
                                onFrame(idx, timeMs, copy)
                            } catch (t: Throwable) {
                                runCatching { if (!copy.isRecycled) copy.recycle() }
                                throw t
                            }
                            continue
                        }
                        pass1Done = true
                    }
                    // 2-pass seek total: pass 1 reveals timed clips & decodes video/<img>; pass 2 locks
                    // CSS/GSAP animations. When reusable probe already ran pass 1, run only 1 lock pass
                    // (eliminating the redundant 3rd seek per frame on multi-frame review batches).
                    val seekPasses = if (pass1Done) 1 else 2
                    repeat(seekPasses) {
                        runSeekAndWait(timeMs, forceRepaint = true)
                    }

                    val bmp = if (useHardware) {
                        captureHardwareFrame(activePres!!, wv, copyHandler!!)
                    } else {
                        captureSoftwareFrame(wv)
                    }
                    if (timesMs.size > 1) {
                        val owned = runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                        if (owned != null) {
                            cachedOverlay?.let { old -> runCatching { if (!old.isRecycled) old.recycle() } }
                            cachedOverlay = owned
                        } else {
                            cachedOverlay?.let { old -> runCatching { if (!old.isRecycled) old.recycle() } }
                            cachedOverlay = null
                        }
                        try {
                            onFrame(idx, timeMs, bmp)
                        } catch (t: Throwable) {
                            runCatching { if (!bmp.isRecycled) bmp.recycle() }
                            throw t
                        }
                    } else {
                        onFrame(idx, timeMs, bmp)
                    }
                }
            } finally {
                cachedOverlay?.let { old -> runCatching { if (!old.isRecycled) old.recycle() } }
            }
        } catch (t: Throwable) {
            hostHealthyRef.set(false)
            throw t
        } finally {
            if (hasUnifiedVideo) {
                wvRef.get()?.let { activeWv ->
                    runCatching {
                        evalSync(
                            activeWv,
                            "(function(){try{if(window.__piDisposeVideoHub)window.__piDisposeVideoHub();else if(window.__piVideoHub&&window.__piVideoHub.dispose)window.__piVideoHub.dispose();}catch(e){}})();",
                            600L,
                        )
                    }
                }
            }
            disposed.set(true)
            for (k in ArrayList(pendingStillSeeks.keys)) {
                pendingStillSeeks.remove(k)?.countDown()
            }
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                val pooled = pooledHostRef.getAndSet(null)
                if (pooled != null) {
                    StudioStillWebViewPool.releaseOnMain(pooled, healthy = hostHealthyRef.get() && errRef.get() == null)
                    presRef.set(null); wvRef.set(null); vdRef.set(null); readerRef.set(null)
                    copyThreadRef.set(null); copyHandlerRef.set(null)
                } else {
                    runCatching { presRef.getAndSet(null)?.dismiss() }
                    runCatching { wvRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                    runCatching { vdRef.getAndSet(null)?.release() }
                    runCatching { readerRef.getAndSet(null)?.let { it.setOnImageAvailableListener(null, null); it.close() } }
                    runCatching { copyThreadRef.getAndSet(null)?.quitSafely() }
                    copyHandlerRef.set(null)
                }
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }
    }

    fun pdf(context: Context, spec: JSONObject): JSONObject {
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        val rawHtml = spec.optString("html", "").trim()
        val rawPath = spec.optString("htmlPath", "").ifBlank {
            spec.optString("projectPath", "").ifBlank { spec.optString("entry", "") }
        }.trim()
        val rawProjectDir = spec.optString("projectDir", "").trim()
        var baseDir: File? = null
        val htmlContent = when {
            rawHtml.isNotEmpty() -> {
                if (rawProjectDir.isNotEmpty()) baseDir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                rawHtml
            }
            rawPath.isNotEmpty() -> {
                val maybeDir = MediaPathResolver.resolveExistingDirectory(context, rawPath)
                val f = if (maybeDir != null && maybeDir.isDirectory) {
                    PiStudioEngine.resolveHtmlEntryInDirectory(maybeDir) ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "目录中未找到 index.html：$rawPath", stage = "validation"),
                    )
                } else {
                    MediaPathResolver.resolveExistingFile(context, rawPath)
                }
                baseDir = f.parentFile
                f.readText(Charsets.UTF_8)
            }
            rawProjectDir.isNotEmpty() -> {
                val dir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$rawProjectDir", stage = "validation"),
                    )
                val f = PiStudioEngine.resolveHtmlEntryInDirectory(dir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                    )
                baseDir = dir
                f.readText(Charsets.UTF_8)
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "pdf 需要提供 html 或 htmlPath。", stage = "validation"),
            )
        }
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.ifBlank { null },
            defaultName = "studio_doc_${System.currentTimeMillis()}.pdf",
        )
        outFile.parentFile?.mkdirs()

        if (!PiStudioEngine.webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 渲染队列繁忙，请稍后重试。", stage = "pdf"))
        }

        val options = WebViewPdfExporter.parseOptions(spec, htmlContent)
        val viewportW = spec.optInt("viewportWidth", 1080).coerceIn(320, 2400)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val readyLatch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val readyTriggered = AtomicBoolean(false)
        val docHeightRef = AtomicReference(1400)
        val errRef = AtomicReference<Throwable?>(null)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!disposed.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        try {
            postMainDelayed(0L) {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var vd: VirtualDisplay? = null
                    var pres: android.app.Presentation? = null
                    val pdfWvHolder = AtomicReference<WebView?>(null)

                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(viewportW, 1600, PixelFormat.RGBA_8888, 2)
                        val createdVd = StudioWebViewRuntime.createRenderVirtualDisplay(
                            dm, "PiStudioPdf_${System.nanoTime()}", viewportW, 1600, r.surface,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            pres = object : android.app.Presentation(
                                activity,
                                createdVd.display,
                                android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                            ) {
                                override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                    super.onCreate(savedInstanceState)
                                    val contentWv = pdfWvHolder.get() ?: return
                                    setContentView(contentWv, android.view.ViewGroup.LayoutParams(viewportW, 1600))
                                    StudioWebViewRuntime.configurePresentationWindow(window, viewportW, 1600, translucent = false)
                                }
                            }
                            presRef.set(pres)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val hostContext: Context = if (usePresentation && pres != null) {
                        StudioWebViewRuntime.presentationWebViewContext(pres)
                    } else {
                        StudioWebViewRuntime.create160DpiContext(appContext)
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(options.backgroundColor)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    pdfWvHolder.set(wv)
                    wvRef.set(wv)

                    fun triggerMeasure() {
                        if (!readyTriggered.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0, 600)") { raw ->
                            val h = raw?.trim()?.toDoubleOrNull()?.roundToInt()?.coerceIn(400, 32000) ?: 1600
                            docHeightRef.set(h)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, h)
                            postMainDelayed(80L) { readyLatch.countDown() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(appContext, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            errRef.compareAndSet(null, IllegalStateException("WebView render process exited during PDF capture"))
                            if (view != null && wvRef.compareAndSet(view, null)) {
                                runCatching { view.destroy() }
                            }
                            readyLatch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            postMainDelayed(900L) { triggerMeasure() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            triggerMeasure()
                        }
                    }

                    val sanitizedPdfHtml = StudioWebViewClockShim.stripViewportMetaTags(htmlContent)
                    if (usePresentation && vd != null && pres != null) {
                        try {
                            pres.show()
                            StudioWebViewRuntime.awaitPresentationLayoutThen(
                                wv = wv,
                                targetW = viewportW,
                                targetH = 1600,
                                mainHandler = mainHandler,
                                callbackToken = callbackToken,
                                isDisposed = { disposed.get() },
                            ) {
                                wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                            }
                        } catch (_: Throwable) {
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, 1600)
                            StudioWebViewRuntime.applyDeterministicScale(wv)
                            wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, viewportW, 1600)
                        StudioWebViewRuntime.applyDeterministicScale(wv)
                        wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                    }
                } catch (t: Throwable) {
                    errRef.set(t)
                    readyLatch.countDown()
                }
            }

            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载超时（15s）。", stage = "pdf"))
            }
            errRef.get()?.let {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载失败：${it.message}", stage = "pdf"))
            }
            val wv = wvRef.get() ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "PDF WebView 初始化失败。", stage = "pdf"),
            )
            val result = WebViewPdfExporter.export(
                webView = wv,
                viewportWidthPx = viewportW,
                documentHeightPx = docHeightRef.get(),
                outFile = outFile,
                options = options,
            )
            val guestPdf = MediaPathResolver.toGuestPath(context, outFile)
            result.put("path", guestPdf)
            result.put("outputPath", guestPdf)
            result.put("hostPath", outFile.absolutePath)
            result.put("bytes", outFile.length())
            result.put("sizeBytes", outFile.length())
            return result
        } finally {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presRef.getAndSet(null)?.dismiss() }
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                runCatching { vdRef.getAndSet(null)?.release() }
                runCatching { readerRef.getAndSet(null)?.close() }
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }
    }

}
