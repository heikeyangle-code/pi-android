package app.pi.bridge.studio

import android.app.Presentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.PiActivityTracker
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-HTML 1-Pass EGL Direct-to-MediaCodec encoder for Tier-2 HyperFrames compositions.
 *
 * Eliminates Media3 `Transformer` overhead for pure code-rendered HTML videos (no `videoClips`,
 * no Media3 `videoEffects`, SDR MP4):
 * - No dummy 16×16 PNG `ImageAssetLoader` decode/upload.
 * - No `DefaultVideoFrameProcessor` multi-pass FBO copies or `Presentation` scaling pass.
 * - Single-pass GLES `GL_TEXTURE_EXTERNAL_OES` draw directly into `MediaCodec.createInputSurface()`
 *   with exact deterministic PTS via `EGLExt.eglPresentationTimeANDROID`.
 * - Preserves 100% deterministic frame stepping, `WebViewCompat.addWebMessageListener`, 1-frame
 *   seek/encode overlap, `KEY_OPERATING_RATE = Short.MAX_VALUE`, ADPF `PerformanceHintManager`,
 *   and `RENDERER_PRIORITY_IMPORTANT`.
 */
@OptIn(UnstableApi::class)
internal object StudioDirectHtmlEncoder {

    internal class DirectHtmlUnavailableException(message: String, cause: Throwable? = null) :
        RuntimeException(message, cause)

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private const val DIRECT_VERT_SHADER = """
#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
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
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
varying vec2 vTexSamplingCoord;
void main() {
    vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
    vec4 ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    gl_FragColor = vec4(ov.rgb, 1.0);
}
"""

    internal fun isEligible(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        container: PiMuxerFactory.OutputContainer,
        spec: JSONObject? = null,
    ): Boolean {
        // Opt-in only: Media3 4-buffer decoupled FBO + HEVC pipeline outperforms
        // single-surface synchronous eglSwapBuffers on Snapdragon 888 (85-105fps vs ~40fps).
        if (spec?.optBoolean("enableDirectHtml", false) != true) return false
        if (spec.optBoolean("disableDirectHtml", false)) return false
        if (plan.tier != StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES) return false
        if (container != PiMuxerFactory.OutputContainer.MP4) return false
        if (!ir.hasHtmlGraphics || ir.htmlIsStaticPromotable || ir.assembledHtml.isNullOrBlank()) return false
        if (ir.videoClips.isNotEmpty()) return false
        if (ir.videoEffects.isNotEmpty()) return false
        if (ir.hdrMode == "keep") return false
        if (ir.targetSizeMb != null) return false
        if (!ir.resumeFromPath.isNullOrBlank()) return false
        if (ir.portraitEncoding) return false
        return true
    }

