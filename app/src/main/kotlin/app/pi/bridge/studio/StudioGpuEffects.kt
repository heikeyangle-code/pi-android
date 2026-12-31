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
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pi Media Architecture v5 — Unified Deterministic WebView + WebCodecs Compositor.
 *
 * Coordinates offscreen WebView lifecycle, VirtualDisplay/Presentation hosting, zero-polling
 * event-push `@JavascriptInterface` bridge, 2x2/3x3 Tile Atlas prefetch/seek state machine,
 * 1x1 double-buffered lookahead pipelining (for 3D/WebGL/Three.js/4K), per-session native
 * `MediaExtractor` binary demuxing for WebCodecs hardware `VideoDecoder`, and delegates
 * OpenGL OES passthrough blitting to [StudioWebViewCompositorGl].
 */
@OptIn(UnstableApi::class)
object StudioGpuEffects {

    @Keep
    private class StudioNativeBridge(
        private val onReady: (error: String?) -> Unit,
        private val onSeek: (token: Int, status: Int) -> Unit,
    ) {
        @JavascriptInterface
        fun onAssetsReady(error: String?) {
            onReady(error?.takeIf { it.isNotBlank() })
        }

        @JavascriptInterface
        fun onSeekDone(token: Int, status: Int) {
            onSeek(token, status)
        }
    }

    private class PrefetchJob(
        val batchStart: Int,
        val seq: Int,
        val startedAtMs: Long = android.os.SystemClock.uptimeMillis(),
        val latch: CountDownLatch = CountDownLatch(1),
        val error: AtomicReference<Throwable?> = AtomicReference(null),
        val unchanged: AtomicBoolean = AtomicBoolean(false),
        val visualStateTimedOut: AtomicBoolean = AtomicBoolean(false),
    )

    private class SingleFramePrefetchJob(
        val targetMs: Double,
        val token: Int,
        val stampSeq: Int = 0,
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
        private val activeRangesMs: List<LongRange> = emptyList(),
        private val motionBlur: StudioTimelineIr.MotionBlurConfig? = null,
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
                // Zero-polling JS->Kotlin event push registry (invoked directly on Chromium's JavaBridge thread).
                private val assetsReadyCallbackRef = AtomicReference<((String?) -> Unit)?>(null)
                private val pendingSeekCallbacks = ConcurrentHashMap<Int, (Int) -> Unit>()
                private val singleSeekTokenGen = AtomicInteger(0x1000000)
                private val nativeBridge = StudioNativeBridge(
                    onReady = { err ->
                        assetsReadyCallbackRef.getAndSet(null)?.invoke(err)
                    },
                    onSeek = { token, status ->
                        pendingSeekCallbacks.remove(token)?.invoke(status)
                    },
                )
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Double.NaN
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
                @Volatile
                private var activeSinglePrefetch: SingleFramePrefetchJob? = null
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
                    tileUvTable = if (atlasLayout.isTiled || atlasLayout.effectiveStampH > 0) {
                        Array(atlasLayout.batchSize) { idx ->
                            StudioTileAtlas.computeTileUvBounds(atlasLayout, idx)
                        }
                    } else {
                        arrayOf(fullTileBounds)
                    }
                }

