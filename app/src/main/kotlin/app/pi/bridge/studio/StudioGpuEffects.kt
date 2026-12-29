package app.pi.bridge.studio

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.view.Surface
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Pi Media Architecture v5 — Unified Deterministic WebView + WebCodecs Compositor.
 *
 * Coordinates offscreen WebView lifecycle, VirtualDisplay/Presentation hosting, 2x2/3x3 Tile Atlas
 * prefetch/seek state machine, per-session native `MediaExtractor` binary demuxing for WebCodecs
 * hardware `VideoDecoder`, and delegates OpenGL OES passthrough blitting to
 * [StudioWebViewCompositorGl].
 */
@OptIn(UnstableApi::class)
object StudioGpuEffects {

    private class PrefetchJob(
        val batchStart: Int,
        val seq: Int,
        val startedAtMs: Long = android.os.SystemClock.uptimeMillis(),
        val latch: CountDownLatch = CountDownLatch(1),
        val error: AtomicReference<Throwable?> = AtomicReference(null),
        val unchanged: AtomicBoolean = AtomicBoolean(false),
        val visualStateTimedOut: AtomicBoolean = AtomicBoolean(false),
    )

    class WebViewOesCompositeEffect internal constructor(
        private val html: String,
        private val baseDir: File?,
        private val authoredWidth: Int,
        private val authoredHeight: Int,
        private val durationMs: Long,
        private val timeOffsetMs: Long = 0L,
        private val staticSinglePaint: Boolean = false,
        private val staticFadeInMs: Long = 0L,
        private val staticFadeOutMs: Long = 0L,
        private val transparentBackground: Boolean = false,
        private val requestCwd: String? = MediaPathResolver.currentRequestCwd(),
        private val fps: Int = 30,
        private val totalFrames: Int = 0,
        private val bgColorArgb: Int = Color.BLACK,
        private val outputWidth: Int = 0,
        private val outputHeight: Int = 0,
        private val demuxSession: StudioBinaryDemuxer.StudioDemuxSession? = null,
        private val onFrameProgress: ((localMs: Long) -> Unit)? = null,
    ) : GlEffect {

        private val atlasBatchRetryTimeouts = longArrayOf(2500L, 5000L, 8000L)

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
            val safeFps = fps.coerceIn(1, 120)
            val hasDemuxVideos = demuxSession != null && demuxSession.hasVideoClips()
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val callbackToken = Any()
                private val released = AtomicBoolean(false)
                // Dedicated callback thread prevents SurfaceTexture.onFrameAvailable from stalling
                // on Looper-less GL threads or competing with UI/WebView work on the main Looper.
                private val oesCallbackThread = HandlerThread("PiStudioOesCallback").apply { start() }
                private val oesCallbackHandler = Handler(oesCallbackThread.looper)
                private val gl = StudioWebViewCompositorGl(
                    transparentBackground = transparentBackground,
                )
                private val alphaRasterizer = StudioWebViewAlphaRasterizer(
                    transparentBackground = transparentBackground,
                    bgColorArgb = bgColorArgb,
                )
                private val cacheSessionPrefix = StudioWebViewRuntime.nextRenderCacheSessionPrefix()
                private val sessionTilePath = "${cacheSessionPrefix}index.html"
                private val sessionHostPath = "${cacheSessionPrefix}__pi_atlas_host.html"
                private val surfaceTexture = SurfaceTexture(gl.oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val frameAvailable = AtomicBoolean(false)
                private val pendingFrameCount = AtomicInteger(0)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                private val frameLock = Object()
                private var hasRenderedOverlayFrame = false
                private val visualStateSeq = AtomicLong(0L)
                private val renderProcessDead = AtomicBoolean(false)
                private val webViewRef = AtomicReference<WebView?>(null)
                private val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
                private val presentationRef = AtomicReference<android.app.Presentation?>(null)
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Long.MIN_VALUE
                private var lastProgressCallbackUptimeMs = 0L
                private var lastReportedLocalMs = -1L
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)
                private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH)
                @Volatile
                private var preparedTileHtmlBytes: ByteArray = ByteArray(0)
                private var loadedBatchStartFrame: Int = Int.MIN_VALUE
                private var effectiveTotalFrames: Int = 0
                @Volatile
                private var activePrefetch: PrefetchJob? = null
                private var atlasBatchSeq: Int = 0
                @Volatile
                private var batchDurationEmaMs: Double = 0.0
                private val fullTileBounds = floatArrayOf(0f, 0f, 1f, 1f)
                private var currentTileBounds = fullTileBounds
                private var tileUvTable: Array<FloatArray> = arrayOf(fullTileBounds)