    /**
     * Renders `[segmentOffsetMs, segmentOffsetMs + segmentDurationMs)` of a pure-HTML composition
     * directly from WebView VirtualDisplay -> SurfaceTexture (OES) -> 1-Pass EGL -> MediaCodec -> MediaMuxer.
     */
    internal fun renderToMp4(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        outFile: File,
        job: MediaJobManager.JobHandle,
        progressMin: Int = 5,
        progressMax: Int = 95,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        omitAudio: Boolean = false,
    ) {
        val html = ir.assembledHtml ?: throw DirectHtmlUnavailableException("Missing assembledHtml")
        val width = StudioTimelineIr.alignEven(ir.width.coerceIn(64, 4096))
        val height = StudioTimelineIr.alignEven(ir.height.coerceIn(64, 4096))
        val fps = ir.fps.coerceIn(1, 120)
        val safeDurMs = segmentDurationMs.coerceAtLeast(100L)
        val totalFrames = max(1, ((safeDurMs.toDouble() * fps.toDouble()) / 1000.0).roundToInt())
        val frameDurNs = (1_000_000_000L / fps.toLong()).coerceAtLeast(1_000_000L)

        val appCtx = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val hasAudio = !omitAudio && StudioMedia3Pipeline.hasOutputAudio(ir, plan)
        val videoTargetFile = if (hasAudio) {
            File(appCtx.cacheDir, "studio_direct_${job.id}_${System.nanoTime()}.mp4").apply { parentFile?.mkdirs() }
        } else {
            outFile.apply { parentFile?.mkdirs() }
        }
        if (videoTargetFile.exists()) videoTargetFile.delete()

        val (resolvedVideoMime, _) = PiMuxerFactory.resolveEffectiveMimes(
            container = PiMuxerFactory.OutputContainer.MP4,
            requestedVideoMime = ir.videoMime,
            requestedAudioMime = ir.audioMime,
        )
        val videoMime = resolvedVideoMime ?: MediaFormat.MIMETYPE_VIDEO_HEVC
        val targetBitrate = StudioSmartPlanner.resolveTargetBitrate(
            width = width,
            height = height,
            fps = fps,
            quality = ir.quality,
            explicitBitrate = ir.bitrate,
            targetSizeMb = null,
            durationMs = ir.durationMs,
            audioBitrate = 0,
            hasAudio = false,
        )
        val iFrameSec = (ir.iFrameIntervalSec ?: 2.0f).roundToInt().coerceAtLeast(1)

        val cancelled = AtomicBoolean(job.isCancelled)
        val released = AtomicBoolean(false)
        job.addCancelHook { cancelled.set(true) }
        if (cancelled.get()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
        }

        // 1. Configure hardware MediaCodec encoder + InputSurface
        val codec = try {
            MediaCodec.createEncoderByType(videoMime)
        } catch (t: Throwable) {
            throw DirectHtmlUnavailableException("Cannot create encoder for $videoMime: ${t.message}", t)
        }

        val format = MediaFormat.createVideoFormat(videoMime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }

        val encoderSurface: Surface
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = codec.createInputSurface()
            codec.start()
        } catch (t: Throwable) {
            runCatching { codec.release() }
            throw DirectHtmlUnavailableException("Direct MediaCodec configure/start failed: ${t.message}", t)
        }