                private fun disableAtlasLayout() {
                    if (atlasLayout.isTiled || atlasLayout.effectiveStampH > 0) {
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
                        val baseLayout = StudioTileAtlas.selectAtlasLayout(
                            tileW = renderW,
                            tileH = renderH,
                            html = html,
                            totalFrames = effectiveTotalFrames,
                            staticSinglePaint = staticSinglePaint,
                            transparentBackground = transparentBackground,
                            maxTiles = if (motionBlur?.enabled == true) 1 else 9,
                            availableRamBytes = queryAvailableRamBytes(),
                            authoredW = authoredWidth,
                            authoredH = authoredHeight,
                        )
                        // Enable 4px in-band pixel-stamp verification on 1x1 hardware renders too
                        // (WebGL, Three.js, multi-layer video+effects, 4K) so every single frame is
                        // GL-verified against black cold starts, stale buffers, and half-painted frames!
                        val canStampSingle = !baseLayout.isTiled &&
                            !staticSinglePaint &&
                            !StudioWebViewRuntime.shouldUseSoftwareAlphaSurface(transparentBackground) &&
                            (renderH + StudioTileAtlas.STAMP_HEIGHT_PX) <= StudioTileAtlas.MAX_ATLAS_DIM
                        atlasLayout = if (canStampSingle) {
                            StudioTileAtlas.AtlasLayout(
                                cols = 1,
                                rows = 1,
                                tileW = renderW,
                                tileH = renderH,
                                stampH = StudioTileAtlas.STAMP_HEIGHT_PX,
                            )
                        } else {
                            baseLayout
                        }
                        rebuildTileUvTable()
                        if (atlasLayout.isTiled || atlasLayout.effectiveStampH > 0) {
                            gl.configureOesNearestFilter()
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        initOffscreenWebView(appContext, atlasLayout.atlasW, atlasLayout.atlasH)
                    } else {
                        if (dimsChanged) {
                            gl.releaseStampVerifier()
                            gl.releaseMotionBlurFbo()
                            if (atlasLayout.isTiled) {
                                disableAtlasLayout()
                            } else {
                                atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                                rebuildTileUvTable()
                            }
                            activeSinglePrefetch = null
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
                            assetsReadyCallbackRef.set(null)
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        assetsReadyCallbackRef.set { startupErr ->
                            if (!startupErr.isNullOrBlank()) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("Composition startup error: $startupErr"),
                                )
                                signalReady()
                            } else {
                                postMainDelayed(12L) { signalReady() }
                            }
                        }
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
                            "(function(){try{if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);if(window.__piStudioAssetsReady===true)return '1';window.__piStudioWaitReady&&window.__piStudioWaitReady();if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';}catch(e){window.__hfStartupError=String(e&&e.message||e);return 'ERR:'+window.__hfStartupError;}})();",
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
                                cleaned == "1" -> postMainDelayed(12L) { signalReady() }
                                else -> {
                                    // Safety fallback slow poll (250ms) in case a page overwrites
                                    // __piStudioAssetsReady without invoking __piStudioNative.
                                    fun slowSafetyCheck() {
                                        if (readySignaled.get() || released.get() || renderProcessDead.get()) return
                                        targetView.evaluateJavascript(
                                            "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                                        ) { r2 ->
                                            val c2 = r2?.trim()?.removeSurrounding("\"").orEmpty()
                                            when {
                                                c2.startsWith("ERR:") -> {
                                                    loadError.compareAndSet(
                                                        null,
                                                        IllegalStateException("Composition startup error: ${c2.removePrefix("ERR:")}"),
                                                    )
                                                    signalReady()
                                                }
                                                c2 == "1" -> postMainDelayed(12L) { signalReady() }
                                                else -> postMainDelayed(250L) { slowSafetyCheck() }
                                            }
                                        }
                                    }
                                    postMainDelayed(250L) { slowSafetyCheck() }
                                }
                            }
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
                            addJavascriptInterface(nativeBridge, "__piStudioNative")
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
                                    // Unblock any in-flight event-push seek callback immediately
                                    val stale = ArrayList(pendingSeekCallbacks.keys)
                                    for (k in stale) {
                                        pendingSeekCallbacks.remove(k)?.invoke(-1)
                                    }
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
                        // Size the WebCodecs video canvas to match the actual rendered output tile
                        // instead of oversizing 720p previews to 1440px (saves 2x-4x GPU fill rate).
                        val tileMaxDim = max(renderW, renderH).coerceIn(360, 3840)
                        val maxVideoCanvasDim = if (atlasLayout.isTiled) {
                            tileMaxDim.coerceAtMost(1920)
                        } else {
                            tileMaxDim
                        }
                        // Keep will-change neutralized in software mode, multi-tile Atlas (prevents
                        // cc::TileManager layer-memory OOM across 4-9 iframes), and heavy DOMs; unlock
                        // GPU compositor layers on clean 1x1 hardware renders.
                        val disableWillChangeSingle = useBitmapAlphaOverlay ||
                            StudioTileAtlas.htmlIsHeavyDom(preparedSourceHtml)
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
                                fps = safeFps,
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
                                disableWillChange = disableWillChangeSingle,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasDemuxVideos,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                                fps = safeFps,
                            ).toByteArray(Charsets.UTF_8)
                            val hostHtml = StudioTileAtlas.buildScaledViewportHostHtml(
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                renderW = renderW,
                                renderH = renderH,
                                innerUrl = tileUrl,
                                bgColorArgb = bgColorArgb,
                                transparentBackground = transparentBackground,
                                stampH = if (useBitmapAlphaOverlay) 0 else atlasLayout.effectiveStampH,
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
                                disableWillChange = disableWillChangeSingle,
                                reportDirtyBand = useBitmapAlphaOverlay,
                                atlasTileStampH = if (useBitmapAlphaOverlay) 0 else atlasLayout.effectiveStampH,
                                videoHubManifestJson = videoHubManifestJson,
                                mountLocalVideoHub = hasDemuxVideos,
                                maxVideoCanvasDim = maxVideoCanvasDim,
                                fps = safeFps,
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
                        val initSeekMs = activeRangesMs.firstOrNull()?.first ?: timeOffsetMs
                        waitJsFrameWithRetry(initSeekMs.toDouble(), forceRepaintFirst = true)
                        lastSeekMs = initSeekMs.toDouble()
                        if (staticSinglePaint) {
                            staticPainted = true
                        }
                    }
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    assetsReadyCallbackRef.set(null)
                    val stale = ArrayList(pendingSeekCallbacks.keys)
                    for (k in stale) {
                        pendingSeekCallbacks.remove(k)?.invoke(-1)
                    }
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
                                wv.removeJavascriptInterface("__piStudioNative")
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

