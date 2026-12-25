package app.pi.bridge.studio

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.view.Surface
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 1-Pass Direct Hardware HTML Video Encoder (`WebView -> VirtualDisplay -> OES -> EGL14 -> MediaCodec -> MediaMuxer`).
 *
 * Eliminates the entire Media3 dummy 16x16 PNG + `DefaultVideoFrameProcessor` + FBO overhead for
 * pure code/HTML compositions, and supports rendering either a full video `[0, totalFrames)` or
 * an arbitrary sub-chunk `[startFrame, endFrame)` for multi-process parallel encoding.
 */
internal object StudioDirectHtmlEncoder {

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private const val DIRECT_VERT_SHADER = """
#version 100
attribute vec2 aPos;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aPos * 0.5 + 0.5;
}
"""

    private const val DIRECT_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
varying vec2 vUv;
void main() {
    vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
    vec4 c = texture2D(uTex, clamp(uv, 0.0, 1.0));
    gl_FragColor = vec4(c.rgb, 1.0);
}
"""

    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    internal class DirectEncodeUnsupportedException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    internal data class EncodeParams(
        val html: String,
        val baseDir: File?,
        val authoredWidth: Int,
        val authoredHeight: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val durationMs: Long,
        val startFrame: Int,
        val endFrame: Int,
        val videoMime: String,
        val bitrateBps: Int,
        val iFrameIntervalSec: Float = 2.0f,
        val maxBFrames: Int? = null,
        val bgColorArgb: Int = Color.BLACK,
        val outputFile: File,
        val usePrivatePresentationType: Boolean = false,
        val requestCwd: String? = null,
        val isCancelled: () -> Boolean = { false },
        val onProgress: ((renderedFrames: Int, totalChunkFrames: Int) -> Unit)? = null,
    )

    internal data class EncodeResult(
        val outputFile: File,
        val renderedFrames: Int,
        val skippedRepaintFrames: Int,
        val elapsedMs: Long,
    )

    /**
     * Pure-JVM eligibility gate for the 1-pass direct HTML hardware encoder.
     */
    internal fun isEligibleForDirectEncode(
        ir: StudioTimelineIr.TimelineIr,
        container: PiMuxerFactory.OutputContainer,
    ): Boolean {
        if (!ir.hasHtmlGraphics || ir.assembledHtml.isNullOrBlank()) return false
        if (ir.htmlIsStaticPromotable) return false
        if (ir.videoClips.isNotEmpty()) return false
        if (ir.videoEffects.isNotEmpty()) return false
        if (container.isAudioOnly) return false
        if (container != PiMuxerFactory.OutputContainer.MP4 && container != PiMuxerFactory.OutputContainer.FMP4) return false
        if (!ir.resumeFromPath.isNullOrBlank()) return false
        if (ir.targetSizeMb != null) return false
        if (ir.durationMs <= 0L || ir.fps !in 1..240) return false
        if (ir.width !in 64..4096 || ir.height !in 64..4096) return false
        return true
    }

    internal fun computeTotalFrames(durationMs: Long, fps: Int): Int {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return ((durationMs.coerceAtLeast(1L) * safeFps + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    internal fun frameTimestampUs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong().coerceAtLeast(0L) * 1_000_000L) / safeFps
    }

    internal fun frameTimestampMs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong().coerceAtLeast(0L) * 1000L + safeFps / 2L) / safeFps
    }

    fun encodeChunk(context: Context, params: EncodeParams): EncodeResult {
        val appContext = context.applicationContext
        val startWallMs = System.currentTimeMillis()
        val totalChunkFrames = (params.endFrame - params.startFrame).coerceAtLeast(0)
        if (totalChunkFrames <= 0) {
            throw IllegalArgumentException("Empty chunk frame range [${params.startFrame}, ${params.endFrame})")
        }
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val adpf = StudioHardwareOptimizer.beginBoost(appContext, params.fps)

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var muxer: MediaMuxer? = null
        var drainThread: Thread? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var glProgram = 0
        var oesTexId = 0
        var surfaceTexture: SurfaceTexture? = null
        var vdSurface: Surface? = null
        var oesCallbackThread: HandlerThread? = null

        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val released = AtomicBoolean(false)
        val renderProcessDead = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>(null)
        val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
        val presentationRef = AtomicReference<android.app.Presentation?>(null)
        val oesSync = StudioGpuEffects.OesFrameSync()
        val seekBridge = StudioGpuEffects.WebMessageSeekBridge()
        val drainError = AtomicReference<Throwable?>(null)
        val muxerStarted = AtomicBoolean(false)

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (released.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!released.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun releaseWebViewSync() {
            released.set(true)
            oesSync.wakeAll()
            seekBridge.close()
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val latch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presentationRef.getAndSet(null)?.dismiss() }
                runCatching {
                    webViewRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                latch.countDown()
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
        }

        try {
            // 1. Configure hardware MediaCodec encoder + InputSurface
            codec = createAndConfigureEncoder(params)
            inputSurface = codec.createInputSurface()
            codec.start()

            // 2. Start async MediaMuxer drain thread so VPU output never stalls GL/WebView
            params.outputFile.parentFile?.mkdirs()
            if (params.outputFile.exists()) params.outputFile.delete()
            muxer = MediaMuxer(params.outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val activeCodec = codec
            val activeMuxer = muxer
            drainThread = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val bufInfo = MediaCodec.BufferInfo()
                    var videoTrackIdx = -1
                    var lastPtsUs = -1L
                    try {
                        while (true) {
                            val outIdx = activeCodec.dequeueOutputBuffer(bufInfo, 10_000L)
                            when {
                                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                    if (params.isCancelled() || released.get()) {
                                        // Wait briefly for EOS unless already cancelled hard
                                        if (params.isCancelled()) break
                                    }
                                }
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    if (muxerStarted.get()) {
                                        throw IllegalStateException("MediaCodec output format changed twice")
                                    }
                                    videoTrackIdx = activeMuxer.addTrack(activeCodec.outputFormat)
                                    activeMuxer.start()
                                    muxerStarted.set(true)
                                }
                                outIdx >= 0 -> {
                                    val encodedBuf = activeCodec.getOutputBuffer(outIdx)
                                    val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    val isEos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                    if (!isConfig && bufInfo.size > 0 && encodedBuf != null && muxerStarted.get() && videoTrackIdx >= 0) {
                                        encodedBuf.position(bufInfo.offset)
                                        encodedBuf.limit(bufInfo.offset + bufInfo.size)
                                        if (bufInfo.presentationTimeUs <= lastPtsUs) {
                                            bufInfo.presentationTimeUs = lastPtsUs + 1L
                                        }
                                        lastPtsUs = bufInfo.presentationTimeUs
                                        activeMuxer.writeSampleData(videoTrackIdx, encodedBuf, bufInfo)
                                    }
                                    activeCodec.releaseOutputBuffer(outIdx, false)
                                    if (isEos) break
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        drainError.compareAndSet(null, t)
                    }
                },
                "PiStudioDirectDrain",
            ).apply {
                isDaemon = true
                start()
            }

            // 3. Create EGL14 context directly targeting the MediaCodec input Surface
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw DirectEncodeUnsupportedException("eglGetDisplay failed")
            }
            val eglVer = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, eglVer, 0, eglVer, 1)) {
                throw DirectEncodeUnsupportedException("eglInitialize failed")
            }
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw DirectEncodeUnsupportedException("eglChooseConfig failed")
            }
            val eglConfig = configs[0] ?: throw DirectEncodeUnsupportedException("EGLConfig is null")
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw DirectEncodeUnsupportedException("eglCreateContext failed")
            }
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw DirectEncodeUnsupportedException("eglCreateWindowSurface failed")
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw DirectEncodeUnsupportedException("eglMakeCurrent failed")
            }

            // 4. Compile tiny 1-pass OES quad program + SurfaceTexture
            glProgram = compileProgram(DIRECT_VERT_SHADER, DIRECT_FRAG_SHADER)
            val aPosLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
            val uTexLoc = GLES20.glGetUniformLocation(glProgram, "uTex")
            val uTexMatLoc = GLES20.glGetUniformLocation(glProgram, "uTexMatrix")
            val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(QUAD_COORDS)
                    position(0)
                }

            val exact1to1 = params.authoredWidth == params.width && params.authoredHeight == params.height
            oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = exact1to1)
            oesCallbackThread = HandlerThread("PiStudioDirectOesCb").apply { start() }
            val oesCallbackHandler = Handler(oesCallbackThread.looper)
            surfaceTexture = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(params.width, params.height)
                setOnFrameAvailableListener({ oesSync.onFrameAvailable() }, oesCallbackHandler)
            }
            vdSurface = Surface(surfaceTexture)
            val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

            // 5. Initialize VirtualDisplay + Presentation + WebView on Main Looper
            val readyLatch = CountDownLatch(1)
            val readySignaled = AtomicBoolean(false)
            val initError = AtomicReference<Throwable?>(null)
            val visualStateSeq = AtomicLong(0L)
            val capturedCwd = params.requestCwd ?: MediaPathResolver.currentRequestCwd()
            val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                html = params.html,
                stripVideo = false,
                stripAudio = true,
            )
            val externalized = StudioGpuEffects.externalizeInlineBase64Images(strippedHtml)
            val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
            val targetRefreshHz = StudioHardwareOptimizer.queryMaxDisplayRefreshRate(appContext)

            fun signalReady() {
                if (readySignaled.compareAndSet(false, true)) {
                    readyLatch.countDown()
                }
            }

            fun waitAssetsReady(targetView: WebView) {
                if (readySignaled.get() || released.get()) return
                seekBridge.attach(targetView, mainHandler)
                postMainDelayed(10_000L) {
                    if (!readySignaled.get() && !released.get()) {
                        initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets timed out after 10s"))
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
                        if (tries >= 240) {
                            initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets did not settle within 10s"))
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
                                    initError.compareAndSet(null, IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"))
                                    signalReady()
                                }
                                cleaned == "1" -> postMainDelayed(16L) { signalReady() }
                                else -> postMainDelayed(32L) { pollOnce() }
                            }
                        }
                    }
                    postMainDelayed(20L) { pollOnce() }
                }
            }

            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val setupLatch = CountDownLatch(1)
            postMainDelayed(0L) {
                var deferredLoad = false
                try {
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                        ?: throw DirectEncodeUnsupportedException("DisplayManager unavailable")
                    val vd = StudioGpuEffects.createRenderVirtualDisplay(
                        dm = dm,
                        name = "PiStudioDirect_${System.nanoTime()}",
                        w = params.width,
                        h = params.height,
                        surface = vdSurface,
                        requestedRefreshRateHz = targetRefreshHz,
                    ) ?: throw DirectEncodeUnsupportedException("createVirtualDisplay returned null")
                    virtualDisplayRef.set(vd)

                    val activity = if (params.usePrivatePresentationType) null else PiActivityTracker.currentActivity()
                    val hasLiveActivity = activity != null && !activity.isFinishing && !activity.isDestroyed
                    val presContext: Context = if (hasLiveActivity) {
                        activity!!
                    } else {
                        appContext.createDisplayContext(vd.display)
                    }
                    val usePrivateType = params.usePrivatePresentationType || !hasLiveActivity
                    val hwWvHolder = AtomicReference<WebView?>(null)
                    val pres = object : android.app.Presentation(
                        presContext,
                        vd.display,
                        android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                    ) {
                        override fun onCreate(savedInstanceState: android.os.Bundle?) {
                            super.onCreate(savedInstanceState)
                            val contentWv = hwWvHolder.get() ?: return
                            setContentView(contentWv, android.view.ViewGroup.LayoutParams(params.width, params.height))
                            StudioGpuEffects.configurePresentationWindow(
                                window = window,
                                w = params.width,
                                h = params.height,
                                translucent = false,
                                usePrivatePresentationType = usePrivateType,
                            )
                        }
                    }
                    val wv = WebView(StudioGpuEffects.presentationWebViewContext(pres)).apply {
                        setBackgroundColor(params.bgColorArgb)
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
                                StudioGpuEffects.interceptExternalizedAsset(req.url?.toString(), externalized.assets)?.let { return it }
                                return WebViewLocalMediaResponder.intercept(
                                    appContext,
                                    req,
                                    params.baseDir,
                                    allowLocalMedia = true,
                                    requestCwd = capturedCwd,
                                )
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                renderProcessDead.set(true)
                                oesSync.wakeAll()
                                if (view != null && webViewRef.compareAndSet(view, null)) {
                                    runCatching { view.destroy() }
                                }
                                initError.compareAndSet(
                                    null,
                                    IllegalStateException("Direct HTML WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                )
                                signalReady()
                                return true
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                val tv = view ?: return
                                postMainDelayed(5000L) { waitAssetsReady(tv) }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val tv = view ?: run {
                                    signalReady()
                                    return
                                }
                                waitAssetsReady(tv)
                            }
                        }
                    }
                    hwWvHolder.set(wv)
                    presentationRef.set(pres)
                    webViewRef.set(wv)
                    try {
                        pres.show()
                    } catch (t: Throwable) {
                        throw DirectEncodeUnsupportedException("Presentation.show failed: ${t.message}", t)
                    }
                    deferredLoad = true
                    StudioGpuEffects.awaitPresentationLayoutThen(
                        wv = wv,
                        targetW = params.width,
                        targetH = params.height,
                        mainHandler = mainHandler,
                        callbackToken = callbackToken,
                        isDisposed = { released.get() },
                    ) {
                        try {
                            val preparedHtml = StudioGpuEffects.injectDeterministicClockShim(
                                html = externalized.html,
                                authoredW = params.authoredWidth,
                                authoredH = params.authoredHeight,
                                renderW = params.width,
                                renderH = params.height,
                                transparentBg = false,
                                disableWillChange = false,
                                reportDirtyBand = false,
                            )
                            wv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                        } catch (t: Throwable) {
                            initError.set(t)
                            signalReady()
                        } finally {
                            setupLatch.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    initError.set(t)
                    signalReady()
                    if (!deferredLoad) setupLatch.countDown()
                }
            }
            setupLatch.await(5, TimeUnit.SECONDS)
            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw IllegalStateException("Direct HTML WebView init timed out (15s)")
            }
            initError.get()?.let { throw it }

            // 6. Frame-by-frame deterministic hardware render loop!
            GLES20.glViewport(0, 0, params.width, params.height)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            var hasRenderedFirstFrame = false
            var skippedRepaints = 0
            var renderedCount = 0
            var lastProgressReportMs = System.currentTimeMillis()

            for (frameIdx in params.startFrame until params.endFrame) {
                if (params.isCancelled()) {
                    throw InterruptedException("Direct HTML render cancelled")
                }
                drainError.get()?.let { throw it }
                if (renderProcessDead.get()) {
                    throw IllegalStateException("WebView render process exited at frame $frameIdx")
                }

                val frameStartNs = System.nanoTime()
                val targetMs = frameTimestampMs(frameIdx, params.fps)
                val localPtsUs = frameTimestampUs(frameIdx - params.startFrame, params.fps)

                val jsLatch = CountDownLatch(1)
                val unchanged = AtomicBoolean(false)
                val frameErr = AtomicReference<Throwable?>(null)
                val anchorSeq = AtomicLong(oesSync.currentSeq())
                val forceFirst = !hasRenderedFirstFrame

                postMainDelayed(0L) {
                    val wv = webViewRef.get()
                    if (wv == null || released.get() || renderProcessDead.get()) {
                        frameErr.compareAndSet(null, IllegalStateException("WebView unavailable at ${targetMs}ms"))
                        jsLatch.countDown()
                        return@postMainDelayed
                    }
                    anchorSeq.set(oesSync.currentSeq())
                    seekBridge.seek(wv, targetMs, forceRepaint = forceFirst) { rawRes ->
                        if (rawRes != null && rawRes.startsWith("ERR:")) {
                            frameErr.compareAndSet(null, IllegalStateException(rawRes.removePrefix("ERR:")))
                            jsLatch.countDown()
                            return@seek
                        }
                        val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, params.height)
                        if (directive.statusCode == 3 && hasRenderedFirstFrame) {
                            unchanged.set(true)
                            jsLatch.countDown()
                            return@seek
                        }
                        fun commitFrame() {
                            if (released.get() || renderProcessDead.get()) {
                                frameErr.compareAndSet(null, IllegalStateException("WebView exited at ${targetMs}ms"))
                                jsLatch.countDown()
                                return
                            }
                            val committed = AtomicBoolean(false)
                            fun onCommitted() {
                                if (committed.compareAndSet(false, true)) {
                                    if (oesSync.currentSeq() <= anchorSeq.get()) {
                                        runCatching { wv.invalidate() }
                                    }
                                    jsLatch.countDown()
                                }
                            }
                            postMainDelayed(180L) { onCommitted() }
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
                        if (directive.statusCode != 2) {
                            commitFrame()
                        } else {
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    frameErr.compareAndSet(null, IllegalStateException("WebView exited during async seek at ${targetMs}ms"))
                                    jsLatch.countDown()
                                    return
                                }
                                if (tries >= 500) {
                                    frameErr.compareAndSet(null, IllegalStateException("Async seek timed out at ${targetMs}ms"))
                                    jsLatch.countDown()
                                    return
                                }
                                tries++
                                seekBridge.pollPending(wv) { doneStr ->
                                    if (doneStr?.contains("1") == true) {
                                        commitFrame()
                                    } else {
                                        postMainDelayed(8L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(6L) { pollAsync() }
                        }
                    }
                }

                if (!jsLatch.await(6000, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("Direct HTML seek timed out at ${targetMs}ms")
                }
                frameErr.get()?.let { throw it }

                if (unchanged.get() && hasRenderedFirstFrame) {
                    skippedRepaints++
                } else {
                    val timeoutMs = if (!hasRenderedFirstFrame) 1500L else 350L
                    oesSync.awaitFrameAfter(anchorSeq.get(), timeoutMs) {
                        released.get() || renderProcessDead.get() || params.isCancelled()
                    }
                    surfaceTexture.updateTexImage()
                    surfaceTexture.getTransformMatrix(stMatrix)
                    hasRenderedFirstFrame = true
                }

                // Draw OES quad directly into MediaCodec's InputSurface (0 extra FBOs!)
                GLES20.glUseProgram(glProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES20.glUniform1i(uTexLoc, 0)
                GLES20.glUniformMatrix4fv(uTexMatLoc, 1, false, stMatrix, 0)
                GLES20.glEnableVertexAttribArray(aPosLoc)
                GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(aPosLoc)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, localPtsUs * 1000L)
                if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                    throw IllegalStateException("eglSwapBuffers failed at frame $frameIdx (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                }

                renderedCount++
                adpf.reportWorkDurationNs(System.nanoTime() - frameStartNs)

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastProgressReportMs >= 200L || renderedCount == totalChunkFrames) {
                    lastProgressReportMs = nowMs
                    params.onProgress?.invoke(renderedCount, totalChunkFrames)
                }
            }

            // 7. Signal EOS and wait cleanly for the async drain thread to finalize the MP4
            codec.signalEndOfInputStream()
            drainThread.join(30_000L)
            if (drainThread.isAlive) {
                throw IllegalStateException("Direct HTML encoder drain thread timed out")
            }
            drainError.get()?.let { throw it }
            if (!muxerStarted.get()) {
                throw IllegalStateException("MediaCodec produced no encoded output frames")
            }
            muxer.stop()
            muxer.release()
            muxer = null

            return EncodeResult(
                outputFile = params.outputFile,
                renderedFrames = renderedCount,
                skippedRepaintFrames = skippedRepaints,
                elapsedMs = System.currentTimeMillis() - startWallMs,
            )
        } catch (t: Throwable) {
            runCatching { if (params.outputFile.exists()) params.outputFile.delete() }
            throw t
        } finally {
            releaseWebViewSync()
            runCatching { adpf.close() }
            runCatching { Process.setThreadPriority(prevPriority) }
            runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { oesCallbackThread?.quitSafely() }
            runCatching { vdSurface?.release() }
            runCatching { surfaceTexture?.release() }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    }
                    if (oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    if (glProgram != 0) GLES20.glDeleteProgram(glProgram)
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            runCatching { inputSurface?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching {
                if (muxer != null) {
                    if (muxerStarted.get()) runCatching { muxer.stop() }
                    muxer.release()
                }
            }
            runCatching {
                if (drainThread != null && drainThread.isAlive) {
                    drainThread.interrupt()
                    drainThread.join(1500L)
                }
            }
        }
    }

    private fun createAndConfigureEncoder(params: EncodeParams): MediaCodec {
        val fullFormat = MediaFormat.createVideoFormat(params.videoMime, params.width, params.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, params.bitrateBps.coerceAtLeast(250_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, params.fps.coerceAtLeast(1))
            val roundedI = params.iFrameIntervalSec.roundToInt().coerceAtLeast(1)
            if (abs(params.iFrameIntervalSec - roundedI.toFloat()) < 0.01f) {
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, roundedI)
            } else {
                setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, params.iFrameIntervalSec.coerceAtLeast(0.5f))
            }
            setInteger(MediaFormat.KEY_OPERATING_RATE, StudioHardwareOptimizer.selectOptimalOperatingRate())
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && params.maxBFrames != null) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, params.maxBFrames.coerceAtLeast(0))
            }
        }
        var primaryCodec: MediaCodec? = null
        val primary = try {
            primaryCodec = MediaCodec.createEncoderByType(params.videoMime)
            primaryCodec.configure(fullFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            primaryCodec
        } catch (_: Throwable) {
            runCatching { primaryCodec?.release() }
            null
        }
        if (primary != null) return primary

        // Retry once with minimal baseline format in case an OEM HAL rejects operating rate / color keys
        val bareFormat = MediaFormat.createVideoFormat(params.videoMime, params.width, params.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, params.bitrateBps.coerceAtLeast(250_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, params.fps.coerceAtLeast(1))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, params.iFrameIntervalSec.roundToInt().coerceAtLeast(1))
        }
        var bareCodec: MediaCodec? = null
        return try {
            bareCodec = MediaCodec.createEncoderByType(params.videoMime)
            bareCodec.configure(bareFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            bareCodec
        } catch (t: Throwable) {
            runCatching { bareCodec?.release() }
            throw DirectEncodeUnsupportedException("Hardware MediaCodec configure failed for ${params.videoMime}: ${t.message}", t)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw DirectEncodeUnsupportedException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw DirectEncodeUnsupportedException("GLSL compile error: $log")
        }
        return shader
    }

    private fun compileProgram(vertSrc: String, fragSrc: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val f = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(v)
            throw t
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw DirectEncodeUnsupportedException("GLSL link error: $log")
        }
        return prog
    }
}
