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
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import java.io.ByteArrayInputStream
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
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Single-Encoder 1-Pass Direct Hardware HTML Video Encoder:
 * `WebView (2x2 Tile Atlas + Cross-Process Zero-Copy Surface Pool) -> OES -> EGL14 -> MediaCodec -> MediaMuxer`.
 *
 * Key architectural advantages over both Media3 dummy-PNG compositing and MP4-chunk splicing:
 * 1. **Zero Media3 Overhead**: Draws OES textures straight into the hardware `MediaCodec` input
 *    `Surface` via EGL14 — no 16x16 PNG decode, no `DefaultVideoFrameProcessor` FBO pass, no
 *    MainLooper contention.
 * 2. **Static 1000fps Fast Path**: For static pure-HTML compositions (`staticSingleFrame = true`),
 *    renders frame 0 once and blasts `glDrawArrays + eglSwapBuffers` directly into `MediaCodec`
 *    (with optional hardware `uAlpha` fade-in/out).
 * 3. **2x2 Tile Atlas (Up to 4 Frames / VSync)**: Breaks the Android `VirtualDisplay` VSync
 *    ceiling inside every process via same-origin `<iframe>` grids driven over `WebMessagePort`.
 * 4. **Cross-Process Zero-Copy `Surface` Pool**: Spins up 1–2 background render-only WebView
 *    processes (`:studio_worker_1`, `:studio_worker_2`) feeding GPU `SurfaceTexture` BufferQueues
 *    into the SINGLE hardware encoder — zero MP4 splicing, zero seam black frames, zero VPU
 *    multi-instance limits, with depth-1 async prefetch on the local renderer.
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
uniform vec4 uTileBounds;
uniform float uAlpha;
uniform vec3 uBgColor;
varying vec2 vUv;
void main() {
    vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vUv);
    vec2 uv = (uTexMatrix * vec4(tileUv, 0.0, 1.0)).xy;
    vec4 c = texture2D(uTex, clamp(uv, 0.0, 1.0));
    vec3 rgb = mix(uBgColor, c.rgb, uAlpha);
    gl_FragColor = vec4(rgb, 1.0);
}
"""

    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    private val FULL_UV_BOUNDS = floatArrayOf(0f, 0f, 1f, 1f)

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
        val videoMime: String,
        val bitrateBps: Int,
        val iFrameIntervalSec: Float = 2.0f,
        val maxBFrames: Int? = null,
        val bgColorArgb: Int = Color.BLACK,
        val staticSingleFrame: Boolean = false,
        val staticFadeInMs: Long = 0L,
        val staticFadeOutMs: Long = 0L,
        val maxRemoteWorkers: Int = 0,
        val outputFile: File,
        val requestCwd: String? = null,
        val isCancelled: () -> Boolean = { false },
        val onProgress: ((renderedFrames: Int, totalFrames: Int) -> Unit)? = null,
    )

    internal data class EncodeResult(
        val outputFile: File,
        val renderedFrames: Int,
        val skippedRepaintFrames: Int,
        val workersUsed: Int,
        val atlasBatchSize: Int,
        val elapsedMs: Long,
    )

    private class LocalInFlightBatch(
        val startFrame: Int,
        val frameCount: Int,
        val baselineSeq: Long,
        val forceRepaint: Boolean,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var unchanged: Boolean = false,
        @Volatile var errorMessage: String? = null,
    )

    /**
     * Pure-JVM eligibility gate for the 1-pass direct HTML hardware encoder.
     * Covers BOTH dynamic Tier 2 AND static Tier 1 pure opaque HTML compositions.
     */
    internal fun isEligibleForDirectEncode(
        ir: StudioTimelineIr.TimelineIr,
        container: PiMuxerFactory.OutputContainer,
    ): Boolean {
        if (!ir.hasHtmlGraphics || ir.assembledHtml.isNullOrBlank()) return false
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

    fun encodeDirect(context: Context, params: EncodeParams): EncodeResult {
        val appContext = context.applicationContext
        val startWallMs = System.currentTimeMillis()
        val totalFrames = computeTotalFrames(params.durationMs, params.fps)
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }
            .getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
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
        var surfacePool: StudioHtmlSurfacePool? = null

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
            if (!released.compareAndSet(false, true)) return
            mainHandler.removeCallbacksAndMessages(callbackToken)
            oesSync.wakeAll()
            seekBridge.close()
            val latch = CountDownLatch(1)
            val cleanup = Runnable {
                try {
                    presentationRef.getAndSet(null)?.let { runCatching { it.dismiss() } }
                    webViewRef.getAndSet(null)?.let { wv ->
                        runCatching {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.destroy()
                        }
                    }
                    virtualDisplayRef.getAndSet(null)?.let { runCatching { it.release() } }
                } finally {
                    latch.countDown()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanup.run()
            } else {
                mainHandler.post(cleanup)
                latch.await(2500L, TimeUnit.MILLISECONDS)
            }
        }

        try {
            params.outputFile.parentFile?.mkdirs()
            if (params.outputFile.exists()) params.outputFile.delete()

            val capturedCwd = params.requestCwd ?: MediaPathResolver.currentRequestCwd()
            val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                html = params.html,
                stripVideo = false,
                stripAudio = true,
            )
            val memSnap = StudioHardwareOptimizer.queryMemorySnapshot(appContext)
            val atlasLayout = StudioTileAtlas.selectAtlasLayout(
                tileW = params.width,
                tileH = params.height,
                html = strippedHtml,
                totalFrames = totalFrames,
                staticSingleFrame = params.staticSingleFrame,
                transparentBackground = false,
                maxTiles = 4,
                availableRamBytes = memSnap.effectiveAvailableBytes(),
            )
            val externalized = StudioGpuEffects.externalizeInlineBase64Images(strippedHtml)
            val preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
                html = externalized.html,
                authoredW = params.authoredWidth,
                authoredH = params.authoredHeight,
                renderW = atlasLayout.tileW,
                renderH = atlasLayout.tileH,
                transparentBg = false,
                disableWillChange = false,
                reportDirtyBand = false,
            )
            val targetRefreshHz = StudioHardwareOptimizer.queryMaxDisplayRefreshRate(appContext)

            // 1. Configure and start the single hardware MediaCodec Surface encoder
            codec = createAndConfigureEncoder(params)
            inputSurface = codec.createInputSurface()
            codec.start()

            // 2. Start dedicated high-priority MediaCodec output drain -> MediaMuxer thread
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
                                    if (params.isCancelled()) break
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

            // 4. Compile 1-pass OES quad program (supports Tile Atlas UV bounds + hardware fade alpha)
            glProgram = compileProgram(DIRECT_VERT_SHADER, DIRECT_FRAG_SHADER)
            val aPosLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
            val uTexLoc = GLES20.glGetUniformLocation(glProgram, "uTex")
            val uTexMatLoc = GLES20.glGetUniformLocation(glProgram, "uTexMatrix")
            val uTileBoundsLoc = GLES20.glGetUniformLocation(glProgram, "uTileBounds")
            val uAlphaLoc = GLES20.glGetUniformLocation(glProgram, "uAlpha")
            val uBgColorLoc = GLES20.glGetUniformLocation(glProgram, "uBgColor")
            val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(QUAD_COORDS)
                    position(0)
                }
            val bgR = Color.red(params.bgColorArgb) / 255f
            val bgG = Color.green(params.bgColorArgb) / 255f
            val bgB = Color.blue(params.bgColorArgb) / 255f

            fun drawOesTileToEncoder(
                texId: Int,
                texMatrix: FloatArray,
                tileBounds: FloatArray,
                alpha: Float,
                ptsUs: Long,
            ) {
                GLES20.glViewport(0, 0, params.width, params.height)
                GLES20.glUseProgram(glProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniform1i(uTexLoc, 0)
                GLES20.glUniformMatrix4fv(uTexMatLoc, 1, false, texMatrix, 0)
                GLES20.glUniform4f(uTileBoundsLoc, tileBounds[0], tileBounds[1], tileBounds[2], tileBounds[3])
                GLES20.glUniform1f(uAlphaLoc, alpha.coerceIn(0f, 1f))
                GLES20.glUniform3f(uBgColorLoc, bgR, bgG, bgB)
                quadBuf.position(0)
                GLES20.glEnableVertexAttribArray(aPosLoc)
                GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(aPosLoc)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            }

            // 5. Eagerly spin up cross-process render-only SurfacePool (if eligible) in parallel
            // with local WebView initialization so remote peers are already warming up!
            val requestedRemote = if (!params.staticSingleFrame && totalFrames >= 120) {
                params.maxRemoteWorkers.coerceIn(0, 2)
            } else {
                0
            }
            if (requestedRemote > 0) {
                surfacePool = StudioHtmlSurfacePool(
                    appContext = appContext,
                    strippedHtml = strippedHtml,
                    baseDir = params.baseDir,
                    requestCwd = capturedCwd,
                    tileW = params.width,
                    tileH = params.height,
                    authoredW = params.authoredWidth,
                    authoredH = params.authoredHeight,
                    fps = params.fps,
                    totalFrames = totalFrames,
                    bgColorArgb = params.bgColorArgb,
                    maxRemoteWorkers = requestedRemote,
                ).apply {
                    seedInitialLocalBatch(min(atlasLayout.batchSize, totalFrames))
                    allocateAndStartOnGlThread()
                }
            }

            // 6. Create local OES SurfaceTexture at atlas dimensions (1:1 tile pixel match)
            oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = true)
            oesCallbackThread = HandlerThread("PiStudioDirectOesCb").apply { start() }
            val oesCallbackHandler = Handler(oesCallbackThread.looper)
            surfaceTexture = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                setOnFrameAvailableListener({ oesSync.onFrameAvailable() }, oesCallbackHandler)
            }
            vdSurface = Surface(surfaceTexture)
            val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

            // 7. Initialize local VirtualDisplay + Presentation + WebView on Main Looper
            val readyLatch = CountDownLatch(1)
            val readySignaled = AtomicBoolean(false)
            val initError = AtomicReference<Throwable?>(null)
            val visualStateSeq = AtomicLong(0L)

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
                        if (tries >= 260) {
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
                                cleaned == "1" -> postMainDelayed(12L) { signalReady() }
                                else -> postMainDelayed(24L) { pollOnce() }
                            }
                        }
                    }
                    postMainDelayed(16L) { pollOnce() }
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
                        w = atlasLayout.atlasW,
                        h = atlasLayout.atlasH,
                        surface = vdSurface,
                        requestedRefreshRateHz = targetRefreshHz,
                    ) ?: throw DirectEncodeUnsupportedException("createVirtualDisplay returned null")
                    virtualDisplayRef.set(vd)

                    val activity = PiActivityTracker.currentActivity()
                    val hasLiveActivity = activity != null && !activity.isFinishing && !activity.isDestroyed
                    val presContext: Context = if (hasLiveActivity) {
                        activity!!
                    } else {
                        appContext.createDisplayContext(vd.display)
                    }
                    val usePrivateType = !hasLiveActivity
                    val hwWvHolder = AtomicReference<WebView?>(null)
                    val pres = object : android.app.Presentation(
                        presContext,
                        vd.display,
                        android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                    ) {
                        override fun onCreate(savedInstanceState: android.os.Bundle?) {
                            super.onCreate(savedInstanceState)
                            val contentWv = hwWvHolder.get() ?: return
                            setContentView(contentWv, android.view.ViewGroup.LayoutParams(atlasLayout.atlasW, atlasLayout.atlasH))
                            StudioGpuEffects.configurePresentationWindow(
                                window = window,
                                w = atlasLayout.atlasW,
                                h = atlasLayout.atlasH,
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
                                if (atlasLayout.isTiled && req.url?.path == StudioTileAtlas.ATLAS_TILE_PATH) {
                                    return WebResourceResponse(
                                        "text/html",
                                        "UTF-8",
                                        ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                                    )
                                }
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
                    webViewRef.set(wv)
                    presentationRef.set(pres)
                    pres.show()

                    deferredLoad = true
                    StudioGpuEffects.awaitPresentationLayoutThen(
                        wv = wv,
                        targetW = atlasLayout.atlasW,
                        targetH = atlasLayout.atlasH,
                        mainHandler = mainHandler,
                        callbackToken = callbackToken,
                        isDisposed = { released.get() },
                    ) {
                        try {
                            if (atlasLayout.isTiled) {
                                val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                                val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
                                val hostHtml = StudioTileAtlas.buildAtlasHostHtml(atlasLayout, tileUrl, params.bgColorArgb)
                                wv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                            } else {
                                val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                                wv.loadDataWithBaseURL(baseUrl, preparedTileHtml, "text/html", "UTF-8", null)
                            }
                        } catch (t: Throwable) {
                            initError.compareAndSet(null, t)
                            signalReady()
                        }
                    }
                } catch (t: Throwable) {
                    initError.compareAndSet(null, DirectEncodeUnsupportedException("Direct HTML setup failed: ${t.message}", t))
                    signalReady()
                } finally {
                    setupLatch.countDown()
                    if (!deferredLoad && initError.get() != null) signalReady()
                }
            }
            setupLatch.await(8_000L, TimeUnit.MILLISECONDS)
            if (!readyLatch.await(15_000L, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Direct HTML WebView did not become ready within 15s")
            }
            initError.get()?.let { throw it }

            val activeWv = webViewRef.get()
                ?: throw DirectEncodeUnsupportedException("Direct HTML WebView unavailable after ready")
            val activeSurfaceTex = surfaceTexture!!

            // Helper: commit a local hardware draw on the Main Looper.
            // CRITICAL: Always call `wv.invalidate()` BEFORE `wv.postVisualStateCallback(...)`
            // so Chromium schedules DrawGL on the very next VSync instead of stalling on the fallback timer.
            fun commitLocalHw(onDone: () -> Unit) {
                if (released.get() || renderProcessDead.get()) {
                    onDone()
                    return
                }
                val committed = AtomicBoolean(false)
                fun finishOnce() {
                    if (committed.compareAndSet(false, true)) onDone()
                }
                runCatching { activeWv.invalidate() }
                val cbId = visualStateSeq.incrementAndGet()
                runCatching {
                    activeWv.postVisualStateCallback(
                        cbId,
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                finishOnce()
                            }
                        },
                    )
                }.onFailure {
                    finishOnce()
                }
                postMainDelayed(180L) {
                    if (!committed.get()) {
                        runCatching { activeWv.invalidate() }
                        finishOnce()
                    }
                }
            }

            // Helper: kick off an async local batch render (single or 2x2 Tile Atlas) on Main Looper
            fun startLocalBatchAsync(
                startFrame: Int,
                frameCount: Int,
                forceRepaint: Boolean,
            ): LocalInFlightBatch {
                val batch = LocalInFlightBatch(
                    startFrame = startFrame,
                    frameCount = frameCount,
                    baselineSeq = oesSync.currentProducedSeq(),
                    forceRepaint = forceRepaint,
                )
                val timesMs = DoubleArray(frameCount) { i ->
                    StudioTileAtlas.frameTimeMsExact(startFrame + i, params.fps)
                }
                val onSeekResult: (String?) -> Unit = { rawRes ->
                    if (released.get() || renderProcessDead.get()) {
                        batch.errorMessage = "Direct HTML WebView render process exited"
                        batch.latch.countDown()
                    } else if (rawRes != null && rawRes.startsWith("ERR:")) {
                        batch.errorMessage = "Frame render error: ${rawRes.removePrefix("ERR:")}"
                        batch.latch.countDown()
                    } else {
                        val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, atlasLayout.atlasH)
                        if (directive.statusCode == 0) {
                            batch.errorMessage = "Composition seek error at frame $startFrame"
                            batch.latch.countDown()
                        } else if (directive.statusCode == 3 && !forceRepaint) {
                            batch.unchanged = true
                            batch.latch.countDown()
                        } else {
                            if (directive.statusCode == 2) {
                                var polls = 0
                                fun pollPending() {
                                    if (released.get() || renderProcessDead.get()) {
                                        batch.errorMessage = "Direct HTML WebView render process exited"
                                        batch.latch.countDown()
                                        return
                                    }
                                    if (polls >= 60) {
                                        commitLocalHw { batch.latch.countDown() }
                                        return
                                    }
                                    polls++
                                    seekBridge.pollPending(activeWv) { pRes ->
                                        val cleaned = pRes?.trim()?.removeSurrounding("\"")
                                        if (cleaned == "1") {
                                            commitLocalHw { batch.latch.countDown() }
                                        } else {
                                            postMainDelayed(12L) { pollPending() }
                                        }
                                    }
                                }
                                postMainDelayed(8L) { pollPending() }
                            } else {
                                commitLocalHw { batch.latch.countDown() }
                            }
                        }
                    }
                }

                postMainDelayed(0L) {
                    if (released.get() || renderProcessDead.get()) {
                        batch.errorMessage = "Direct HTML WebView unavailable"
                        batch.latch.countDown()
                        return@postMainDelayed
                    }
                    if (atlasLayout.isTiled) {
                        seekBridge.seekBatch(activeWv, timesMs, forceRepaint, onSeekResult)
                    } else {
                        seekBridge.seek(activeWv, timesMs[0], forceRepaint, onSeekResult)
                    }
                }
                return batch
            }

            fun latchLocalOesTexture() {
                if (!oesSync.consumeLatestAll {
                        runCatching {
                            activeSurfaceTex.updateTexImage()
                            activeSurfaceTex.getTransformMatrix(stMatrix)
                        }
                    }) {
                    runCatching {
                        activeSurfaceTex.updateTexImage()
                        activeSurfaceTex.getTransformMatrix(stMatrix)
                    }
                }
            }

            fun awaitAndLatchLocalBatch(batch: LocalInFlightBatch, firstFrame: Boolean) {
                val ok = batch.latch.await(5_000L, TimeUnit.MILLISECONDS)
                if (!ok) {
                    throw IllegalStateException("Direct HTML local batch timed out at frame ${batch.startFrame}")
                }
                batch.errorMessage?.let { throw IllegalStateException(it) }
                if (!batch.unchanged || firstFrame) {
                    val budgetMs = if (firstFrame) 1200L else 350L
                    oesSync.awaitFrameAfter(batch.baselineSeq, budgetMs) {
                        released.get() || renderProcessDead.get() || params.isCancelled()
                    }
                    latchLocalOesTexture()
                }
            }

            // 8. Cold-start warm-up prime BEFORE frame 0 so Chromium's compositor & VirtualDisplay
            // BufferQueue are 100% live before we capture frame 0 (eliminates blank first frames).
            val primeBaseline = oesSync.currentProducedSeq()
            val primeLatch = CountDownLatch(1)
            postMainDelayed(0L) {
                if (released.get() || renderProcessDead.get()) {
                    primeLatch.countDown()
                    return@postMainDelayed
                }
                activeWv.evaluateJavascript(
                    "(function(){try{window.__piStudioNudgeCompositor&&window.__piStudioNudgeCompositor();}catch(e){}return '1';})()",
                ) {
                    commitLocalHw { primeLatch.countDown() }
                }
            }
            primeLatch.await(1_000L, TimeUnit.MILLISECONDS)
            oesSync.awaitFrameAfter(primeBaseline, 250L) {
                released.get() || renderProcessDead.get() || params.isCancelled()
            }
            latchLocalOesTexture()

            var renderedCount = 0
            var skippedRepaints = 0

            if (params.staticSingleFrame) {
                // 9A. Static 1-Pass Fast Path: render frame 0 ONCE, then draw all N frames directly
                // into MediaCodec at hardware GPU speed (500–1000+ fps) with optional fade alpha!
                val frame0Batch = startLocalBatchAsync(0, 1, forceRepaint = true)
                awaitAndLatchLocalBatch(frame0Batch, firstFrame = true)
                for (frameIdx in 0 until totalFrames) {
                    if (params.isCancelled()) {
                        throw InterruptedException("Render cancelled")
                    }
                    drainError.get()?.let { throw it }
                    val ptsUs = frameTimestampUs(frameIdx, params.fps)
                    val ptsMs = frameTimestampMs(frameIdx, params.fps)
                    val alpha = StudioGpuEffects.computeStaticFadeAlpha(
                        ptsMs = ptsMs,
                        durationMs = params.durationMs,
                        fadeInMs = params.staticFadeInMs,
                        fadeOutMs = params.staticFadeOutMs,
                    )
                    drawOesTileToEncoder(oesTexId, stMatrix, FULL_UV_BOUNDS, alpha, ptsUs)
                    renderedCount++
                    if (frameIdx > 0) skippedRepaints++
                    if (renderedCount == 1 || renderedCount == totalFrames || renderedCount % 16 == 0) {
                        params.onProgress?.invoke(renderedCount, totalFrames)
                    }
                }
            } else {
                // 9B. Dynamic 2x2 Tile Atlas + Depth-1 Async Prefetch + Cross-Process SurfacePool Loop
                val initialCount = min(atlasLayout.batchSize, totalFrames)
                var inFlightLocal: LocalInFlightBatch? = startLocalBatchAsync(0, initialCount, forceRepaint = true)
                var hasRenderedLocal = false
                var frameIdx = 0

                while (frameIdx < totalFrames) {
                    if (params.isCancelled()) {
                        throw InterruptedException("Render cancelled")
                    }
                    drainError.get()?.let { throw it }
                    if (renderProcessDead.get()) {
                        throw IllegalStateException("Direct HTML WebView render process exited")
                    }

                    val pendingLocal = inFlightLocal
                    if (pendingLocal != null && pendingLocal.startFrame == frameIdx) {
                        inFlightLocal = null
                        awaitAndLatchLocalBatch(pendingLocal, firstFrame = !hasRenderedLocal)
                        if (pendingLocal.unchanged && hasRenderedLocal) {
                            skippedRepaints += pendingLocal.frameCount
                        }
                        hasRenderedLocal = true

                        // Depth-1 async prefetch: claim and start the NEXT local batch BEFORE
                        // drawing the current batch's tiles into MediaCodec so WebView & VPU overlap!
                        val nextRange = if (surfacePool != null) {
                            surfacePool.claimNextLocalBatch(atlasLayout.batchSize)
                        } else {
                            val nextStart = frameIdx + pendingLocal.frameCount
                            if (nextStart < totalFrames) {
                                nextStart until min(totalFrames, nextStart + atlasLayout.batchSize)
                            } else {
                                null
                            }
                        }
                        if (nextRange != null) {
                            inFlightLocal = startLocalBatchAsync(
                                startFrame = nextRange.first,
                                frameCount = nextRange.last - nextRange.first + 1,
                                forceRepaint = false,
                            )
                        }

                        for (t in 0 until pendingLocal.frameCount) {
                            val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                            val bounds = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                            drawOesTileToEncoder(oesTexId, stMatrix, bounds, 1f, ptsUs)
                            renderedCount++
                        }
                        frameIdx += pendingLocal.frameCount
                        params.onProgress?.invoke(renderedCount, totalFrames)
                        continue
                    }

                    // Check if a remote cross-process worker owns the batch starting at `frameIdx`
                    val remoteBatch = surfacePool?.findInFlightBatchStartingAt(frameIdx)
                    if (remoteBatch != null) {
                        val ok = surfacePool.awaitAndLatchRemoteBatch(remoteBatch, params.isCancelled)
                        if (ok) {
                            if (remoteBatch.unchanged) {
                                skippedRepaints += remoteBatch.frameCount
                            }
                            for (t in 0 until remoteBatch.frameCount) {
                                val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                                val bounds = StudioTileAtlas.computeTileUvBounds(remoteBatch.slot.layout, t)
                                drawOesTileToEncoder(
                                    texId = remoteBatch.slot.oesTexId,
                                    texMatrix = remoteBatch.slot.stMatrix,
                                    tileBounds = bounds,
                                    alpha = 1f,
                                    ptsUs = ptsUs,
                                )
                                renderedCount++
                            }
                            val consumed = remoteBatch.frameCount
                            surfacePool.onRemoteBatchConsumed(remoteBatch)
                            frameIdx += consumed
                            params.onProgress?.invoke(renderedCount, totalFrames)
                            continue
                        }
                    }

                    // Fallback: neither local prefetch nor a live remote batch starts at `frameIdx`
                    // (e.g. a remote worker failed and its frames were requeued).
                    if (inFlightLocal != null) {
                        val abandoned = inFlightLocal
                        inFlightLocal = null
                        abandoned.latch.await(2_000L, TimeUnit.MILLISECONDS)
                        oesSync.consumeLatestAll {
                            runCatching {
                                activeSurfaceTex.updateTexImage()
                                activeSurfaceTex.getTransformMatrix(stMatrix)
                            }
                        }
                        surfacePool?.requeueLocalBatch(abandoned.startFrame, abandoned.frameCount)
                    }

                    val fallbackRange = surfacePool?.claimLocalFallbackRange(frameIdx, atlasLayout.batchSize)
                        ?: (frameIdx until min(totalFrames, frameIdx + atlasLayout.batchSize))
                    val fallbackCount = (fallbackRange.last - fallbackRange.first + 1).coerceAtLeast(1)
                    val syncBatch = startLocalBatchAsync(
                        startFrame = frameIdx,
                        frameCount = fallbackCount,
                        forceRepaint = !hasRenderedLocal,
                    )
                    awaitAndLatchLocalBatch(syncBatch, firstFrame = !hasRenderedLocal)
                    if (syncBatch.unchanged && hasRenderedLocal) {
                        skippedRepaints += syncBatch.frameCount
                    }
                    hasRenderedLocal = true

                    // Re-prime depth-1 prefetch for the next local slot
                    val nextRange = if (surfacePool != null) {
                        surfacePool.claimNextLocalBatch(atlasLayout.batchSize)
                    } else {
                        val nextStart = frameIdx + fallbackCount
                        if (nextStart < totalFrames) {
                            nextStart until min(totalFrames, nextStart + atlasLayout.batchSize)
                        } else {
                            null
                        }
                    }
                    if (nextRange != null) {
                        inFlightLocal = startLocalBatchAsync(
                            startFrame = nextRange.first,
                            frameCount = nextRange.last - nextRange.first + 1,
                            forceRepaint = false,
                        )
                    }

                    for (t in 0 until fallbackCount) {
                        val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                        val bounds = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                        drawOesTileToEncoder(oesTexId, stMatrix, bounds, 1f, ptsUs)
                        renderedCount++
                    }
                    frameIdx += fallbackCount
                    params.onProgress?.invoke(renderedCount, totalFrames)
                }

                // Drain any trailing speculative local prefetch cleanly before teardown
                inFlightLocal?.let { trailing ->
                    trailing.latch.await(500L, TimeUnit.MILLISECONDS)
                }
            }

            // 10. Signal EOS and wait cleanly for the async drain thread to finalize the MP4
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

            val workersUsed = surfacePool?.peakTotalRenderers() ?: 1
            return EncodeResult(
                outputFile = params.outputFile,
                renderedFrames = renderedCount,
                skippedRepaintFrames = skippedRepaints,
                workersUsed = workersUsed,
                atlasBatchSize = atlasLayout.batchSize,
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
                    runCatching { surfacePool?.releaseOnGlThread() }
                    if (oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    if (glProgram != 0) GLES20.glDeleteProgram(glProgram)
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            } else {
                runCatching { surfacePool?.releaseOnGlThread() }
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