                init {
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            synchronized(frameLock) {
                                pendingFrameCount.incrementAndGet()
                                frameAvailable.set(true)
                                frameLock.notifyAll()
                            }
                        },
                        oesCallbackHandler,
                    )
                }

                // CRITICAL: Always schedule via mainHandler (Message.obtain) instead of View.postDelayed!
                // On Android API 24+, View.postDelayed on a detached WebView (mAttachInfo == null) NEVER
                // executes until dispatchAttachedToWindow(), which deadlocks offscreen software WebViews!
                private fun postMainDelayed(delayMs: Long, block: () -> Unit) {
                    if (released.get()) return
                    val msg = Message.obtain(mainHandler) {
                        if (!released.get()) block()
                    }
                    msg.obj = callbackToken
                    mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
                }

                private fun queryAvailableRamBytes(): Long = runCatching {
                    val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    val info = android.app.ActivityManager.MemoryInfo()
                    am?.getMemoryInfo(info)
                    info.availMem
                }.getOrDefault(-1L)

                private fun rebuildTileUvTable() {
                    tileUvTable = if (atlasLayout.isTiled) {
                        Array(atlasLayout.batchSize) { idx ->
                            StudioTileAtlas.computeTileUvBounds(atlasLayout, idx)
                        }
                    } else {
                        arrayOf(fullTileBounds)
                    }
                }

                private fun disableAtlasLayout() {
                    if (atlasLayout.isTiled) {
                        atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                        surfaceTexture.setDefaultBufferSize(renderW, renderH)
                        loadedBatchStartFrame = Int.MIN_VALUE
                        rebuildTileUvTable()
                        currentTileBounds = fullTileBounds
                        clearPrefetch()
                    }
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    val newW = (if (outputWidth > 0) outputWidth else inputWidth).coerceIn(64, 4096)
                    val newH = (if (outputHeight > 0) outputHeight else inputHeight).coerceIn(64, 4096)
                    val dimsChanged = initialized && (newW != renderW || newH != renderH)
                    renderW = newW
                    renderH = newH
                    if (!initialized) {
                        initialized = true
                        effectiveTotalFrames = if (totalFrames > 0) {
                            totalFrames
                        } else {
                            max(1, ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt())
                        }
                        atlasLayout = StudioTileAtlas.selectAtlasLayout(
                            tileW = renderW,
                            tileH = renderH,
                            html = html,
                            totalFrames = effectiveTotalFrames,
                            staticSinglePaint = staticSinglePaint,
                            transparentBackground = transparentBackground,
                            availableRamBytes = queryAvailableRamBytes(),
                        )
                        rebuildTileUvTable()
                        if (atlasLayout.isTiled) {
                            gl.configureOesNearestFilter()
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        initOffscreenWebView(appContext, atlasLayout.atlasW, atlasLayout.atlasH)
                    } else {
                        if (dimsChanged) {
                            gl.releaseStampVerifier()
                            if (atlasLayout.isTiled) {
                                disableAtlasLayout()
                            } else {
                                atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                                rebuildTileUvTable()
                            }
                            if (useBitmapAlphaOverlay) {
                                postMainDelayed(0L) {
                                    webViewRef.get()?.let { sw -> StudioWebViewRuntime.layoutSoftwareWebView(sw, renderW, renderH) }
                                }
                            }
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                    }
                    return Size(renderW, renderH)
                }

                private fun initOffscreenWebView(ctx: Context, w: Int, h: Int) {
                    val readyLatch = CountDownLatch(1)
                    val loadError = AtomicReference<Throwable?>(null)
                    val readySignaled = AtomicBoolean(false)
                    val probePhase = AtomicBoolean(false)
                    val probePageLatch = CountDownLatch(1)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // In unified WebCodecs mode, `html` is already prepared with `<canvas data-pi-video="1">`
                    // and stripped `<audio>`; only strip `<video>` in transparent Hybrid HUD overlay mode.
                    val preparedSourceHtml = if (hasDemuxVideos) {
                        html
                    } else {
                        StudioTimelineParsingHelpers.stripManagedMediaSrcForOverlay(
                            html = html,
                            stripVideo = transparentBackground,
                            stripAudio = true,
                        )
                    }
                    val videoHubManifestJson = if (hasDemuxVideos) {
                        demuxSession!!.buildJsClipsManifestJson()
                    } else {
                        ""
                    }

                    fun signalReady() {
                        if (readySignaled.compareAndSet(false, true)) {
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        postMainDelayed(12_000L) {
                            if (!readySignaled.get() && !released.get()) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("WebView assets/fonts/buildReady timed out after 12s"),
                                )
                                signalReady()
                            }
                        }
                        targetView.evaluateJavascript(
                            "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
                        ) {
                            var tries = 0
                            fun pollOnce() {
                                if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                                    signalReady()
                                    return
                                }
                                if (tries >= 280) {
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView assets/fonts/buildReady did not settle within 12s"),
                                    )
                                    signalReady()
                                    return
                                }
                                tries++
                                targetView.evaluateJavascript(
                                    "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                                ) { res ->
                                    val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                                    when {
                                        cleaned.startsWith("ERR:") -> {
                                            loadError.compareAndSet(
                                                null,
                                                IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"),
                                            )
                                            signalReady()
                                        }
                                        cleaned == "1" -> postMainDelayed(16L) { signalReady() }
                                        else -> postMainDelayed(40L) { pollOnce() }
                                    }
                                }
                            }
                            postMainDelayed(24L) { pollOnce() }
                        }
                    }

                    fun createConfiguredWebView(hostCtx: Context, software: Boolean): WebView =
                        WebView(hostCtx).apply {
                            setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else bgColorArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.cacheMode = if (!software && atlasLayout.isTiled) {
                                WebSettings.LOAD_DEFAULT
                            } else {
                                WebSettings.LOAD_NO_CACHE
                            }
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            setLayerType(
                                if (software) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE,
                                null,
                            )
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val req = request ?: return null
                                    demuxSession?.intercept(req)?.let { return it }
                                    val reqUrl = req.url
                                    val tileBytes = preparedTileHtmlBytes
                                    if (
                                        tileBytes.isNotEmpty() &&
                                        reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                        (reqUrl.path == sessionTilePath || reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH)
                                    ) {
                                        return WebResourceResponse(
                                            "text/html",
                                            "UTF-8",
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "no-store"),
                                            java.io.ByteArrayInputStream(tileBytes),
                                        )
                                    }
                                    return WebViewLocalMediaResponder.intercept(ctx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    renderProcessDead.set(true)
                                    if (view != null && webViewRef.compareAndSet(view, null)) {
                                        runCatching { view.destroy() }
                                    }
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    probePageLatch.countDown()
                                    synchronized(frameLock) { frameLock.notifyAll() }
                                    signalReady()
                                    return true
                                }

                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    if (probePhase.get()) return
                                    val tv = view ?: return
                                    postMainDelayed(5000L) { waitAssetsReady(tv) }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (probePhase.get()) {
                                        if (view != null) {
                                            postMainDelayed(120L) { probePageLatch.countDown() }
                                            try {
                                                view.invalidate()
                                                view.postVisualStateCallback(
                                                    visualStateSeq.incrementAndGet(),
                                                    object : WebView.VisualStateCallback() {
                                                        override fun onComplete(requestId: Long) {
                                                            probePageLatch.countDown()
                                                        }
                                                    },
                                                )
                                            } catch (_: Throwable) {
                                                probePageLatch.countDown()
                                            }
                                        } else {
                                            probePageLatch.countDown()
                                        }
                                        return
                                    }
                                    val tv = view ?: run {
                                        signalReady()
                                        return
                                    }
                                    waitAssetsReady(tv)
                                }
                            }
                        }

                    val setupLatch = CountDownLatch(1)
                    val needsAlphaProbe = AtomicBoolean(false)
                    fun loadRenderedDocument(targetWv: WebView) {
                        val useScaledIframe = StudioTileAtlas.needsViewportScale(authoredWidth, authoredHeight, renderW, renderH) &&
                            !StudioTileAtlas.htmlUsesParentWindow(preparedSourceHtml)
                        val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionTilePath"
                        val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionHostPath"
                        val maxVideoCanvasDim = if (atlasLayout.isTiled) {
                            if (atlasLayout.batchSize >= 9) 1440 else 1920
                        } else {
                            (max(renderW, renderH).coerceAtLeast(1920) * 2).coerceAtMost(4096)
                        }
                        if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                            preparedTileHtmlBytes = StudioWebViewClockShim.injectDeterministicClockShim(
                                html = preparedSourceHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = if (useScaledIframe) authoredWidth else renderW,
                                renderH = if (useScaledIframe) authoredHeight else renderH,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = false,
                                atlasTileStampH = if (useScaledIframe) 0 else atlasLayout.effectiveStampH,
                                atlasManagedVideo = hasDemuxVideos,
                            ).toByteArray(Charsets.UTF_8)
                            val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                layout = atlasLayout,
                                tileUrl = tileUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBackground,
                                authoredW = if (useScaledIframe) authoredWidth else atlasLayout.tileW,
                                authoredH = if (useScaledIframe) authoredHeight else atlasLayout.tileH,
                                videoHubManifestJson = videoHubManifestJson,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                            )
                            targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                        } else if (useScaledIframe) {
                            preparedTileHtmlBytes = StudioWebViewClockShim.injectDeterministicClockShim(
                                html = preparedSourceHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = authoredWidth,
                                renderH = authoredHeight,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasDemuxVideos,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                            ).toByteArray(Charsets.UTF_8)
                            val hostHtml = StudioTileAtlas.buildScaledViewportHostHtml(
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = renderW,
                                renderH = renderH,
                                innerUrl = tileUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBackground,
                            )
                            targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                        } else {
                            preparedTileHtmlBytes = ByteArray(0)
                            val preparedHtml = StudioWebViewClockShim.injectDeterministicClockShim(
                                html = preparedSourceHtml,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = renderW,
                                renderH = renderH,
                                transparentBg = transparentBackground,
                                disableWillChange = true,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasDemuxVideos,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                            )
                            targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                        }
                    }

                    fun loadInitialDocument(targetWv: WebView) {
                        try {
                            if (transparentBackground && !useBitmapAlphaOverlay && StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha == null) {
                                needsAlphaProbe.set(true)
                                probePhase.set(true)
                                synchronized(frameLock) { frameAvailable.set(false) }
                                targetWv.loadDataWithBaseURL(
                                    baseUrl,
                                    "<!doctype html><html><head><style>html,body{margin:0;padding:0;width:100%;height:100%;background:transparent!important;}</style></head><body><div style=\"position:fixed;left:0;top:0;width:2px;height:2px;background:#0f0;\"></div></body></html>",
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else {
                                loadRenderedDocument(targetWv)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                        } finally {
                            setupLatch.countDown()
                        }
                    }

                    postMainDelayed(0L) {
                        var deferredLoad = false
                        try {
                            val preferAlphaBitmap = StudioWebViewRuntime.shouldUseSoftwareAlphaSurface(transparentBackground)
                            val dm = if (preferAlphaBitmap) null else ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            val vd = if (dm != null) {
                                StudioWebViewRuntime.createRenderVirtualDisplay(dm, "PiStudioOes_${System.nanoTime()}", w, h, surface)
                            } else {
                                null
                            }
                            val activity = PiActivityTracker.currentActivity()
                            val presContext: Context? = when {
                                vd == null -> null
                                activity != null && !activity.isFinishing && !activity.isDestroyed -> activity
                                else -> null
                            }
                            var wv: WebView
                            var usingPresentation = false
                            if (!preferAlphaBitmap && vd != null && presContext != null) {
                                virtualDisplayRef.set(vd)
                                val hwWvHolder = AtomicReference<WebView?>(null)
                                val pres = object : android.app.Presentation(
                                    presContext,
                                    vd.display,
                                    android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                                ) {
                                    override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                        super.onCreate(savedInstanceState)
                                        val contentWv = hwWvHolder.get() ?: return
                                        setContentView(contentWv, android.view.ViewGroup.LayoutParams(w, h))
                                        StudioWebViewRuntime.configurePresentationWindow(window, w, h, translucent = transparentBackground)
                                    }
                                }
                                val hwWv = createConfiguredWebView(StudioWebViewRuntime.presentationWebViewContext(pres), software = false)
                                hwWvHolder.set(hwWv)
                                presentationRef.set(pres)
                                wv = try {
                                    pres.show()
                                    usingPresentation = true
                                    hwWv
                                } catch (_: Throwable) {
                                    useBitmapAlphaOverlay = true
                                    runCatching { pres.dismiss() }
                                    presentationRef.set(null)
                                    runCatching { hwWv.destroy() }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    disableAtlasLayout()
                                    createConfiguredWebView(StudioWebViewRuntime.create160DpiContext(ctx), software = true).also { swWv ->
                                        StudioWebViewRuntime.layoutSoftwareWebView(swWv, renderW, renderH)
                                    }
                                }
                            } else {
                                vd?.release()
                                disableAtlasLayout()
                                useBitmapAlphaOverlay = true
                                wv = createConfiguredWebView(StudioWebViewRuntime.create160DpiContext(ctx), software = true).also { swWv ->
                                    StudioWebViewRuntime.layoutSoftwareWebView(swWv, renderW, renderH)
                                }
                            }
                            webViewRef.set(wv)

                            if (usingPresentation) {
                                deferredLoad = true
                                StudioWebViewRuntime.awaitPresentationLayoutThen(
                                    wv = wv,
                                    targetW = w,
                                    targetH = h,
                                    mainHandler = mainHandler,
                                    callbackToken = callbackToken,
                                    isDisposed = { released.get() },
                                ) {
                                    loadInitialDocument(wv)
                                }
                            } else {
                                loadInitialDocument(wv)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                            if (!deferredLoad) setupLatch.countDown()
                        }
                    }

                    setupLatch.await(5, TimeUnit.SECONDS)

                    if (needsAlphaProbe.get() && loadError.get() == null && !released.get()) {
                        probePageLatch.await(1000, TimeUnit.MILLISECONDS)
                        postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        val probeDeadlineMs = android.os.SystemClock.uptimeMillis() + 800L
                        var nudgedProbe = false
                        synchronized(frameLock) {
                            while (!frameAvailable.get() && !released.get() && !renderProcessDead.get()) {
                                val rem = probeDeadlineMs - android.os.SystemClock.uptimeMillis()
                                if (rem <= 0L) break
                                if (!nudgedProbe && rem <= 700L) {
                                    nudgedProbe = true
                                    postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                                }
                                frameLock.wait(minOf(rem, 50L))
                            }
                        }
                        val gotFrame = frameAvailable.getAndSet(false)
                        val supportsAlpha = if (gotFrame) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                gl.probeOesAlphaTransparent(stMatrix)
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        if (gotFrame) {
                            StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        }
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    useBitmapAlphaOverlay = true
                                    disableAtlasLayout()
                                    runCatching { presentationRef.getAndSet(null)?.dismiss() }
                                    runCatching { webViewRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(StudioWebViewRuntime.create160DpiContext(ctx), software = true).also { swWv ->
                                        StudioWebViewRuntime.layoutSoftwareWebView(swWv, renderW, renderH)
                                        webViewRef.set(swWv)
                                    }
                                } else {
                                    webViewRef.get()
                                }
                                if (targetWv != null) {
                                    loadRenderedDocument(targetWv)
                                } else {
                                    signalReady()
                                }
                            } catch (t: Throwable) {
                                loadError.set(t)
                                signalReady()
                            } finally {
                                loadActualLatch.countDown()
                            }
                        }
                        loadActualLatch.await(5, TimeUnit.SECONDS)
                    }

                    val loaded = readyLatch.await(15, TimeUnit.SECONDS)
                    if (!loaded) {
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init timed out (15s)")
                    }
                    loadError.get()?.let { err ->
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init failed: ${err.message}", err)
                    }
                    if (!atlasLayout.isTiled) {
                        waitJsFrame(timeOffsetMs)
                        lastSeekMs = timeOffsetMs
                        if (staticSinglePaint) {
                            staticPainted = true
                        }
                    }
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    synchronized(frameLock) { frameLock.notifyAll() }
                    mainHandler.removeCallbacksAndMessages(callbackToken)
                    val releaseLatch = CountDownLatch(1)
                    mainHandler.post {
                        runCatching {
                            webViewRef.get()?.evaluateJavascript(
                                "try{if(window.__piVideoHub)window.__piVideoHub.dispose();if(window.__piDisposeVideoHub)window.__piDisposeVideoHub();}catch(_){}",
                                null,
                            )
                        }
                        runCatching { presentationRef.getAndSet(null)?.dismiss() }
                        runCatching {
                            webViewRef.getAndSet(null)?.let { wv ->
                                wv.stopLoading()
                                wv.onPause()
                                wv.destroy()
                            }
                        }
                        runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                        alphaRasterizer.recycleOnMain()
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(1500, TimeUnit.MILLISECONDS)
                }

                private fun nextAtlasBatchSeq(): Int {
                    atlasBatchSeq = (atlasBatchSeq + 1) and 0xFFFFFF
                    if (atlasBatchSeq == 0) atlasBatchSeq = 1
                    return atlasBatchSeq
                }

                private fun clearPrefetch() {
                    activePrefetch = null
                }

                private fun awaitAtlasVisualStateCommit(wv: WebView, onDone: (timedOut: Boolean) -> Unit) {
                    if (released.get() || renderProcessDead.get()) {
                        onDone(false)
                        return
                    }
                    val completed = AtomicBoolean(false)
                    fun finish(timedOut: Boolean) {
                        if (completed.compareAndSet(false, true)) {
                            onDone(timedOut)
                        }
                    }
                    val timeoutMs = StudioTileAtlas.computeVisualStateTimeoutMs(batchDurationEmaMs)
                    val gentleNudgeMs = (timeoutMs / 2L).coerceIn(250L, 600L)
                    postMainDelayed(gentleNudgeMs) {
                        if (!completed.get() && !released.get() && !renderProcessDead.get()) {
                            runCatching { wv.postInvalidateOnAnimation() }
                        }
                    }
                    postMainDelayed(timeoutMs) { finish(true) }
                    try {
                        wv.postVisualStateCallback(
                            visualStateSeq.incrementAndGet(),
                            object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    finish(false)
                                }
                            },
                        )
                    } catch (_: Throwable) {
                        finish(false)
                    }
                }

                private fun kickBatchPrefetch(nextStart: Int) {
                    if (!atlasLayout.isTiled || useBitmapAlphaOverlay || staticSinglePaint) return
                    if (released.get() || renderProcessDead.get()) return
                    if (effectiveTotalFrames > 0 && nextStart >= effectiveTotalFrames) return
                    if (activePrefetch != null) return
                    val wv = webViewRef.get() ?: return
                    val seq = nextAtlasBatchSeq()
                    val job = PrefetchJob(batchStart = nextStart, seq = seq)
                    activePrefetch = job
                    val arrLit = (0 until atlasLayout.batchSize).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(nextStart + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            job.error.set(IllegalStateException("released"))
                            job.latch.countDown()
                            return@postMainDelayed
                        }
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], false, $seq):'0';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                job.error.set(IllegalStateException("released"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            if (status == 0) {
                                job.error.set(IllegalStateException("Atlas prefetch seek failed: ${cleaned.ifBlank { "0" }}"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            if (status == 3) {
                                job.unchanged.set(true)
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) job.visualStateTimedOut.set(true)
                                    job.latch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    job.error.set(IllegalStateException("released"))
                                    job.latch.countDown()
                                    return
                                }
                                if (tries >= 2000) {
                                    job.error.set(IllegalStateException("Atlas prefetch async seek timed out"))
                                    job.latch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';return window.__piBatchUnchanged?'3':'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    when (cleanedDone) {
                                        "3" -> {
                                            job.unchanged.set(true)
                                            job.latch.countDown()
                                        }
                                        "1" -> {
                                            awaitAtlasVisualStateCommit(wv) { timedOut ->
                                                if (timedOut) job.visualStateTimedOut.set(true)
                                                job.latch.countDown()
                                            }
                                        }
                                        else -> postMainDelayed(3L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                }

                private fun awaitBatchPrefetchOrFallback(batchStart: Int): Boolean {
                    val job = activePrefetch ?: return false
                    activePrefetch = null
                    if (job.batchStart != batchStart) {
                        runCatching { job.latch.await(3, TimeUnit.SECONDS) }
                        return false
                    }
                    val completed = job.latch.await(10, TimeUnit.SECONDS)
                    if (!completed || job.error.get() != null) return false
                    if (!job.unchanged.get()) {
                        if (!awaitAtlasBatchSeq(job.seq, 5000L)) return false
                        if (!job.visualStateTimedOut.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - job.startedAtMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                    return true
                }

                private fun awaitAtlasBatchSeq(expectedSeq: Int, timeoutMs: Long): Boolean {
                    val startMs = android.os.SystemClock.uptimeMillis()
                    val deadlineMs = startMs + timeoutMs
                    val (invalidateThresholdMs, forceStampThresholdMs) =
                        StudioTileAtlas.computeAtlasNudgeThresholdsMs(batchDurationEmaMs)
                    var nudgedInvalidate = false
                    var nudgedForceStamp = false
                    while (!released.get() && !renderProcessDead.get()) {
                        var toDrain = 0
                        synchronized(frameLock) {
                            if (frameAvailable.get()) {
                                frameAvailable.set(false)
                                toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                            }
                        }
                        if (toDrain > 0) {
                            var latched = false
                            for (step in 0 until toDrain) {
                                val stepOk = runCatching {
                                    surfaceTexture.updateTexImage()
                                    surfaceTexture.getTransformMatrix(stMatrix)
                                }.isSuccess
                                if (stepOk) latched = true
                            }
                            if (latched && gl.verifyAllTileStamps(atlasLayout, expectedSeq, stMatrix)) {
                                hasRenderedOverlayFrame = true
                                return true
                            }
                            if (frameAvailable.get()) continue
                        }
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        val remaining = deadlineMs - nowMs
                        if (remaining <= 0L) return false
                        val elapsed = nowMs - startMs
                        if (!nudgedInvalidate && elapsed >= invalidateThresholdMs) {
                            nudgedInvalidate = true
                            postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        } else if (!nudgedForceStamp && elapsed >= forceStampThresholdMs) {
                            nudgedForceStamp = true
                            postMainDelayed(0L) {
                                runCatching {
                                    webViewRef.get()?.let { wv ->
                                        wv.evaluateJavascript(
                                            "window.__piStudioForceStampRepaint&&window.__piStudioForceStampRepaint($expectedSeq);",
                                            null,
                                        )
                                        wv.invalidate()
                                    }
                                }
                            }
                        }
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                runCatching { frameLock.wait(minOf(remaining, 8L)) }
                            }
                        }
                    }
                    return false
                }

                private fun waitJsBatch(
                    batchStartFrame: Int,
                    batchCount: Int,
                    forceRepaint: Boolean = false,
                    verifyTimeoutMs: Long = 1500L,
                ) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during atlas batch seek")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during atlas batch seek")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val visualStateTimedOutRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val batchStartMs = android.os.SystemClock.uptimeMillis()
                    val seq = nextAtlasBatchSeq()
                    val arrLit = (0 until batchCount).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(batchStartFrame + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas batch seek"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val forceRepaintLit = if (forceRepaint || !hasRenderedOverlayFrame) "true" else "false"
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], $forceRepaintLit, $seq):'1';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            if (status == 0) {
                                frameError.compareAndSet(
                                    null,
                                    IllegalStateException("Atlas batch seek failed: ${cleaned.ifBlank { "0" }}"),
                                )
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status == 3 && hasRenderedOverlayFrame) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) visualStateTimedOutRef.set(true)
                                    jsLatch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas async seek"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (tries >= 2000) {
                                    frameError.compareAndSet(
                                        null,
                                        IllegalStateException("Atlas async seek timed out after 8s"),
                                    )
                                    jsLatch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';return window.__piBatchUnchanged?'3':'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    when {
                                        cleanedDone == "3" && hasRenderedOverlayFrame -> {
                                            unchangedRef.set(true)
                                            jsLatch.countDown()
                                        }
                                        cleanedDone == "1" || cleanedDone == "3" -> {
                                            awaitAtlasVisualStateCommit(wv) { timedOut ->
                                                if (timedOut) visualStateTimedOutRef.set(true)
                                                jsLatch.countDown()
                                            }
                                        }
                                        else -> postMainDelayed(3L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                    val jsCompleted = jsLatch.await(10_000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView atlas batch seek failed: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView atlas batch seek timed out after 10s")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after atlas batch seek")
                    }
                    if (!unchangedRef.get()) {
                        if (!awaitAtlasBatchSeq(seq, verifyTimeoutMs)) {
                            throw VideoFrameProcessingException("WebView atlas batch produced no verified frame for seq=$seq")
                        }
                        if (!visualStateTimedOutRef.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - batchStartMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                }

                private fun waitJsFrame(targetMs: Long) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMs}ms")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during frame seek at ${targetMs}ms")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    if (!useBitmapAlphaOverlay) {
                        var staleCount = 0
                        synchronized(frameLock) {
                            if (frameAvailable.getAndSet(false) || pendingFrameCount.get() > 0) {
                                staleCount = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                            }
                        }
                        repeat(staleCount) {
                            runCatching { surfaceTexture.updateTexImage() }
                        }
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val js = "window.__piStudioSeek ? window.__piStudioSeek($targetMs) : '1';"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (alphaRasterizer.hasUploadedTexture || !useBitmapAlphaOverlay)) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            val hasAsyncWork = directive.statusCode == 2
                            fun finishRenderTick(useFullBand: Boolean) {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (useBitmapAlphaOverlay) {
                                    alphaRasterizer.captureDirective(
                                        wv = wv,
                                        renderW = renderW,
                                        renderH = renderH,
                                        bandTop = directive.bandTop,
                                        bandBottom = directive.bandBottom,
                                        forceFullBand = useFullBand,
                                    )
                                    hasRenderedOverlayFrame = true
                                    jsLatch.countDown()
                                } else {
                                    val committed = AtomicBoolean(false)
                                    fun onCommitted() {
                                        if (committed.compareAndSet(false, true)) {
                                            jsLatch.countDown()
                                        }
                                    }
                                    runCatching { wv.invalidate() }
                                    postMainDelayed(150L) { onCommitted() }
                                    try {
                                        wv.postVisualStateCallback(
                                            visualStateSeq.incrementAndGet(),
                                            object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) {
                                                    onCommitted()
                                                }
                                            },
                                        )
                                    } catch (_: Throwable) {
                                        onCommitted()
                                    }
                                }
                            }
                            if (!hasAsyncWork) {
                                finishRenderTick(useFullBand = false)
                            } else {
                                var tries = 0
                                fun pollAsync() {
                                    if (released.get() || renderProcessDead.get()) {
                                        if (renderProcessDead.get()) {
                                            frameError.compareAndSet(null, IllegalStateException("WebView render process exited during async seek at ${targetMs}ms"))
                                        }
                                        jsLatch.countDown()
                                        return
                                    }
                                    if (tries >= 2000) {
                                        frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async frame seek timed out after 8s at ${targetMs}ms"),
                                        )
                                        jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    wv.evaluateJavascript("window.__piStudioSeekPending===0?'1':'0'") { doneStr ->
                                        val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                        if (cleanedDone == "1") {
                                            finishRenderTick(useFullBand = true)
                                        } else {
                                            postMainDelayed(3L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(2L) { pollAsync() }
                            }
                        }
                    }
                    val jsCompleted = jsLatch.await(10_000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView frame seek failed at ${targetMs}ms: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView frame seek timed out after 10s at ${targetMs}ms")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after frame seek at ${targetMs}ms")
                    }
                    if (useBitmapAlphaOverlay) {
                        alphaRasterizer.uploadIfDirty(gl.overlay2dTexId, renderW, renderH)
                    } else if (!unchangedRef.get()) {
                        var toDrain = 1
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                frameLock.wait(if (!hasRenderedOverlayFrame) 1500 else 200)
                            }
                            frameAvailable.set(false)
                            toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                        }
                        repeat(toDrain) {
                            runCatching { surfaceTexture.updateTexImage() }
                        }
                        runCatching { surfaceTexture.getTransformMatrix(stMatrix) }
                        hasRenderedOverlayFrame = true
                    }
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs
                    val atlasActive = atlasLayout.isTiled && !useBitmapAlphaOverlay && !staticSinglePaint
                    if (atlasActive) {
                        val frameIndex = kotlin.math.round(
                            (presentationTimeUs.toDouble() / 1_000_000.0) * safeFps.toDouble(),
                        ).toInt().coerceAtLeast(0)
                        val batchStart = (frameIndex / atlasLayout.batchSize) * atlasLayout.batchSize
                        if (batchStart != loadedBatchStartFrame) {
                            var loaded = false
                            var lastErr: Throwable? = null
                            for (attempt in atlasBatchRetryTimeouts.indices) {
                                if (released.get() || renderProcessDead.get()) break
                                try {
                                    val usedPrefetch = attempt == 0 && awaitBatchPrefetchOrFallback(batchStart)
                                    if (!usedPrefetch) {
                                        waitJsBatch(
                                            batchStartFrame = batchStart,
                                            batchCount = atlasLayout.batchSize,
                                            forceRepaint = attempt > 0,
                                            verifyTimeoutMs = atlasBatchRetryTimeouts[attempt],
                                        )
                                    }
                                    loaded = true
                                    break
                                } catch (t: Throwable) {
                                    lastErr = t
                                    clearPrefetch()
                                }
                            }
                            if (!loaded) {
                                throw VideoFrameProcessingException(
                                    "WebView atlas batch $batchStart failed after ${atlasBatchRetryTimeouts.size} attempts",
                                    lastErr ?: IllegalStateException("WebView atlas batch failed"),
                                )
                            }
                            loadedBatchStartFrame = batchStart
                            kickBatchPrefetch(batchStart + atlasLayout.batchSize)
                        }
                        val tileIdx = (frameIndex - batchStart).coerceIn(0, tileUvTable.lastIndex)
                        currentTileBounds = tileUvTable[tileIdx]
                    } else {
                        currentTileBounds = if (atlasLayout.isTiled) {
                            tileUvTable[0]
                        } else {
                            fullTileBounds
                        }
                        if (staticSinglePaint) {
                            if (!staticPainted) {
                                waitJsFrame(globalMs)
                                staticPainted = true
                            }
                        } else if (globalMs != lastSeekMs) {
                            waitJsFrame(globalMs)
                            lastSeekMs = globalMs
                        }
                    }

                    var alpha = 1f
                    if (staticSinglePaint) {
                        if (staticFadeInMs > 0L && localMs < staticFadeInMs) {
                            alpha *= (localMs.toFloat() / staticFadeInMs.toFloat()).coerceIn(0f, 1f)
                        }
                        if (staticFadeOutMs > 0L && durationMs > 0L && localMs > (durationMs - staticFadeOutMs)) {
                            alpha *= ((durationMs - localMs).toFloat() / staticFadeOutMs.toFloat()).coerceIn(0f, 1f)
                        }
                    }

                    gl.drawCompositeFrame(
                        inputTexId = inputTexId,
                        useBitmapAlphaOverlay = useBitmapAlphaOverlay,
                        stMatrix = stMatrix,
                        tileBounds = currentTileBounds,
                        alpha = alpha,
                    )

                    val progressCb = onFrameProgress
                    if (progressCb != null && localMs > lastReportedLocalMs) {
                        val nowUptime = android.os.SystemClock.uptimeMillis()
                        val nearEnd = durationMs > 0L && localMs >= (durationMs - 40L)
                        if (lastProgressCallbackUptimeMs == 0L || (nowUptime - lastProgressCallbackUptimeMs) >= 180L || nearEnd) {
                            lastProgressCallbackUptimeMs = nowUptime
                            lastReportedLocalMs = localMs
                            runCatching { progressCb(localMs) }
                        }
                    }
                }

                override fun release() {
                    super.release()
                    releaseWebViewOnMain()
                    runCatching { demuxSession?.close() }
                    runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
                    runCatching { oesCallbackThread.quitSafely() }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    gl.release()
                }
            }
        }
    }
}