        // 2. Start asynchronous MediaMuxer drain thread
        val drainError = AtomicReference<Throwable?>(null)
        val drainDone = CountDownLatch(1)
        val drainThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            var trackIndex = -1
            val bufInfo = MediaCodec.BufferInfo()
            try {
                muxer = MediaMuxer(videoTargetFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(bufInfo, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (cancelled.get()) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufInfo.size > 0 &&
                                (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                outBuf.position(bufInfo.offset)
                                outBuf.limit(bufInfo.offset + bufInfo.size)
                                muxer.writeSampleData(trackIndex, outBuf, bufInfo)
                            }
                            val eos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            codec.releaseOutputBuffer(outIdx, false)
                            if (eos) break
                        }
                    }
                }
            } catch (t: Throwable) {
                drainError.compareAndSet(null, t)
            } finally {
                if (muxer != null) {
                    if (muxerStarted) runCatching { muxer.stop() }
                    runCatching { muxer.release() }
                }
                drainDone.countDown()
            }
        }, "PiDirectHtmlMuxer").apply {
            isDaemon = true
            start()
        }

        // 3. EGL14 context + 1-pass OES shader + WebView VirtualDisplay
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var oesTexId = 0
        var surfaceTexture: SurfaceTexture? = null
        var webViewSurface: Surface? = null
        var oesThread: HandlerThread? = null
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val webViewRef = AtomicReference<WebView?>(null)
        val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
        val presentationRef = AtomicReference<Presentation?>(null)
        val seekReplyProxy = AtomicReference<JavaScriptReplyProxy?>(null)
        val seekSeqCounter = AtomicLong(0L)
        val seekCallbacks = ConcurrentHashMap<Long, (String?) -> Unit>()
        val visualStateSeq = AtomicLong(0L)
        val renderProcessDead = AtomicBoolean(false)
        val frameLock = Object()
        val frameAvailable = AtomicBoolean(false)
        val perfHint = StudioPerfHint.startSession(appCtx, intArrayOf(Process.myTid()), targetWorkDurationNanos = 8_000_000L)

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (released.get()) return
            val msg = Message.obtain(mainHandler) { if (!released.get()) block() }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun releaseWebViewOnMain() {
            if (!released.compareAndSet(false, true)) return
            mainHandler.removeCallbacksAndMessages(callbackToken)
            seekReplyProxy.set(null)
            seekCallbacks.clear()
            val latch = CountDownLatch(1)
            mainHandler.post {
                runCatching { webViewRef.getAndSet(null)?.destroy() }
                runCatching { presentationRef.getAndSet(null)?.dismiss() }
                runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                latch.countDown()
            }
            runCatching { latch.await(1500, TimeUnit.MILLISECONDS) }
        }

        try {
            // Initialize EGL14 on current render thread
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw DirectHtmlUnavailableException("eglGetDisplay failed")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw DirectHtmlUnavailableException("eglInitialize failed")
            }
            val cfgAttribs = intArrayOf(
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
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw DirectHtmlUnavailableException("eglChooseConfig failed")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw DirectHtmlUnavailableException("eglCreateContext failed")
            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw DirectHtmlUnavailableException("eglCreateWindowSurface failed")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw DirectHtmlUnavailableException("eglMakeCurrent failed")
            }

            program = buildGlProgram(DIRECT_VERT_SHADER, DIRECT_FRAG_SHADER)
            val aPosLoc = GLES20.glGetAttribLocation(program, "aFramePosition")
            val uSamplerLoc = GLES20.glGetUniformLocation(program, "uOverlaySampler")
            val uMatrixLoc = GLES20.glGetUniformLocation(program, "uOverlayMatrix")
            val quadBuf = ByteBuffer.allocateDirect(4 * 4 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 0f, 1f, -1f, 1f, 0f, 1f, 1f, 1f, 0f, 1f))
                    position(0)
                }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTexId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            oesThread = HandlerThread("PiDirectHtmlOes", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener(
                    {
                        synchronized(frameLock) {
                            frameAvailable.set(true)
                            frameLock.notifyAll()
                        }
                    },
                    Handler(oesThread!!.looper),
                )
            }
            surfaceTexture = st
            webViewSurface = Surface(st)

            // Initialize offscreen VirtualDisplay + WebView on main thread
            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val readyLatch = CountDownLatch(1)
            val readySignaled = AtomicBoolean(false)
            val loadError = AtomicReference<Throwable?>(null)
            fun signalReady() {
                if (readySignaled.compareAndSet(false, true)) readyLatch.countDown()
            }

            val inlineBinaryAssets = HashMap<String, Pair<String, ByteArray>>()
            val strippedHtml = StudioGpuEffects.externalizeLargeInlineDataImages(
                StudioTimelineIr.stripManagedMediaSrcForOverlay(html, stripVideo = false, stripAudio = true),
                inlineBinaryAssets,
            )
            val injectedHtml = StudioGpuEffects.injectDeterministicClockShim(
                html = strippedHtml,
                authoredW = ir.authoredWidth,
                authoredH = ir.authoredHeight,
                renderW = width,
                renderH = height,
                transparentBg = false,
                reportDirtyBand = false,
            )
            val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

            postMainDelayed(0L) {
                try {
                    val activity = PiActivityTracker.currentActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
                    val canOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                        runCatching { Settings.canDrawOverlays(appCtx) }.getOrDefault(false)
                    if (activity == null && !canOverlay) {
                        throw DirectHtmlUnavailableException("No foreground Activity or overlay permission for direct Presentation")
                    }
                    val dm = appCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                    val vd = StudioGpuEffects.createRenderVirtualDisplay(
                        dm = dm,
                        name = "pi-direct-html-${System.nanoTime()}",
                        w = width,
                        h = height,
                        surface = webViewSurface,
                    ) ?: throw DirectHtmlUnavailableException("createVirtualDisplay returned null")
                    virtualDisplayRef.set(vd)

                    val presHostCtx: Context = activity ?: appCtx
                    val useOverlayType = activity == null && canOverlay
                    val contentWvHolder = AtomicReference<WebView?>(null)
                    val pres = object : Presentation(
                        presHostCtx,
                        vd.display,
                        android.R.style.Theme_NoTitleBar_Fullscreen,
                    ) {
                        override fun onCreate(savedInstanceState: android.os.Bundle?) {
                            super.onCreate(savedInstanceState)
                            if (useOverlayType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                            }
                            val contentWv = contentWvHolder.get() ?: return
                            setContentView(contentWv, android.view.ViewGroup.LayoutParams(width, height))
                            StudioGpuEffects.configurePresentationWindow(window, width, height, translucent = false)
                        }
                    }
                    presentationRef.set(pres)

                    val hostCtx = StudioGpuEffects.presentationWebViewContext(pres)
                    val wv = WebView(hostCtx).apply {
                        setBackgroundColor(Color.BLACK)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
                        }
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

                        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                            runCatching {
                                WebViewCompat.addWebMessageListener(
                                    this,
                                    "__piNativeSeek",
                                    setOf("https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}"),
                                ) { _, message, _, isMainFrame, replyProxy ->
                                    if (!isMainFrame || released.get()) return@addWebMessageListener
                                    val payload = message.data ?: return@addWebMessageListener
                                    if (payload == "READY") {
                                        seekReplyProxy.set(replyProxy)
                                        return@addWebMessageListener
                                    }
                                    val sep = payload.indexOf(':')
                                    if (sep > 0) {
                                        val seq = payload.substring(0, sep).toLongOrNull() ?: return@addWebMessageListener
                                        seekCallbacks.remove(seq)?.invoke(payload.substring(sep + 1))
                                    }
                                }
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                val req = request ?: return null
                                val reqPath = req.url?.path
                                if (reqPath != null) {
                                    val inlineAsset = inlineBinaryAssets[reqPath]
                                    if (inlineAsset != null) {
                                        return WebResourceResponse(
                                            inlineAsset.first,
                                            null,
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
                                            ByteArrayInputStream(inlineAsset.second),
                                        )
                                    }
                                }
                                return WebViewLocalMediaResponder.intercept(appCtx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                            }

                            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                renderProcessDead.set(true)
                                loadError.compareAndSet(null, IllegalStateException("WebView render process exited"))
                                signalReady()
                                return true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val target = view ?: return
                                postMainDelayed(10_000L) {
                                    if (!readySignaled.get() && !released.get()) {
                                        loadError.compareAndSet(null, IllegalStateException("WebView assets ready timed out"))
                                        signalReady()
                                    }
                                }
                                target.evaluateJavascript(
                                    "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
                                ) {
                                    var tries = 0
                                    fun pollOnce() {
                                        if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                                            signalReady()
                                            return
                                        }
                                        if (tries++ >= 240) {
                                            loadError.compareAndSet(null, IllegalStateException("WebView assets did not settle"))
                                            signalReady()
                                            return
                                        }
                                        target.evaluateJavascript(
                                            "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                                        ) { res ->
                                            val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                                            when {
                                                cleaned.startsWith("ERR:") -> {
                                                    loadError.compareAndSet(null, IllegalStateException(cleaned.removePrefix("ERR:")))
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
                        }
                    }
                    contentWvHolder.set(wv)
                    webViewRef.set(wv)
                    pres.show()
                    StudioGpuEffects.awaitPresentationLayoutThen(
                        wv = wv,
                        targetW = width,
                        targetH = height,
                        mainHandler = mainHandler,
                        callbackToken = callbackToken,
                        isDisposed = { released.get() || cancelled.get() },
                    ) {
                        StudioGpuEffects.applyDeterministicScale(wv)
                        wv.loadDataWithBaseURL(baseUrl, injectedHtml, "text/html", "UTF-8", null)
                    }
                } catch (t: Throwable) {
                    loadError.compareAndSet(null, DirectHtmlUnavailableException("Direct VirtualDisplay/WebView init failed: ${t.message}", t))
                    signalReady()
                }
            }

            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw DirectHtmlUnavailableException("Direct HTML WebView startup timed out")
            }
            loadError.get()?.let { throw it }

            class PendingSeek(val targetMs: Long) {
                val jsLatch = CountDownLatch(1)
                val unchangedRef = AtomicBoolean(false)
                val frameError = AtomicReference<Throwable?>(null)
            }

            var hasRenderedOnce = false
            val stMatrix = FloatArray(16)

            fun startSeekAsync(targetMs: Long): PendingSeek {
                val pending = PendingSeek(targetMs)
                if (released.get() || renderProcessDead.get()) {
                    pending.jsLatch.countDown()
                    return pending
                }
                val wv = webViewRef.get() ?: throw DirectHtmlUnavailableException("WebView unavailable")
                val hadStale = synchronized(frameLock) { frameAvailable.getAndSet(false) }
                if (hadStale) runCatching { st.updateTexImage() }

                postMainDelayed(0L) {
                    if (released.get() || renderProcessDead.get()) {
                        pending.jsLatch.countDown()
                        return@postMainDelayed
                    }
                    val handleRes: (String?) -> Unit = handle@{ rawRes ->
                        val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, height)
                        if (directive.statusCode == 3 && hasRenderedOnce) {
                            pending.unchangedRef.set(true)
                            pending.jsLatch.countDown()
                            return@handle
                        }
                        fun commitVisualState() {
                            if (released.get() || renderProcessDead.get()) {
                                pending.jsLatch.countDown()
                                return
                            }
                            val committed = AtomicBoolean(false)
                            fun onCommitted() {
                                if (committed.compareAndSet(false, true)) {
                                    if (!synchronized(frameLock) { frameAvailable.get() }) {
                                        runCatching { wv.invalidate() }
                                    }
                                    pending.jsLatch.countDown()
                                }
                            }
                            runCatching { wv.invalidate() }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                val reqId = visualStateSeq.incrementAndGet()
                                postMainDelayed(180L) { onCommitted() }
                                wv.postVisualStateCallback(
                                    reqId,
                                    object : WebView.VisualStateCallback() {
                                        override fun onComplete(requestId: Long) {
                                            onCommitted()
                                        }
                                    },
                                )
                            } else {
                                postMainDelayed(20L) { onCommitted() }
                            }
                        }

                        if (directive.statusCode == 2) {
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get() || tries++ >= 400) {
                                    commitVisualState()
                                    return
                                }
                                wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                                    if (doneStr?.contains("1") == true) commitVisualState()
                                    else postMainDelayed(10L) { pollAsync() }
                                }
                            }
                            postMainDelayed(8L) { pollAsync() }
                        } else {
                            commitVisualState()
                        }
                    }

                    val proxy = seekReplyProxy.get()
                    if (proxy != null) {
                        val seq = seekSeqCounter.incrementAndGet()
                        seekCallbacks[seq] = handleRes
                        try {
                            proxy.postMessage("$seq:$targetMs")
                        } catch (_: Throwable) {
                            seekCallbacks.remove(seq)
                            seekReplyProxy.compareAndSet(proxy, null)
                            wv.evaluateJavascript("window.__piStudioSeek ? window.__piStudioSeek($targetMs) : '1';", handleRes)
                        }
                    } else {
                        wv.evaluateJavascript("window.__piStudioSeek ? window.__piStudioSeek($targetMs) : '1';", handleRes)
                    }
                }
                return pending
            }

            // 4. Deterministic frame loop with 1-frame Chromium/MediaCodec overlap
            GLES20.glViewport(0, 0, width, height)
            var pendingSeek: PendingSeek? = startSeekAsync(segmentOffsetMs)
            var lastReportedPct = -1

            for (frameIdx in 0 until totalFrames) {
                if (cancelled.get()) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
                }
                drainError.get()?.let { throw it }

                val frameStartNs = System.nanoTime()
                val curGlobalMs = segmentOffsetMs + ((frameIdx.toLong() * 1000L) / fps.toLong())
                val curSeek = pendingSeek?.takeIf { it.targetMs == curGlobalMs } ?: startSeekAsync(curGlobalMs)
                pendingSeek = null

                if (!curSeek.jsLatch.await(6_000L, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("Direct HTML seek timed out at ${curGlobalMs}ms")
                }
                curSeek.frameError.get()?.let { throw it }
                if (renderProcessDead.get()) {
                    throw IllegalStateException("WebView render process exited at ${curGlobalMs}ms")
                }

                if (!curSeek.unchangedRef.get()) {
                    synchronized(frameLock) {
                        if (!frameAvailable.get()) {
                            val deadlineMs = System.currentTimeMillis() + if (hasRenderedOnce) 200L else 600L
                            while (!frameAvailable.get() && !released.get()) {
                                val rem = deadlineMs - System.currentTimeMillis()
                                if (rem <= 0L) break
                                frameLock.wait(rem)
                            }
                        }
                        if (frameAvailable.getAndSet(false)) {
                            st.updateTexImage()
                            st.getTransformMatrix(stMatrix)
                            hasRenderedOnce = true
                        }
                    }
                }

                // Single-pass GLES draw directly to MediaCodec InputSurface
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES20.glUniform1i(uSamplerLoc, 0)
                GLES20.glUniformMatrix4fv(uMatrixLoc, 1, false, stMatrix, 0)
                GLES20.glEnableVertexAttribArray(aPosLoc)
                GLES20.glVertexAttribPointer(aPosLoc, 4, GLES20.GL_FLOAT, false, 0, quadBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glFlush()

                // Prefetch frame N+1 BEFORE eglSwapBuffers so Chromium begins rendering during GPU/encoder work
                if (frameIdx + 1 < totalFrames && !cancelled.get()) {
                    val nextGlobalMs = segmentOffsetMs + (((frameIdx + 1).toLong() * 1000L) / fps.toLong())
                    pendingSeek = startSeekAsync(nextGlobalMs)
                }

                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, frameIdx.toLong() * frameDurNs)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)

                perfHint.reportWorkDurationNs(System.nanoTime() - frameStartNs)

                val pct = progressMin + ((frameIdx + 1) * (progressMax - progressMin) / totalFrames)
                if (pct != lastReportedPct && (frameIdx % 8 == 0 || frameIdx == totalFrames - 1)) {
                    lastReportedPct = pct
                    job.updateProgress(pct.coerceIn(progressMin, progressMax), "tier2_direct_egl")
                }
            }

            codec.signalEndOfInputStream()
            if (!drainDone.await(30, TimeUnit.SECONDS)) {
                throw IllegalStateException("Direct HTML MediaMuxer drain timed out")
            }
            drainError.get()?.let { throw it }

            if (hasAudio) {
                StudioParallelRenderer.muxSplicedVideoWithContinuousAudio(
                    context = appCtx,
                    splicedVideoFile = videoTargetFile,
                    ir = ir,
                    plan = plan,
                    baseDir = baseDir,
                    outFile = outFile,
                    job = job,
                )
            }
        } catch (t: Throwable) {
            runCatching { if (videoTargetFile.exists()) videoTargetFile.delete() }
            throw t
        } finally {
            perfHint.close()
            releaseWebViewOnMain()
            if (program != 0) runCatching { GLES20.glDeleteProgram(program) }
            if (oesTexId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { webViewSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { oesThread?.quitSafely() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { encoderSurface.release() }
            drainThread.interrupt()
            if (hasAudio && videoTargetFile != outFile) {
                runCatching { if (videoTargetFile.exists()) videoTargetFile.delete() }
            }
        }
    }

    private fun buildGlProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw DirectHtmlUnavailableException("GL program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw DirectHtmlUnavailableException("GL shader compile failed: $log")
        }
        return shader
    }
}