                private fun nextSingleSeekToken(): Int {
                    val v = singleSeekTokenGen.incrementAndGet()
                    return if (v == 0) singleSeekTokenGen.incrementAndGet() else v
                }

                private fun clearPrefetch() {
                    activePrefetch?.let { pendingSeekCallbacks.remove(it.seq) }
                    activePrefetch = null
                    activeSinglePrefetch?.let { pendingSeekCallbacks.remove(it.token) }
                    activeSinglePrefetch = null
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
                    if (activeRangesMs.isNotEmpty() && !StudioSpanCompiler.isBatchOverlappingRanges(
                            batchStartFrame = nextStart,
                            batchCount = atlasLayout.batchSize,
                            fps = safeFps,
                            timeOffsetMs = timeOffsetMs,
                            ranges = activeRangesMs,
                        )
                    ) {
                        return
                    }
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
                    // Register zero-polling push callback BEFORE invoking evaluateJavascript
                    pendingSeekCallbacks[seq] = { pushedStatus ->
                        postMainDelayed(0L) {
                            if (released.get() || renderProcessDead.get() || pushedStatus < 0) {
                                job.error.compareAndSet(null, IllegalStateException("released"))
                                job.latch.countDown()
                                return@postMainDelayed
                            }
                            when (pushedStatus) {
                                0 -> {
                                    job.error.compareAndSet(null, IllegalStateException("Atlas prefetch async seek failed"))
                                    job.latch.countDown()
                                }
                                3 -> {
                                    job.unchanged.set(true)
                                    job.latch.countDown()
                                }
                                else -> {
                                    awaitAtlasVisualStateCommit(wv) { timedOut ->
                                        if (timedOut) job.visualStateTimedOut.set(true)
                                        job.latch.countDown()
                                    }
                                }
                            }
                        }
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            pendingSeekCallbacks.remove(seq)
                            job.error.set(IllegalStateException("released"))
                            job.latch.countDown()
                            return@postMainDelayed
                        }
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], false, $seq):'0';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                pendingSeekCallbacks.remove(seq)
                                job.error.set(IllegalStateException("released"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            if (status == 2) {
                                // Async push will arrive via nativeBridge.onSeekDone(seq, status).
                                return@evaluateJavascript
                            }
                            pendingSeekCallbacks.remove(seq)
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
                            awaitAtlasVisualStateCommit(wv) { timedOut ->
                                if (timedOut) job.visualStateTimedOut.set(true)
                                job.latch.countDown()
                            }
                        }
                    }
                }

                private fun awaitBatchPrefetchOrFallback(batchStart: Int): Boolean {
                    val job = activePrefetch ?: return false
                    activePrefetch = null
                    if (job.batchStart != batchStart) {
                        runCatching { job.latch.await(3, TimeUnit.SECONDS) }
                        pendingSeekCallbacks.remove(job.seq)
                        return false
                    }
                    val completed = job.latch.await(10, TimeUnit.SECONDS)
                    pendingSeekCallbacks.remove(job.seq)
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
                                toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 32)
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
                    pendingSeekCallbacks[seq] = { pushedStatus ->
                        postMainDelayed(0L) {
                            if (released.get() || renderProcessDead.get() || pushedStatus < 0) {
                                if (renderProcessDead.get()) {
                                    frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas async seek"))
                                }
                                jsLatch.countDown()
                                return@postMainDelayed
                            }
                            when {
                                pushedStatus == 0 -> {
                                    frameError.compareAndSet(null, IllegalStateException("Atlas batch async seek failed"))
                                    jsLatch.countDown()
                                }
                                pushedStatus == 3 && hasRenderedOverlayFrame -> {
                                    unchangedRef.set(true)
                                    jsLatch.countDown()
                                }
                                else -> {
                                    awaitAtlasVisualStateCommit(wv) { timedOut ->
                                        if (timedOut) visualStateTimedOutRef.set(true)
                                        jsLatch.countDown()
                                    }
                                }
                            }
                        }
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            pendingSeekCallbacks.remove(seq)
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
                            if (status == 2) {
                                // Zero-polling: nativeBridge.onSeekDone(seq, status) wakes jsLatch.
                                return@evaluateJavascript
                            }
                            pendingSeekCallbacks.remove(seq)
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
                            awaitAtlasVisualStateCommit(wv) { timedOut ->
                                if (timedOut) visualStateTimedOutRef.set(true)
                                jsLatch.countDown()
                            }
                        }
                    }
                    val jsCompleted = jsLatch.await(10_000, TimeUnit.MILLISECONDS)
                    pendingSeekCallbacks.remove(seq)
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

                /**
                 * Single-tile 1x1 lookahead prefetch (3D / WebGL / Three.js / 4K HTML / 4K Unified Video):
                 * runs right after Frame N's GPU draw is flushed so Chromium renders Frame N+1 into
                 * BufferQueue slot #2 IN PARALLEL while Media3 hardware-encodes Frame N.
                 */
                private fun formatMsJs(targetMs: Double): String =
                    if (kotlin.math.abs(targetMs - kotlin.math.round(targetMs)) < 1e-4) {
                        kotlin.math.round(targetMs).toLong().toString()
                    } else {
                        String.format(java.util.Locale.US, "%.4f", targetMs).trimEnd('0').trimEnd('.')
                    }

                private fun kickSingleFramePrefetch(nextFrameIndex: Int) {
                    if (atlasLayout.isTiled || useBitmapAlphaOverlay || staticSinglePaint || transparentBackground) return
                    if (hasDemuxVideos && atlasLayout.effectiveStampH <= 0) return
                    if (released.get() || renderProcessDead.get()) return
                    if (effectiveTotalFrames > 0 && nextFrameIndex >= effectiveTotalFrames) return
                    if (activeSinglePrefetch != null) return
                    val targetMs = StudioTileAtlas.frameTimeMs(nextFrameIndex, safeFps, timeOffsetMs)
                    if (activeRangesMs.isNotEmpty() && !StudioSpanCompiler.isTimeInRanges(targetMs.roundToLong(), activeRangesMs)) {
                        return
                    }
                    val wv = webViewRef.get() ?: return
                    val token = nextSingleSeekToken()
                    val stampSeq = if (atlasLayout.effectiveStampH > 0) nextAtlasBatchSeq() else 0
                    val job = SingleFramePrefetchJob(targetMs = targetMs, token = token, stampSeq = stampSeq)
                    activeSinglePrefetch = job

                    fun commitAndRelease() {
                        awaitAtlasVisualStateCommit(wv) { timedOut ->
                            if (timedOut) job.visualStateTimedOut.set(true)
                            job.latch.countDown()
                        }
                    }

                    if (stampSeq <= 0) {
                        synchronized(frameLock) {
                            frameAvailable.set(false)
                            pendingFrameCount.set(0)
                        }
                    }
                    pendingSeekCallbacks[token] = { pushedStatus ->
                        postMainDelayed(0L) {
                            if (released.get() || renderProcessDead.get() || pushedStatus < 0) {
                                job.error.compareAndSet(null, IllegalStateException("released"))
                                job.latch.countDown()
                                return@postMainDelayed
                            }
                            if (pushedStatus == 3 && hasRenderedOverlayFrame) {
                                job.unchanged.set(true)
                                job.latch.countDown()
                            } else {
                                commitAndRelease()
                            }
                        }
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            pendingSeekCallbacks.remove(token)
                            job.error.set(IllegalStateException("released"))
                            job.latch.countDown()
                            return@postMainDelayed
                        }
                        val targetMsJs = formatMsJs(targetMs)
                        val js = "window.__piStudioSeek ? window.__piStudioSeek($targetMsJs, false, $token, $stampSeq) : '1';"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            if (directive.statusCode == 2) return@evaluateJavascript
                            pendingSeekCallbacks.remove(token)
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame) {
                                job.unchanged.set(true)
                                job.latch.countDown()
                            } else {
                                commitAndRelease()
                            }
                        }
                    }
                }

                private fun awaitSinglePrefetchOrFallback(globalMs: Double): Boolean {
                    val job = activeSinglePrefetch ?: return false
                    activeSinglePrefetch = null
                    val completed = job.latch.await(10, TimeUnit.SECONDS)
                    pendingSeekCallbacks.remove(job.token)
                    if (!completed || job.error.get() != null) return false
                    if (abs(job.targetMs - globalMs) > 1.5) return false
                    if (!job.unchanged.get()) {
                        if (job.stampSeq > 0) {
                            if (!awaitAtlasBatchSeq(job.stampSeq, 5000L)) return false
                            if (!job.visualStateTimedOut.get()) {
                                val elapsedMs = (android.os.SystemClock.uptimeMillis() - job.startedAtMs).coerceAtLeast(1L)
                                batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                            }
                        } else {
                            var toDrain = 1
                            synchronized(frameLock) {
                                if (!frameAvailable.get()) {
                                    frameLock.wait(500)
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
                    lastSeekMs = globalMs
                    return true
                }

                private fun waitJsFrameWithRetry(targetMs: Double, forceRepaintFirst: Boolean = false) {
                    if (useBitmapAlphaOverlay || atlasLayout.effectiveStampH <= 0) {
                        waitJsFrame(targetMs, forceRepaint = forceRepaintFirst)
                        return
                    }
                    var lastErr: Throwable? = null
                    for (attempt in atlasBatchRetryTimeouts.indices) {
                        if (released.get() || renderProcessDead.get()) break
                        try {
                            waitJsFrame(
                                targetMs = targetMs,
                                forceRepaint = forceRepaintFirst || attempt > 0,
                                verifyTimeoutMs = atlasBatchRetryTimeouts[attempt],
                            )
                            return
                        } catch (t: Throwable) {
                            lastErr = t
                            clearPrefetch()
                        }
                    }
                    throw VideoFrameProcessingException(
                        "WebView frame seek at ${targetMs}ms failed after ${atlasBatchRetryTimeouts.size} attempts",
                        lastErr ?: IllegalStateException("WebView frame seek failed"),
                    )
                }

                private fun waitJsFrame(targetMs: Long) {
                    waitJsFrameWithRetry(targetMs.toDouble())
                }

                private fun waitJsFrame(
                    targetMs: Double,
                    forceRepaint: Boolean = false,
                    verifyTimeoutMs: Long = 2500L,
                ) {
                    val targetMsJs = formatMsJs(targetMs)
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMs}ms")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during frame seek at ${targetMs}ms")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val visualStateTimedOutRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val frameStartMs = android.os.SystemClock.uptimeMillis()
                    val token = nextSingleSeekToken()
                    val stampSeq = if (!useBitmapAlphaOverlay && atlasLayout.effectiveStampH > 0) nextAtlasBatchSeq() else 0
                    val effectiveForceRepaint = forceRepaint || !hasRenderedOverlayFrame
                    if (!useBitmapAlphaOverlay && stampSeq <= 0) {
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

                    fun finishRenderTick(directive: SeekFrameDirective, useFullBand: Boolean) {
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
                            awaitAtlasVisualStateCommit(wv) { timedOut ->
                                if (timedOut) visualStateTimedOutRef.set(true)
                                jsLatch.countDown()
                            }
                        }
                    }

                    pendingSeekCallbacks[token] = { pushedStatus ->
                        postMainDelayed(0L) {
                            if (released.get() || renderProcessDead.get() || pushedStatus < 0) {
                                if (renderProcessDead.get()) {
                                    frameError.compareAndSet(null, IllegalStateException("WebView render process exited during async seek at ${targetMs}ms"))
                                }
                                jsLatch.countDown()
                                return@postMainDelayed
                            }
                            if (pushedStatus == 3 && hasRenderedOverlayFrame && !effectiveForceRepaint && (alphaRasterizer.hasUploadedTexture || !useBitmapAlphaOverlay)) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                            } else {
                                finishRenderTick(SeekFrameDirective(1, 0, renderH), useFullBand = true)
                            }
                        }
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            pendingSeekCallbacks.remove(token)
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val forceLit = if (effectiveForceRepaint) "true" else "false"
                        val js = "window.__piStudioSeek ? window.__piStudioSeek($targetMsJs, $forceLit, $token, $stampSeq) : '1';"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = StudioWebViewClockShim.parseSeekFrameDirective(rawRes, renderH)
                            if (directive.statusCode == 2) {
                                // Zero-polling: nativeBridge.onSeekDone(token, status) wakes jsLatch.
                                return@evaluateJavascript
                            }
                            pendingSeekCallbacks.remove(token)
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && !effectiveForceRepaint && (alphaRasterizer.hasUploadedTexture || !useBitmapAlphaOverlay)) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            finishRenderTick(directive, useFullBand = false)
                        }
                    }
                    val jsCompleted = jsLatch.await(10_000, TimeUnit.MILLISECONDS)
                    pendingSeekCallbacks.remove(token)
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
                        if (stampSeq > 0) {
                            if (!awaitAtlasBatchSeq(stampSeq, verifyTimeoutMs)) {
                                throw VideoFrameProcessingException("WebView single frame produced no verified stamp for seq=$stampSeq at ${targetMs}ms")
                            }
                            if (!visualStateTimedOutRef.get()) {
                                val elapsedMs = (android.os.SystemClock.uptimeMillis() - frameStartMs).coerceAtLeast(1L)
                                batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                            }
                        } else {
                            var toDrain = 1
                            synchronized(frameLock) {
                                if (!frameAvailable.get()) {
                                    frameLock.wait(if (!hasRenderedOverlayFrame) 1500 else 500)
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
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs

                    // Level 1 Span-Aware Smart Rendering: outside proven HTML-active ranges, bypass
                    // WebView + WebCodecs completely and stream Media3's hardware-decoded inputTexId
                    // straight to MediaCodec via a single 0.03ms GPU passthrough blit!
                    if (activeRangesMs.isNotEmpty() && !StudioSpanCompiler.isTimeInRanges(globalMs, activeRangesMs)) {
                        if (activePrefetch != null || activeSinglePrefetch != null) {
                            clearPrefetch()
                        }
                        gl.drawCompositeFrame(
                            inputTexId = inputTexId,
                            useBitmapAlphaOverlay = false,
                            stMatrix = stMatrix,
                            tileBounds = fullTileBounds,
                            alpha = 0f,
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
                        return
                    }

                    val frameIndex = kotlin.math.round(
                        (presentationTimeUs.toDouble() / 1_000_000.0) * safeFps.toDouble(),
                    ).toInt().coerceAtLeast(0)
                    val mbCfg = motionBlur
                    val useMotionBlur = mbCfg != null &&
                        mbCfg.enabled &&
                        mbCfg.samples > 1 &&
                        !staticSinglePaint &&
                        !useBitmapAlphaOverlay
                    val atlasActive = !useMotionBlur && atlasLayout.isTiled && !useBitmapAlphaOverlay && !staticSinglePaint
                    var kickSingleNext = false
                    var kickAtlasBatchStart = -1
                    var drewMotionBlur = false
                    if (useMotionBlur && mbCfg != null) {
                        currentTileBounds = if (atlasLayout.isTiled || atlasLayout.effectiveStampH > 0) {
                            tileUvTable[0]
                        } else {
                            fullTileBounds
                        }
                        val sampleTimes = StudioSubCompositionAssembler.computeMotionBlurSampleTimesMsPrecise(
                            config = mbCfg,
                            frameIndex = frameIndex,
                            fps = safeFps,
                            timeOffsetMs = timeOffsetMs,
                        )
                        val linearSpace = mbCfg.blend.equals("linear", ignoreCase = true)
                        var allAccumOk = true
                        for (k in sampleTimes.indices) {
                            val sMs = sampleTimes[k]
                            if (!hasRenderedOverlayFrame || lastSeekMs.isNaN() || kotlin.math.abs(sMs - lastSeekMs) > 1e-4) {
                                waitJsFrameWithRetry(sMs)
                                lastSeekMs = sMs
                            }
                            if (!gl.accumulateMotionBlurSample(
                                    stMatrix = stMatrix,
                                    tileBounds = currentTileBounds,
                                    sampleIndex = k,
                                    linearSpace = linearSpace,
                                    width = renderW,
                                    height = renderH,
                                )
                            ) {
                                allAccumOk = false
                                break
                            }
                        }
                        if (allAccumOk) {
                            gl.drawMotionBlurResolvedFrame(
                                inputTexId = inputTexId,
                                alpha = 1f,
                                linearSpace = linearSpace,
                            )
                            drewMotionBlur = true
                        }
                    } else if (atlasActive) {
                        val batchStart = (frameIndex / atlasLayout.batchSize) * atlasLayout.batchSize
                        val isNewBatch = batchStart != loadedBatchStartFrame
                        if (isNewBatch) {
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
                        }
                        val tileIdx = (frameIndex - batchStart).coerceIn(0, tileUvTable.lastIndex)
                        currentTileBounds = tileUvTable[tileIdx]
                        // For pure HTML, kick next batch right after slot 0's GL draw is flushed.
                        // For video-backed Atlas (WebCodecs), wait until the LAST tile of the current
                        // batch is drawn & flushed so Chromium never floods VirtualDisplay/SurfaceTexture
                        // with intermediate half-updated tiles while slots 0..N-1 are still encoding!
                        val shouldKickAtlas = if (hasDemuxVideos) {
                            tileIdx == atlasLayout.batchSize - 1
                        } else {
                            isNewBatch
                        }
                        if (shouldKickAtlas) {
                            kickAtlasBatchStart = batchStart + atlasLayout.batchSize
                        }
                    } else {
                        currentTileBounds = if (atlasLayout.isTiled || atlasLayout.effectiveStampH > 0) {
                            tileUvTable[0]
                        } else {
                            fullTileBounds
                        }
                        val exactGlobalMs = (presentationTimeUs.toDouble() / 1000.0) + timeOffsetMs.toDouble()
                        if (staticSinglePaint) {
                            if (!staticPainted) {
                                waitJsFrame(globalMs)
                                staticPainted = true
                            }
                        } else if (lastSeekMs.isNaN() || kotlin.math.abs(exactGlobalMs - lastSeekMs) > 1e-3) {
                            val usedSinglePrefetch = !useBitmapAlphaOverlay && !transparentBackground &&
                                awaitSinglePrefetchOrFallback(exactGlobalMs)
                            if (!usedSinglePrefetch) {
                                waitJsFrameWithRetry(exactGlobalMs)
                                lastSeekMs = exactGlobalMs
                            }
                        }
                        if (!useBitmapAlphaOverlay && !staticSinglePaint && !transparentBackground && (!hasDemuxVideos || atlasLayout.effectiveStampH > 0)) {
                            kickSingleNext = true
                        }
                    }

                    if (!drewMotionBlur) {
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
                    }

                    if (kickAtlasBatchStart >= 0) {
                        android.opengl.GLES20.glFlush()
                        kickBatchPrefetch(kickAtlasBatchStart)
                    } else if (kickSingleNext) {
                        // 1x1 double-buffered pipelining: flush Frame N's GL draw command and immediately
                        // kick Frame N+1 on Chromium into BufferQueue slot #2 while Media3 encodes Frame N!
                        android.opengl.GLES20.glFlush()
                        kickSingleFramePrefetch(frameIndex + 1)
                    }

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
                    activeSinglePrefetch = null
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
