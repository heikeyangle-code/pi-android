package app.pi.bridge.studio

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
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
import androidx.media3.common.C
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import com.google.common.collect.ImmutableList
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pi Media Architecture v4 — Native Hardware GPU Primitives:
 * 1. [WebViewOesCompositeEffect]: Deterministic System WebView overlay with:
 *    - Hardware zero-copy VirtualDisplay OES path for opaque HTML/WebGL compositions.
 *    - Guaranteed true-alpha ARGB_8888 `GL_TEXTURE_2D` path (`GLUtils.texSubImage2D`) for transparent
 *      overlays over `<video>` (immune to SurfaceFlinger opaque VirtualDisplay and OEM `Surface.lockCanvas` RGBX bugs).
 *    - Unchanged-frame skip fast path when overlay DOM/animations are static between frames.
 *    - Main-Looper `Handler` timers (`Message.obtain`) so detached offscreen WebViews NEVER hang.
 * 2. [InPipelineFrameTapEffect]: Zero-extra-pass GPU framebuffer tap for `verifyFrames`.
 * 3. [StudioAudioGainFadeProcessor]: Sample-accurate Media3 PCM audio gain, fade-in/out, and ducking.
 */
@OptIn(UnstableApi::class)
object StudioGpuEffects {

    private const val VERTEX_SHADER = """
#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    private const val OES_COMPOSITE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform samplerExternalOES uOverlaySampler;
uniform sampler2D uOverlay2dSampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
uniform float uUse2dOverlay;
uniform vec4 uTileBounds;
uniform vec4 uVidM0;
uniform vec2 uVidM1;
uniform vec4 uVidColor0;
uniform vec4 uVidColor1;
uniform vec4 uVidColor2;
uniform vec4 uVidLocal0;
uniform vec2 uVidLocal1;
uniform vec4 uVidClip;
uniform vec4 uVidClip2;
uniform vec4 uVidMisc;
uniform vec3 uVidBg;
varying vec2 vTexSamplingCoord;

void main() {
    vec4 base = texture2D(uTexSampler, vTexSamplingCoord);
    if (uVidMisc.z > 0.5) {
        vec2 q = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        vec2 src = vec2(uVidM0.x * q.x + uVidM0.z * q.y + uVidM1.x, uVidM0.y * q.x + uVidM0.w * q.y + uVidM1.y);
        vec2 ql = vec2(uVidLocal0.x * q.x + uVidLocal0.z * q.y + uVidLocal1.x, uVidLocal0.y * q.x + uVidLocal0.w * q.y + uVidLocal1.y);
        float inB = step(0.0, src.x) * step(src.x, 1.0) * step(0.0, src.y) * step(src.y, 1.0);
        float clipA = 1.0;
        if (uVidClip.x > 0.5 && uVidClip.x < 1.5) {
            clipA = step(uVidClip.y, ql.x) * step(ql.x, uVidClip.w) * step(uVidClip.z, ql.y) * step(ql.y, uVidClip2.x);
        } else if (uVidClip.x > 1.5) {
            vec2 dd = (ql - vec2(uVidClip.y, uVidClip.z)) / max(vec2(uVidClip.w, uVidClip2.x), vec2(0.0001));
            clipA = step(dot(dd, dd), 1.0);
        }
        vec3 vcol = uVidBg;
        if (inB * clipA > 0.5) {
            vec2 buv = vec2(src.x, 1.0 - src.y);
            if (uVidMisc.y > 0.25) {
                vec2 r = vec2(uVidMisc.y) * uVidClip2.yz;
                vec2 rA = r * 0.7;
                vec3 sum = texture2D(uTexSampler, buv).rgb * 0.25;
                sum += texture2D(uTexSampler, clamp(buv + vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(buv - vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(buv + vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(buv - vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(buv + vec2(r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(buv + vec2(-r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(buv + vec2(r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(buv + vec2(-r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
                vcol = sum;
            } else {
                vcol = texture2D(uTexSampler, buv).rgb;
            }
            vcol = clamp(vec3(dot(uVidColor0.xyz, vcol) + uVidColor0.w,
                              dot(uVidColor1.xyz, vcol) + uVidColor1.w,
                              dot(uVidColor2.xyz, vcol) + uVidColor2.w), 0.0, 1.0);
            vcol = mix(uVidBg, vcol, uVidMisc.x);
        }
        base = vec4(vcol, 1.0);
    }
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 ovUv2d = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        ov = texture2D(uOverlay2dSampler, clamp(ovUv2d, 0.0, 1.0));
    } else {
        vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
        vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
        ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    }
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = ov.rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + base.rgb * (1.0 - a);
    gl_FragColor = vec4(outRgb, max(base.a, a));
}
"""

    private const val OES_PROBE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
varying vec2 vTexSamplingCoord;
void main() {
    vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
}
"""

    private const val OES_STAMP_READ_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform vec2 uSampleUv;
void main() {
    vec2 ovUv = (uOverlayMatrix * vec4(uSampleUv, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
}
"""

    // Process-wide cached result of the 1ms GPU FBO alpha self-probe on this device's SurfaceFlinger:
    // true  = VirtualDisplay + translucent Presentation preserves alpha=0 -> 100% zero-copy GPU OES!
    // false = OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap + Dirty-Band path.
    @Volatile
    private var cachedVirtualDisplayPreservesAlpha: Boolean? = null

    private fun createOesTextureId(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return texId
    }

    private fun create2dTextureId(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val seed = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, seed)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }

    // ----------------------------------------- Zero-Copy WebView OES + True-Alpha 2D Overlay ----

    internal fun create160DpiContext(ctx: Context, display: android.view.Display? = null): Context = runCatching {
        val base = if (display != null) ctx.createDisplayContext(display) else ctx
        val cfg = Configuration(base.resources.configuration).apply {
            densityDpi = DisplayMetrics.DENSITY_MEDIUM
            fontScale = 1.0f
        }
        base.createConfigurationContext(cfg)
    }.getOrDefault(ctx)

    internal fun presentationWebViewContext(pres: android.app.Presentation): Context =
        if (pres.context.resources.displayMetrics.densityDpi == DisplayMetrics.DENSITY_MEDIUM) {
            pres.context
        } else {
            create160DpiContext(pres.context)
        }

    internal fun createRenderVirtualDisplay(
        dm: DisplayManager,
        name: String,
        w: Int,
        h: Int,
        surface: Surface,
    ): VirtualDisplay? = dm.createVirtualDisplay(
        name,
        w,
        h,
        DisplayMetrics.DENSITY_MEDIUM,
        surface,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
    )

    internal fun configurePresentationWindow(
        window: android.view.Window?,
        w: Int,
        h: Int,
        translucent: Boolean,
    ) {
        if (window == null) return
        if (translucent) {
            window.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
        }
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.setGravity(Gravity.TOP or Gravity.START)
        window.setLayout(w, h)
    }

    /**
     * Resets through 0 before applying 100% scale so Chromium `AwSettings.setInitialPageScale`
     * always recomputes `100 / mDipScale / 100` using the WebView's finalized attached display
     * `dipScale` (working around Chromium `AwSettings.setDipScale` not re-syncing native scale).
     */
    internal fun applyDeterministicScale(wv: WebView) {
        wv.setInitialScale(0)
        wv.setInitialScale(100)
    }

    /**
     * Waits for a Presentation-hosted WebView to finish its async `ViewRootImpl.performTraversals()`
     * attach + layout at `(targetW, targetH)` BEFORE applying initial scale and loading HTML.
     * Prevents scripts from seeing `window.innerWidth === 0` (e.g. falling back to 1920x1080 on 4K)
     * and guarantees `AwContents.onAttachedToWindow` has finalized `mDipScale` before `setInitialScale(100)`.
     */
    internal fun awaitPresentationLayoutThen(
        wv: WebView,
        targetW: Int,
        targetH: Int,
        mainHandler: Handler,
        callbackToken: Any,
        isDisposed: () -> Boolean,
        onReady: () -> Unit,
    ) {
        val fired = AtomicBoolean(false)
        var layoutListener: View.OnLayoutChangeListener? = null
        fun complete(forceMeasure: Boolean) {
            if (!fired.compareAndSet(false, true)) return
            layoutListener?.let { runCatching { wv.removeOnLayoutChangeListener(it) } }
            layoutListener = null
            if (isDisposed()) return
            if (forceMeasure && (wv.width != targetW || wv.height != targetH)) {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, targetW, targetH)
            }
            applyDeterministicScale(wv)
            onReady()
        }
        if (wv.isAttachedToWindow && wv.width == targetW && wv.height == targetH) {
            complete(forceMeasure = false)
            return
        }
        layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.isAttachedToWindow && v.width == targetW && v.height == targetH) {
                val msg = Message.obtain(mainHandler) { complete(forceMeasure = false) }
                msg.obj = callbackToken
                mainHandler.sendMessage(msg)
            }
        }
        wv.addOnLayoutChangeListener(layoutListener)
        wv.requestLayout()
        val timeoutMsg = Message.obtain(mainHandler) { complete(forceMeasure = true) }
        timeoutMsg.obj = callbackToken
        mainHandler.sendMessageDelayed(timeoutMsg, 400L)
    }

    private val VIEWPORT_META_REGEX = Regex(
        """<meta\b[^>]*\bname\s*=\s*(?:"viewport"|'viewport'|viewport\b)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    internal fun stripViewportMetaTags(html: String): String =
        VIEWPORT_META_REGEX.replace(html, "")

    class WebViewOesCompositeEffect(
        private val html: String,
        private val baseDir: File?,
        private val authoredWidth: Int,
        private val authoredHeight: Int,
        private val durationMs: Long,
        private val timeOffsetMs: Long = 0L,
        private val staticSinglePaint: Boolean = false,
        private val staticFadeInMs: Long = 0L,
        private val staticFadeOutMs: Long = 0L,
        private val transparentBackground: Boolean = true,
        private val requestCwd: String? = MediaPathResolver.currentRequestCwd(),
        private val fps: Int = 30,
        private val totalFrames: Int = 0,
        private val bgColorArgb: Int = Color.BLACK,
        private val videoNaturalJson: String = "",
    ) : GlEffect {

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
            val safeFps = fps.coerceIn(1, 120)
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val callbackToken = Any()
                private val released = AtomicBoolean(false)
                // Dedicated callback thread prevents SurfaceTexture.onFrameAvailable from stalling
                // on Looper-less GL threads or competing with UI/WebView work on the main Looper.
                private val oesCallbackThread = HandlerThread("PiStudioOesCallback").apply { start() }
                private val oesCallbackHandler = Handler(oesCallbackThread.looper)
                private val program = GlProgram(VERTEX_SHADER, OES_COMPOSITE_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private val oesTexId = createOesTextureId()
                private val overlay2dTexId = create2dTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val frameAvailable = AtomicBoolean(false)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                private val frameLock = Object()
                private val bitmapLock = Any()
                private var overlayBitmap: Bitmap? = null
                private var overlayBitmapMaxW = 0
                private var overlayBitmapMaxH = 0
                private var overlayTexUploadedW = 0
                private var overlayTexUploadedH = 0
                private var dirtyUploadTop = 0
                private var dirtyUploadHeight = 0
                private var bitmapDirty = false
                private var hasRenderedOverlayFrame = false
                private var lastVisibleBandTop = -1
                private var lastVisibleBandBottom = -1
                private val visualStateSeq = AtomicLong(0L)
                private val renderProcessDead = AtomicBoolean(false)
                private val webViewRef = AtomicReference<WebView?>(null)
                private val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
                private val presentationRef = AtomicReference<android.app.Presentation?>(null)
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Long.MIN_VALUE
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)
                private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH)
                private var preparedTileHtml: String = ""
                private var loadedBatchStartFrame: Int = Int.MIN_VALUE
                private var atlasBroken: Boolean = false
                private var effectiveTotalFrames: Int = 0
                private var prefetchedBatchStart: Int = Int.MIN_VALUE
                private var prefetchLatch: CountDownLatch? = null
                private var prefetchError: AtomicReference<Throwable?>? = null
                private var prefetchUnchanged: Boolean = false
                private var activeOesTexId: Int = oesTexId
                private var activeStMatrix: FloatArray = stMatrix
                private var currentVideoFx: String = ""
                private var batchVideoFx: List<String> = emptyList()
                private var prefetchedVideoFx: List<String> = emptyList()
                private var atlasBatchSeq: Int = 0
                private var prefetchedBatchSeq: Int = 0
                private var consecutiveAtlasFailures: Int = 0
                private var stampFboId: Int = 0
                private var stampTexId: Int = 0
                private var stampTexW: Int = 0
                private var stampProgram: GlProgram? = null
                private var stampReadBuf: ByteBuffer? = null
                private var stampReadBytes: ByteArray = ByteArray(0)
                private val fullTileBounds = floatArrayOf(0f, 0f, 1f, 1f)
                private var currentTileBounds = fullTileBounds

                init {
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            synchronized(frameLock) {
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

                private fun disableAtlasLayout() {
                    if (atlasLayout.isTiled) {
                        atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                        surfaceTexture.setDefaultBufferSize(renderW, renderH)
                        loadedBatchStartFrame = Int.MIN_VALUE
                        currentTileBounds = fullTileBounds
                        clearPrefetch()
                    }
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    renderW = inputWidth.coerceIn(64, 4096)
                    renderH = inputHeight.coerceIn(64, 4096)
                    if (!initialized) {
                        initialized = true
                        effectiveTotalFrames = if (totalFrames > 0) {
                            totalFrames
                        } else {
                            kotlin.math.max(1, ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt())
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
                        if (atlasLayout.isTiled) {
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        initOffscreenWebView(appContext, atlasLayout.atlasW, atlasLayout.atlasH)
                    } else {
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                    }
                    return Size(renderW, renderH)
                }

                private fun ensureOverlayBitmapLocked(maxW: Int, maxH: Int, targetH: Int): Bitmap {
                    val safeH = targetH.coerceIn(1, maxH)
                    val cur = overlayBitmap
                    if (cur != null && !cur.isRecycled && overlayBitmapMaxW == maxW && overlayBitmapMaxH == maxH) {
                        if (cur.width != maxW || cur.height != safeH) {
                            cur.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                        }
                        return cur
                    }
                    runCatching { cur?.recycle() }
                    val created = Bitmap.createBitmap(maxW, maxH, Bitmap.Config.ARGB_8888)
                    overlayBitmapMaxW = maxW
                    overlayBitmapMaxH = maxH
                    if (safeH != maxH) {
                        created.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                    }
                    overlayBitmap = created
                    return created
                }

                /**
                 * 1ms GPU FBO self-probe (runs at most ONCE per process on the Media3 GL thread):
                 * renders a blank transparent VirtualDisplay OES frame into a 4×4 RGBA FBO (cleared
                 * to opaque magenta first so any draw failure safely returns false) and reads back 64 bytes.
                 */
                private fun probeOesAlphaTransparent(): Boolean {
                    val prevFbo = IntArray(1)
                    val prevViewport = IntArray(4)
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)

                    val fboIds = IntArray(1)
                    val texIds = IntArray(1)
                    var probeProgram: GlProgram? = null
                    return try {
                        GLES20.glGenTextures(1, texIds, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

                        GLES20.glGenFramebuffers(1, fboIds, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texIds[0], 0)
                        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                            return false
                        }

                        GLES20.glViewport(0, 0, 4, 4)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        // Clear to opaque magenta (alpha=255) so a missing draw NEVER false-positives!
                        GLES20.glClearColor(1f, 0f, 1f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        probeProgram = GlProgram(VERTEX_SHADER, OES_PROBE_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                        }
                        probeProgram.use()
                        probeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        probeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
                        probeProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                        val pixelBuf = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
                        GLES20.glReadPixels(0, 0, 4, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
                        val bytes = ByteArray(4 * 4 * 4)
                        pixelBuf.rewind()
                        pixelBuf.get(bytes)
                        isAlphaBufferTransparent(bytes)
                    } catch (_: Throwable) {
                        false
                    } finally {
                        runCatching { probeProgram?.delete() }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                        if (fboIds[0] != 0) runCatching { GLES20.glDeleteFramebuffers(1, fboIds, 0) }
                        if (texIds[0] != 0) runCatching { GLES20.glDeleteTextures(1, texIds, 0) }
                    }
                }

                private fun initOffscreenWebView(ctx: Context, w: Int, h: Int) {
                    PiWebViewBootstrap.ensureWholeDocumentDraw()
                    val readyLatch = CountDownLatch(1)
                    val loadError = AtomicReference<Throwable?>(null)
                    val readySignaled = AtomicBoolean(false)
                    val probePhase = AtomicBoolean(false)
                    val probePageLatch = CountDownLatch(1)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // Strip <video>/<audio> src & poster when Media3 owns those streams so Chromium never
                    // fetches video bytes or competes for hardware MediaCodec decoder slots!
                    val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                        html = html,
                        stripVideo = transparentBackground,
                        stripAudio = true,
                    )

                    fun signalReady() {
                        if (readySignaled.compareAndSet(false, true)) {
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        postMainDelayed(10_000L) {
                            if (!readySignaled.get() && !released.get()) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("WebView assets/fonts/buildReady timed out after 10s"),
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
                                if (tries >= 240) {
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView assets/fonts/buildReady did not settle within 10s"),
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
                            setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else Color.BLACK)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            // useWideViewPort=false guarantees Chromium's AdjustForAndroidWebViewQuirks
                            // resolves layout viewport identically to (w, h) with 1 CSS px == 1 output px
                            // (no 980px fallback width, no <meta viewport> clamping to 1920x1080).
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            // LAYER_TYPE_NONE on Presentation renders straight to the VirtualDisplay surface
                            // without an extra 33MB+ 4K HWUI offscreen FBO (which can clip or clear to black).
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
                                    val reqUrl = req.url
                                    if (
                                        !useBitmapAlphaOverlay &&
                                        atlasLayout.isTiled &&
                                        reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                        reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH
                                    ) {
                                        return WebResourceResponse(
                                            "text/html",
                                            "UTF-8",
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "no-store"),
                                            java.io.ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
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
                                    // Safety fallback ONLY if an external subresource stalls onPageFinished;
                                    // 5s avoids racing ahead of stylesheet / @font-face parsing.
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

                    // Step 1: Hardware-first VirtualDisplay + Presentation setup on UI thread
                    val setupLatch = CountDownLatch(1)
                    val needsAlphaProbe = AtomicBoolean(false)
                    fun loadInitialDocument(targetWv: WebView) {
                        try {
                            // If first transparent render in process on Hardware VirtualDisplay, run 1ms GPU alpha probe.
                            // A 2x2 corner dot guarantees a non-empty Chromium damage rect (so SurfaceTexture ALWAYS
                            // delivers a frame) while sitting far outside the 4x4 FBO GL_NEAREST sample points (12.5%+).
                            if (transparentBackground && !useBitmapAlphaOverlay && cachedVirtualDisplayPreservesAlpha == null) {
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
                            } else if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                                preparedTileHtml = injectDeterministicClockShim(
                                    html = strippedHtml,
                                    authoredW = authoredWidth,
                                    authoredH = authoredHeight,
                                    renderW = renderW,
                                    renderH = renderH,
                                    transparentBg = transparentBackground,
                                    disableWillChange = false,
                                    reportDirtyBand = false,
                                    videoNaturalJson = videoNaturalJson,
                                    atlasTileStampH = atlasLayout.effectiveStampH,
                                )
                                val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                                val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
                                val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                    layout = atlasLayout,
                                    tileUrl = tileUrl,
                                    bgColorArgb = Color.BLACK,
                                    transparentBackground = transparentBackground,
                                )
                                targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                            } else {
                                val preparedHtml = injectDeterministicClockShim(
                                    html = strippedHtml,
                                    authoredW = authoredWidth,
                                    authoredH = authoredHeight,
                                    renderW = renderW,
                                    renderH = renderH,
                                    transparentBg = transparentBackground,
                                    disableWillChange = useBitmapAlphaOverlay,
                                    reportDirtyBand = useBitmapAlphaOverlay,
                                    videoNaturalJson = videoNaturalJson,
                                )
                                targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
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
                            val preferAlphaBitmap = shouldUseSoftwareAlphaSurface(transparentBackground)
                            val dm = if (preferAlphaBitmap) null else ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            val vd = if (dm != null) {
                                createRenderVirtualDisplay(dm, "PiStudioOes_${System.nanoTime()}", w, h, surface)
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
                                        configurePresentationWindow(window, w, h, translucent = true)
                                    }
                                }
                                val hwWv = createConfiguredWebView(presentationWebViewContext(pres), software = false)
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
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                    }
                                }
                            } else {
                                vd?.release()
                                disableAtlasLayout()
                                useBitmapAlphaOverlay = true
                                wv = createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                    layoutSoftwareWebView(swWv, renderW, renderH)
                                }
                            }
                            webViewRef.set(wv)

                            if (usingPresentation) {
                                deferredLoad = true
                                awaitPresentationLayoutThen(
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

                    // Step 2 (one-time per process): Execute 1ms GPU alpha self-probe on the GL thread
                    if (needsAlphaProbe.get() && loadError.get() == null && !released.get()) {
                        probePageLatch.await(1000, TimeUnit.MILLISECONDS)
                        postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                frameLock.wait(250)
                            }
                        }
                        val gotFrame = frameAvailable.getAndSet(false)
                        val supportsAlpha = if (gotFrame) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                probeOesAlphaTransparent()
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    // OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap fallback
                                    useBitmapAlphaOverlay = true
                                    disableAtlasLayout()
                                    runCatching { presentationRef.getAndSet(null)?.dismiss() }
                                    runCatching { webViewRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                        webViewRef.set(swWv)
                                    }
                                } else {
                                    webViewRef.get()
                                }
                                if (targetWv != null) {
                                    if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                                        preparedTileHtml = injectDeterministicClockShim(
                                            html = strippedHtml,
                                            authoredW = authoredWidth,
                                            authoredH = authoredHeight,
                                            renderW = renderW,
                                            renderH = renderH,
                                            transparentBg = transparentBackground,
                                            disableWillChange = false,
                                            reportDirtyBand = false,
                                            videoNaturalJson = videoNaturalJson,
                                            atlasTileStampH = atlasLayout.effectiveStampH,
                                        )
                                        val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                                        val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
                                        val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                            layout = atlasLayout,
                                            tileUrl = tileUrl,
                                            bgColorArgb = Color.BLACK,
                                            transparentBackground = transparentBackground,
                                        )
                                        targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                                    } else {
                                        val preparedHtml = injectDeterministicClockShim(
                                            html = strippedHtml,
                                            authoredW = authoredWidth,
                                            authoredH = authoredHeight,
                                            renderW = renderW,
                                            renderH = renderH,
                                            transparentBg = transparentBackground,
                                            disableWillChange = useBitmapAlphaOverlay,
                                            reportDirtyBand = useBitmapAlphaOverlay,
                                            videoNaturalJson = videoNaturalJson,
                                        )
                                        targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                                    }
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
                        runCatching { presentationRef.getAndSet(null)?.dismiss() }
                        runCatching {
                            webViewRef.getAndSet(null)?.let { wv ->
                                wv.stopLoading()
                                wv.onPause()
                                wv.destroy()
                            }
                        }
                        runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                        synchronized(bitmapLock) {
                            runCatching { overlayBitmap?.recycle() }
                            overlayBitmap = null
                            overlayBitmapMaxW = 0
                            overlayBitmapMaxH = 0
                        }
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(1500, TimeUnit.MILLISECONDS)
                }

                private fun layoutSoftwareWebView(wv: WebView, w: Int, h: Int) {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    wv.measure(wSpec, hSpec)
                    wv.layout(0, 0, w, h)
                    applyDeterministicScale(wv)
                }

                private fun paintWebViewToBitmap(wv: WebView, bandTop: Int, bandBottom: Int) {
                    val safeTop = bandTop.coerceIn(0, (renderH - 1).coerceAtLeast(0))
                    val safeBottom = bandBottom.coerceIn(safeTop + 1, renderH)
                    val bandH = safeBottom - safeTop
                    synchronized(bitmapLock) {
                        val bmp = ensureOverlayBitmapLocked(renderW, renderH, bandH)
                        if (transparentBackground) {
                            bmp.eraseColor(Color.TRANSPARENT)
                        } else {
                            bmp.eraseColor(Color.BLACK)
                        }
                        val canvas = Canvas(bmp)
                        if (safeTop > 0) {
                            canvas.translate(0f, -safeTop.toFloat())
                        }
                        wv.draw(canvas)
                        dirtyUploadTop = safeTop
                        dirtyUploadHeight = bandH
                        bitmapDirty = true
                    }
                }

                private fun uploadBitmapTo2dTextureIfDirty() {
                    synchronized(bitmapLock) {
                        if (!bitmapDirty) return
                        val bmp = overlayBitmap ?: return
                        if (bmp.isRecycled) return
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlay2dTexId)
                        if (overlayTexUploadedW == renderW && overlayTexUploadedH == renderH) {
                            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, dirtyUploadTop, bmp)
                        } else {
                            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                            overlayTexUploadedW = bmp.width
                            overlayTexUploadedH = bmp.height
                        }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        bitmapDirty = false
                    }
                }

                private fun nextAtlasBatchSeq(): Int {
                    atlasBatchSeq = (atlasBatchSeq + 1) and 0xFFFFFF
                    if (atlasBatchSeq == 0) atlasBatchSeq = 1
                    return atlasBatchSeq
                }

                private fun ensureStampVerifier(batchSize: Int): Boolean {
                    val safeCount = batchSize.coerceIn(1, 16)
                    if (stampFboId != 0 && stampTexId != 0 && stampProgram != null && stampTexW == safeCount) {
                        return true
                    }
                    releaseStampVerifier()
                    val texIds = IntArray(1)
                    val fboIds = IntArray(1)
                    GLES20.glGenTextures(1, texIds, 0)
                    GLES20.glGenFramebuffers(1, fboIds, 0)
                    if (texIds[0] == 0 || fboIds[0] == 0) {
                        if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                        if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    val prevFbo = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D,
                        0,
                        GLES20.GL_RGBA,
                        safeCount,
                        1,
                        0,
                        GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE,
                        null,
                    )
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        texIds[0],
                        0,
                    )
                    val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    val prog = runCatching {
                        GlProgram(VERTEX_SHADER, OES_STAMP_READ_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                        }
                    }.getOrNull()
                    if (prog == null) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    stampFboId = fboIds[0]
                    stampTexId = texIds[0]
                    stampTexW = safeCount
                    stampProgram = prog
                    stampReadBuf = ByteBuffer.allocateDirect(safeCount * 4).order(ByteOrder.nativeOrder())
                    stampReadBytes = ByteArray(safeCount * 4)
                    return true
                }

                private fun releaseStampVerifier() {
                    runCatching { stampProgram?.delete() }
                    stampProgram = null
                    if (stampFboId != 0) {
                        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(stampFboId), 0) }
                        stampFboId = 0
                    }
                    if (stampTexId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(stampTexId), 0) }
                        stampTexId = 0
                    }
                    stampTexW = 0
                    stampReadBuf = null
                    stampReadBytes = ByteArray(0)
                }

                /**
                 * Reads each tile's 4px bottom verification stamp into a persistent `batchSize x 1`
                 * FBO (16–36 bytes total) in a single `glReadPixels` call and checks every tile's
                 * RGB sequence color against [expectedSeq].
                 */
                private fun verifyAllTileStamps(expectedSeq: Int): Boolean {
                    if (expectedSeq <= 0 || !atlasLayout.isTiled || atlasLayout.effectiveStampH <= 0) {
                        return true
                    }
                    val count = atlasLayout.batchSize
                    if (!ensureStampVerifier(count)) return false
                    val prog = stampProgram ?: return false
                    val buf = stampReadBuf ?: return false
                    val prevFbo = IntArray(1)
                    val prevViewport = IntArray(4)
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
                    return try {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stampFboId)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        prog.use()
                        prog.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        prog.setFloatsUniform("uOverlayMatrix", stMatrix)
                        for (i in 0 until count) {
                            GLES20.glViewport(i, 0, 1, 1)
                            prog.setFloatsUniform("uSampleUv", StudioTileAtlas.computeTileStampUv(atlasLayout, i))
                            prog.bindAttributesAndUniforms()
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        }
                        buf.rewind()
                        GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        buf.rewind()
                        buf.get(stampReadBytes)
                        var allMatch = true
                        for (i in 0 until count) {
                            if (!StudioTileAtlas.matchesStampRgba(stampReadBytes, i * 4, expectedSeq, i)) {
                                allMatch = false
                                break
                            }
                        }
                        allMatch
                    } catch (_: Throwable) {
                        false
                    } finally {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                    }
                }

                private fun degradeAtlasToSingleTileOnMain() {
                    val wv = webViewRef.get() ?: return
                    if (released.get() || renderProcessDead.get()) return
                    val latch = CountDownLatch(1)
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            latch.countDown()
                            return@postMainDelayed
                        }
                        runCatching {
                            wv.evaluateJavascript(
                                "window.__piStudioDegradeToSingleTile?window.__piStudioDegradeToSingleTile():'0';",
                            ) { latch.countDown() }
                        }.onFailure { latch.countDown() }
                    }
                    runCatching { latch.await(300, TimeUnit.MILLISECONDS) }
                }

                private fun clearPrefetch() {
                    prefetchedBatchStart = Int.MIN_VALUE
                    prefetchLatch = null
                    prefetchError = null
                    prefetchUnchanged = false
                    prefetchedBatchSeq = 0
                    prefetchedVideoFx = emptyList()
                }

                /**
                 * Depth-1 batch prefetch: after latching the current batch frame we issue the next
                 * batch's JS seek with a fresh monotonic [atlasBatchSeq] while the GL thread draws
                 * the current batch's tiles from the already-latched OES texture. When the next
                 * batch is needed, [awaitAtlasBatchSeq] verifies every tile's in-band stamp pixel
                 * so no stale or partially committed frame can ever be latched.
                 */
                private fun kickBatchPrefetch(nextStart: Int) {
                    if (!atlasLayout.isTiled || atlasBroken || useBitmapAlphaOverlay || staticSinglePaint) return
                    if (released.get() || renderProcessDead.get()) return
                    if (effectiveTotalFrames > 0 && nextStart >= effectiveTotalFrames) return
                    if (prefetchLatch != null) return
                    val wv = webViewRef.get() ?: return
                    val latch = CountDownLatch(1)
                    val err = AtomicReference<Throwable?>(null)
                    val seq = nextAtlasBatchSeq()
                    prefetchedBatchStart = nextStart
                    prefetchLatch = latch
                    prefetchError = err
                    prefetchUnchanged = false
                    prefetchedBatchSeq = seq
                    val arrLit = (0 until atlasLayout.batchSize).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(nextStart + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            err.set(IllegalStateException("released"))
                            latch.countDown()
                            return@postMainDelayed
                        }
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], false, $seq):'0';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                err.set(IllegalStateException("released"))
                                latch.countDown()
                                return@evaluateJavascript
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding(""").orEmpty()
                            val status = directive.statusCode
                            if (status == 0) {
                                err.set(IllegalStateException("Atlas prefetch seek failed: ${cleaned.ifBlank { "0" }}"))
                                latch.countDown()
                                return@evaluateJavascript
                            }
                            prefetchedVideoFx = directive.videoBatchPayload?.split(';') ?: emptyList()
                            if (status == 3) {
                                prefetchUnchanged = true
                                latch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                latch.countDown()
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    err.set(IllegalStateException("released"))
                                    latch.countDown()
                                    return
                                }
                                if (tries >= 1250) {
                                    err.set(IllegalStateException("Atlas prefetch async seek timed out"))
                                    latch.countDown()
                                    return
                                }
                                tries++
                                wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                                    if (doneStr?.contains("1") == true) {
                                        latch.countDown()
                                    } else {
                                        postMainDelayed(8L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(6L) { pollAsync() }
                        }
                    }
                }

                private fun awaitBatchPrefetchOrFallback(batchStart: Int): Boolean {
                    val latch = prefetchLatch
                    if (prefetchedBatchStart != batchStart || latch == null) {
                        val inFlight = prefetchLatch
                        if (inFlight != null) {
                            runCatching { inFlight.await(3, TimeUnit.SECONDS) }
                            clearPrefetch()
                        }
                        return false
                    }
                    val completed = latch.await(6, TimeUnit.SECONDS)
                    val err = prefetchError?.get()
                    val unchanged = prefetchUnchanged
                    val vfx = prefetchedVideoFx
                    val expectedSeq = prefetchedBatchSeq
                    clearPrefetch()
                    if (!completed || err != null) return false
                    batchVideoFx = vfx
                    if (!unchanged) {
                        if (!awaitAtlasBatchSeq(expectedSeq, 1500L)) return false
                    }
                    return true
                }

                /**
                 * Waits for an OES frame whose per-tile bottom verification stamps ALL match
                 * [expectedSeq]. Stale leftover frames from prior batches or partial commits are
                 * rejected deterministically in GPU readback (~16–36 bytes). Staged recovery
                 * nudges HWUI at 120ms and re-applies the stamp + invalidate at 600ms.
                 */
                private fun awaitAtlasBatchSeq(expectedSeq: Int, timeoutMs: Long): Boolean {
                    val startMs = android.os.SystemClock.uptimeMillis()
                    val deadlineMs = startMs + timeoutMs
                    var nudgedInvalidate = false
                    var nudgedForceStamp = false
                    while (!released.get() && !renderProcessDead.get()) {
                        var got = false
                        synchronized(frameLock) {
                            if (frameAvailable.get()) {
                                frameAvailable.set(false)
                                got = true
                            }
                        }
                        if (got) {
                            val latched = runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                            }.isSuccess
                            if (latched && verifyAllTileStamps(expectedSeq)) {
                                hasRenderedOverlayFrame = true
                                return true
                            }
                            if (frameAvailable.get()) continue
                        }
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        val remaining = deadlineMs - nowMs
                        if (remaining <= 0L) return false
                        val elapsed = nowMs - startMs
                        if (!nudgedInvalidate && elapsed >= 120L) {
                            nudgedInvalidate = true
                            postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        } else if (!nudgedForceStamp && elapsed >= 600L) {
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

                private fun waitJsBatch(batchStartFrame: Int, batchCount: Int) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during atlas batch seek")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during atlas batch seek")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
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
                        val forceRepaintLit = if (!hasRenderedOverlayFrame) "true" else "false"
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], $forceRepaintLit, $seq):'1';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding(""").orEmpty()
                            val status = directive.statusCode
                            batchVideoFx = directive.videoBatchPayload?.split(';') ?: emptyList()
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
                                jsLatch.countDown()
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
                                if (tries >= 1250) {
                                    frameError.compareAndSet(
                                        null,
                                        IllegalStateException("Atlas async hf-seek waitUntil() timed out after 5s"),
                                    )
                                    jsLatch.countDown()
                                    return
                                }
                                tries++
                                wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                                    if (doneStr?.contains("1") == true) {
                                        jsLatch.countDown()
                                    } else {
                                        postMainDelayed(8L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(6L) { pollAsync() }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView atlas batch seek failed: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView atlas batch seek timed out after 6s")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after atlas batch seek")
                    }
                    if (!unchangedRef.get()) {
                        if (!awaitAtlasBatchSeq(seq, 1500L)) {
                            throw VideoFrameProcessingException("WebView atlas batch produced no verified frame for seq=$seq")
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
                    if (!useBitmapAlphaOverlay && frameAvailable.getAndSet(false)) {
                        // Drain any stale OES frame on the GL thread BEFORE issuing next seek
                        runCatching { surfaceTexture.updateTexImage() }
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
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            currentVideoFx = directive.videoPayload ?: directive.videoBatchPayload?.substringBefore(';').orEmpty()
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (overlayTexUploadedW > 0 || !useBitmapAlphaOverlay)) {
                                // Overlay DOM/animations did not change since previous frame — zero-cost GPU reuse!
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
                                    val firstUpload = overlayTexUploadedW != renderW || overlayTexUploadedH != renderH
                                    if (firstUpload || useFullBand) {
                                        runCatching { paintWebViewToBitmap(wv, 0, renderH) }
                                        lastVisibleBandTop = 0
                                        lastVisibleBandBottom = renderH
                                    } else {
                                        val dirty = computeDirtyVerticalBand(
                                            prevTop = lastVisibleBandTop,
                                            prevBottom = lastVisibleBandBottom,
                                            currTop = directive.bandTop,
                                            currBottom = directive.bandBottom,
                                            totalHeight = renderH,
                                        )
                                        lastVisibleBandTop = directive.bandTop
                                        lastVisibleBandBottom = directive.bandBottom
                                        if (dirty[1] > dirty[0]) {
                                            runCatching { paintWebViewToBitmap(wv, dirty[0], dirty[1]) }
                                        }
                                    }
                                    hasRenderedOverlayFrame = true
                                    jsLatch.countDown()
                                } else {
                                    // Hardware VirtualDisplay: trigger HWUI draw immediately so the
                                    // newly committed frame reaches SurfaceTexture on the next VSync
                                    // (invalidate BEFORE postVisualStateCallback: 1 VSync per frame).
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
                                    if (tries >= 500) {
                                        frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async hf-seek waitUntil() timed out after 5s at ${targetMs}ms"),
                                        )
                                        jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { doneStr ->
                                        if (doneStr?.contains("1") == true) {
                                            finishRenderTick(useFullBand = true)
                                        } else {
                                            postMainDelayed(4L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(2L) { pollAsync() }
                            }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView frame seek failed at ${targetMs}ms: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView frame seek timed out after 6s at ${targetMs}ms")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after frame seek at ${targetMs}ms")
                    }
                    if (useBitmapAlphaOverlay) {
                        uploadBitmapTo2dTextureIfDirty()
                    } else if (!unchangedRef.get()) {
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                // Wakes immediately (2-15ms) via SurfaceTexture.onFrameAvailable;
                                // 200ms ceiling prevents heavy blur/SVG frames from grabbing stale textures.
                                frameLock.wait(if (!hasRenderedOverlayFrame) 1500 else 200)
                            }
                        }
                        frameAvailable.set(false)
                        runCatching {
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                        }
                        hasRenderedOverlayFrame = true
                    }
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs
                    val atlasActive = atlasLayout.isTiled && !useBitmapAlphaOverlay && !staticSinglePaint && !atlasBroken
                    var frameFxPayload = ""
                    if (atlasActive) {
                        val frameIndex = kotlin.math.round(
                            (presentationTimeUs.toDouble() / 1_000_000.0) * safeFps.toDouble(),
                        ).toInt().coerceAtLeast(0)
                        val batchStart = (frameIndex / atlasLayout.batchSize) * atlasLayout.batchSize
                        try {
                            if (batchStart != loadedBatchStartFrame) {
                                val usedPrefetch = awaitBatchPrefetchOrFallback(batchStart)
                                if (!usedPrefetch) {
                                    waitJsBatch(batchStart, atlasLayout.batchSize)
                                }
                                consecutiveAtlasFailures = 0
                                loadedBatchStartFrame = batchStart
                                kickBatchPrefetch(batchStart + atlasLayout.batchSize)
                            }
                            frameFxPayload = batchVideoFx.getOrNull(frameIndex - batchStart).orEmpty()
                            currentTileBounds = StudioTileAtlas.computeTileUvBounds(
                                atlasLayout,
                                frameIndex - batchStart,
                            )
                        } catch (t: Throwable) {
                            clearPrefetch()
                            loadedBatchStartFrame = Int.MIN_VALUE
                            consecutiveAtlasFailures++
                            if (consecutiveAtlasFailures >= 2 || renderProcessDead.get()) {
                                // Two consecutive batch failures: permanently degrade to true
                                // single-tile mode (hiding tiles 1..N-1 so only tile 0 renders).
                                atlasBroken = true
                                degradeAtlasToSingleTileOnMain()
                            }
                            waitJsFrame(globalMs)
                            lastSeekMs = globalMs
                            frameFxPayload = currentVideoFx
                            currentTileBounds = StudioTileAtlas.computeTileUvBounds(atlasLayout, 0)
                        }
                    } else {
                        currentTileBounds = if (atlasLayout.isTiled) {
                            StudioTileAtlas.computeTileUvBounds(atlasLayout, 0)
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
                        frameFxPayload = currentVideoFx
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

                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
                        program.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
                        program.setFloatsUniform("uOverlayMatrix", stMatrix)
                        program.setFloatsUniform("uTileBounds", currentTileBounds)
                        program.setFloatUniform("uOverlayAlpha", alpha)
                        program.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
                        val vfx = parseVideoFxPayload(frameFxPayload)
                        if (vfx != null) {
                            program.setFloatsUniform("uVidM0", floatArrayOf(vfx[0], vfx[1], vfx[2], vfx[3]))
                            program.setFloatsUniform("uVidM1", floatArrayOf(vfx[4], vfx[5]))
                            program.setFloatsUniform("uVidColor0", floatArrayOf(vfx[6], vfx[7], vfx[8], vfx[9]))
                            program.setFloatsUniform("uVidColor1", floatArrayOf(vfx[10], vfx[11], vfx[12], vfx[13]))
                            program.setFloatsUniform("uVidColor2", floatArrayOf(vfx[14], vfx[15], vfx[16], vfx[17]))
                            program.setFloatsUniform("uVidLocal0", floatArrayOf(vfx[18], vfx[19], vfx[20], vfx[21]))
                            program.setFloatsUniform("uVidLocal1", floatArrayOf(vfx[22], vfx[23]))
                            program.setFloatsUniform("uVidClip", floatArrayOf(vfx[24], vfx[25], vfx[26], vfx[27]))
                            program.setFloatsUniform("uVidClip2", floatArrayOf(vfx[28], 1f / renderW.coerceAtLeast(1), 1f / renderH.coerceAtLeast(1), 0f))
                            program.setFloatsUniform("uVidMisc", floatArrayOf(vfx[29], vfx[30], 1f, 0f))
                            program.setFloatsUniform("uVidBg", floatArrayOf(Color.red(bgColorArgb) / 255f, Color.green(bgColorArgb) / 255f, Color.blue(bgColorArgb) / 255f))
                        } else {
                            program.setFloatsUniform("uVidMisc", floatArrayOf(1f, 0f, 0f, 0f))
                        }
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    releaseStampVerifier()
                    releaseWebViewOnMain()
                    runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
                    runCatching { oesCallbackThread.quitSafely() }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
                    runCatching { program.delete() }
                }
            }
        }
    }

    internal fun computeStaticFadeAlpha(
        ptsMs: Long,
        durationMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long,
    ): Float {
        var alpha = 1f
        if (fadeInMs > 0L && ptsMs < fadeInMs) {
            alpha = min(alpha, (ptsMs.toFloat() / fadeInMs.toFloat()).coerceIn(0f, 1f))
        }
        if (fadeOutMs > 0L && durationMs > 0L && ptsMs > durationMs - fadeOutMs) {
            alpha = min(alpha, ((durationMs - ptsMs).toFloat() / fadeOutMs.toFloat()).coerceIn(0f, 1f))
        }
        return alpha
    }

    /**
     * Native Media3 [OverlayEffect] + [BitmapOverlay] for Tier 1 static HTML overlays
     * (with optional hardware alpha fade-in/out). Uploads the pre-rendered [bitmap] once
     * to GPU with zero custom GLSL and zero live WebView during `Transformer` encoding.
     */
    fun createStaticBitmapOverlayEffect(
        bitmap: Bitmap,
        durationMs: Long,
        fadeInMs: Long = 0L,
        fadeOutMs: Long = 0L,
        timeOffsetMs: Long = 0L,
    ): OverlayEffect {
        val identitySettings = StaticOverlaySettings.Builder().build()
        val hasFade = fadeInMs > 0L || fadeOutMs > 0L
        val overlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                if (!hasFade) return identitySettings
                val ptsMs = timeOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                val alpha = computeStaticFadeAlpha(ptsMs, durationMs, fadeInMs, fadeOutMs)
                return StaticOverlaySettings.Builder()
                    .setAlphaScale(alpha)
                    .build()
            }

            override fun release() {
                super.release()
                runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            }
        }
        return OverlayEffect(ImmutableList.of<TextureOverlay>(overlay))
    }

    internal fun isAlphaBufferTransparent(rgbaBytes: ByteArray): Boolean {
        if (rgbaBytes.size < 4 || rgbaBytes.size % 4 != 0) return false
        var i = 3
        while (i < rgbaBytes.size) {
            if ((rgbaBytes[i].toInt() and 0xFF) > 8) return false
            i += 4
        }
        return true
    }

    internal data class SeekFrameDirective(
        val statusCode: Int,
        val bandTop: Int,
        val bandBottom: Int,
        val videoPayload: String? = null,
        val videoBatchPayload: String? = null,
    )

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val raw = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (raw.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        var videoPayload: String? = null
        var videoBatchPayload: String? = null
        var cleaned = raw
        val vbIdx = cleaned.indexOf("|VB:")
        val vIdx = if (vbIdx >= 0) -1 else cleaned.indexOf("|V:")
        if (vbIdx >= 0) {
            videoBatchPayload = cleaned.substring(vbIdx + 4).ifBlank { null }
            cleaned = cleaned.substring(0, vbIdx)
        } else if (vIdx >= 0) {
            videoPayload = cleaned.substring(vIdx + 3).ifBlank { null }
            cleaned = cleaned.substring(0, vIdx)
        }
        if (!cleaned.contains(':')) {
            val code = cleaned.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, videoPayload, videoBatchPayload)
        }
        val parts = cleaned.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, videoPayload, videoBatchPayload)
    }

    internal fun parseVideoFxPayload(payload: String?): FloatArray? {
        if (payload.isNullOrBlank()) return null
        val parts = payload.split(',')
        if (parts.size < 31) return null
        val out = FloatArray(31)
        for (i in 0 until 31) {
            val v = parts[i].trim().toFloatOrNull() ?: return null
            if (!v.isFinite()) return null
            out[i] = v
        }
        return out
    }

    internal fun computeDirtyVerticalBand(
        prevTop: Int,
        prevBottom: Int,
        currTop: Int,
        currBottom: Int,
        totalHeight: Int,
    ): IntArray {
        val h = totalHeight.coerceAtLeast(1)
        val hasPrev = prevTop >= 0 && prevBottom > prevTop
        val hasCurr = currTop >= 0 && currBottom > currTop
        if (!hasPrev && !hasCurr) return intArrayOf(0, 0)
        val rawTop = when {
            hasPrev && hasCurr -> min(prevTop, currTop)
            hasPrev -> prevTop
            else -> currTop
        }.coerceIn(0, h - 1)
        val rawBottom = when {
            hasPrev && hasCurr -> max(prevBottom, currBottom)
            hasPrev -> prevBottom
            else -> currBottom
        }.coerceIn(rawTop + 1, h)
        val alignedTop = (rawTop and 1.inv()).coerceIn(0, h - 1)
        val alignedBottom = ((rawBottom + 1) and 1.inv()).coerceIn(alignedTop + 1, h)
        return if ((alignedBottom - alignedTop) * 100 >= h * 85) {
            intArrayOf(0, h)
        } else {
            intArrayOf(alignedTop, alignedBottom)
        }
    }

    internal fun shouldUseSoftwareAlphaSurface(
        transparentBackground: Boolean,
        virtualDisplaySupportsAlpha: Boolean? = cachedVirtualDisplayPreservesAlpha,
    ): Boolean = transparentBackground && virtualDisplaySupportsAlpha == false

    internal fun injectDeterministicClockShim(
        html: String,
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        transparentBg: Boolean,
        disableWillChange: Boolean = transparentBg,
        reportDirtyBand: Boolean = disableWillChange,
        videoNaturalJson: String = "",
        atlasTileStampH: Int = 0,
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        val safeStampH = atlasTileStampH.coerceAtLeast(0)
        val htmlH = renderH + safeStampH
        val bgCss = if (transparentBg) "background:transparent!important;background-color:transparent!important;background-image:none!important;" else ""
        val transparentOverlayRules = if (transparentBg) {
            "[data-composition-id]{background:transparent!important;background-color:transparent!important;background-image:none!important;}\nvideo{visibility:hidden!important;background:transparent!important;}\n"
        } else {
            ""
        }
        // In Android WebView LAYER_TYPE_SOFTWARE, Chromium's cc::SoftwareRenderer mis-scales layers
        // promoted by `will-change: transform/opacity` (squishing animated subtitles horizontally to ~64%).
        // Neutralizing `will-change` (a pure GPU compositor hint) restores 100% exact geometry everywhere,
        // including official registry templates that ship with `will-change: transform`.
        val willChangeRule = if (disableWillChange) {
            "*,*::before,*::after{will-change:auto!important;}\n"
        } else {
            ""
        }
        val hasScale = abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002
        // When tiled with a bottom stamp strip, promote body as the containing block for
        // `position:fixed` descendants so `bottom:0` anchors at renderH instead of renderH+stampH.
        val bodyTransformCss = when {
            hasScale && safeStampH > 0 -> "transform-origin:0 0!important;transform:translateZ(0) scale($sx,$sy)!important;"
            hasScale -> "transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            safeStampH > 0 -> "transform:translateZ(0)!important;"
            else -> ""
        }
        val transparentBgFlag = if (transparentBg) "true" else "false"
        val reportDirtyBandFlag = if (reportDirtyBand) "true" else "false"
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0!important;padding:0!important;width:${renderW}px!important;height:${htmlH}px!important;overflow:hidden!important;$bgCss}
body{margin:0!important;padding:0!important;width:${authoredW}px!important;height:${authoredH}px!important;overflow:hidden!important;$bgCss$bodyTransformCss}
${willChangeRule}${transparentOverlayRules}.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
<script data-pi-studio-shim="1">
(function(){
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piRenderW = $renderW;
  var __piRenderH = $renderH;
  var __piVideoNatural = ${if (videoNaturalJson.isBlank()) "{}" else videoNaturalJson};
  var __piStampH = $safeStampH;
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piDomObserver = null;
  var __piSilencingMedia = false;
  window.__piStudioTimeMs = 0;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__hf = window.__hf || { buildReady: {} };
  if (!window.__hf.buildReady) window.__hf.buildReady = {};
  (function initHyperframesApi(){
    var measureCtx = null;
    function getMeasureCtx(){
      if (!measureCtx) {
        try {
          var c = document.createElement('canvas');
          measureCtx = c.getContext('2d');
        } catch(e){}
      }
      return measureCtx;
    }
    function measureTextWidth(text, font){
      var ctx = getMeasureCtx();
      if (!ctx) return String(text || '').length * 16;
      ctx.font = font;
      return ctx.measureText(String(text || '')).width;
    }
    var hfApi = window.__hyperframes || {};
    var __piFrameSources = [];
    if (typeof hfApi.getVariables !== 'function') {
      hfApi.getVariables = function(){
        var src = window.__hfVariables || window.__hyperframesVars;
        return (src && typeof src === 'object') ? Object.assign({}, src) : {};
      };
    }
    if (typeof hfApi.registerFrameSource !== 'function') {
      hfApi.registerFrameSource = function(source){
        if (!source || typeof source.seek !== 'function') return function(){};
        __piFrameSources.push(source);
        return function(){
          var idx = __piFrameSources.indexOf(source);
          if (idx >= 0) __piFrameSources.splice(idx, 1);
          try { if (typeof source.dispose === 'function') source.dispose(); } catch(e){}
        };
      };
    }
    window.__hfHasFrameSources = function(){ return __piFrameSources.length > 0; };
    window.__piGetFrameSources = function(){ return __piFrameSources; };
    if (typeof hfApi.fitTextFontSize !== 'function') {
      hfApi.fitTextFontSize = function(text, opts){
        opts = opts || {};
        var family = opts.fontFamily || 'sans-serif';
        var weight = opts.fontWeight != null ? opts.fontWeight : 700;
        var maxWidth = Number(opts.maxWidth) || 900;
        var baseSize = Number(opts.baseFontSize || opts.baseSize || opts.maxSize) || 78;
        var minSize = Number(opts.minFontSize || opts.minSize) || 24;
        var step = Math.max(1, Number(opts.step) || 2);
        var chosen = minSize;
        var measured = 0;
        for (var sz = baseSize; sz >= minSize; sz -= step) {
          var w = measureTextWidth(text, weight + ' ' + sz + 'px ' + family);
          chosen = sz;
          measured = w;
          if (w <= maxWidth) break;
        }
        return { fontSize: chosen, width: measured };
      };
    }
    if (!hfApi.pretext) {
      hfApi.pretext = { measureWidth: measureTextWidth };
    }
    window.__hyperframes = hfApi;
  })();
  var __piDecodedImgs = (typeof WeakSet === 'function') ? new WeakSet() : null;
  var __piDecodedSrc = (typeof WeakMap === 'function') ? new WeakMap() : null;
  var __piNudgeTick = 0;
  function __piBounded(p, ms){
    return Promise.race([
      Promise.resolve(p).catch(function(){}),
      new Promise(function(resolve){ setTimeout(resolve, ms); })
    ]);
  }
  function __piDecodeImg(im, ms, force){
    if (!im) return null;
    var srcKey = '';
    try { srcKey = im.currentSrc || im.src || ''; } catch(_){}
    var alreadyDecoded = __piDecodedImgs && __piDecodedImgs.has(im);
    if (alreadyDecoded) {
      var prevSrc = __piDecodedSrc ? __piDecodedSrc.get(im) : srcKey;
      if (prevSrc === srcKey && im.complete && im.naturalWidth > 0) return null;
      if (!force && prevSrc === srcKey) return null;
    }
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    if (__piDecodedImgs) p.then(function(){ try { if (im.complete && im.naturalWidth > 0) { __piDecodedImgs.add(im); if (__piDecodedSrc) __piDecodedSrc.set(im, im.currentSrc || im.src || ''); } } catch(_){} });
    return p;
  }
  window.__piSetTileStamp = function(cssColor){
    if (__piStampH <= 0 || !cssColor) return;
    try {
      var el = document.getElementById('__pi_tile_stamp');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_tile_stamp';
        el.style.cssText = 'position:fixed;left:0;top:' + __piRenderH + 'px;width:${StudioTileAtlas.STAMP_WIDTH_PX}px;height:' + __piStampH + 'px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.backgroundColor = cssColor;
    } catch(_){}
  };
  window.__piStudioNudgeCompositor = function(){
    try {
      var el = document.getElementById('__pi_viz_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };
  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady) return;
    var tasks = [];
    try {
      if (document.fonts) {
        var fontLoads = [];
        if (typeof document.fonts.forEach === 'function') {
          document.fonts.forEach(function(face){
            try {
              if (face && face.status !== 'loaded' && typeof face.load === 'function') {
                fontLoads.push(__piBounded(face.load(), 6000));
              }
            } catch(e){}
          });
        }
        tasks.push(Promise.all(fontLoads).then(function(){
          return document.fonts.ready ? __piBounded(document.fonts.ready, 6000) : undefined;
        }));
      }
    } catch(e){}
    try {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        var dp = __piDecodeImg(imgs[i], 6000);
        if (dp) tasks.push(dp);
      }
    } catch(e){}
    try {
      if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady === 'object') {
        var bkeys = Object.keys(window.__hf.buildReady);
        for (var j = 0; j < bkeys.length; j++) {
          var bp = window.__hf.buildReady[bkeys[j]];
          if (bp && typeof bp.then === 'function') tasks.push(__piBounded(bp, 8000));
        }
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fi = 0; fi < fsrcs.length; fi++) {
        if (fsrcs[fi] && fsrcs[fi].ready && typeof fsrcs[fi].ready.then === 'function') {
          tasks.push(__piBounded(fsrcs[fi].ready, 8000));
        }
      }
    } catch(e){}
    Promise.all(tasks).catch(function(){}).then(function(){
      window.__renderReady = true;
      window.__piStudioAssetsReady = true;
    });
  };
  function parseSec(raw){
    if (raw == null) return null;
    var s = String(raw).trim().toLowerCase();
    if (!s) return null;
    if (s.endsWith('ms')) { var mv = parseFloat(s.slice(0, -2)); return isNaN(mv) ? null : mv / 1000.0; }
    if (s.endsWith('s')) { var sv = parseFloat(s.slice(0, -1)); return isNaN(sv) ? null : sv; }
    var v = parseFloat(s);
    return isNaN(v) ? null : v;
  }
  var __piTimedNodesCache = null;
  var __piTimedNodesDirty = true;
  function syncTimedClips(sec){
    var sig = '';
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var nodes = __piTimedNodesCache;
      if (!nodes || __piTimedNodesDirty) {
        nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration]');
        __piTimedNodesCache = nodes;
        __piTimedNodesDirty = false;
      }
      if (!nodes || nodes.length === 0) return '';
      var root = document.querySelector('[data-composition-id]');
      var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
      var activeCount = 0;
      var entries = [];
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el === root || el.hasAttribute('data-composition-id')) continue;
        var startSec = parseSec(el.getAttribute('data-start'));
        if (startSec === null) startSec = 0;
        var durSec = parseSec(el.getAttribute('data-duration'));
        var endSec = parseSec(el.getAttribute('data-end'));
        if (endSec === null && durSec !== null) endSec = startSec + durSec;
        var active = (sec >= startSec - 0.0005) && (endSec === null || sec < endSec - 0.0005);
        if (active) activeCount++;
        entries.push({ el: el, startSec: startSec, endSec: endSec, active: active });
      }
      if (activeCount === 0 && entries.length > 0 && totalDur !== null && sec >= totalDur - 0.05) {
        for (var j = 0; j < entries.length; j++) {
          var e = entries[j];
          if (e.endSec !== null && Math.abs(e.endSec - totalDur) < 0.05) {
            e.active = true;
          }
        }
      }
      for (var k = 0; k < entries.length; k++) {
        var item = entries[k];
        sig += item.active ? '1' : '0';
        var isHidden = item.el.classList.contains('pi-hf-clip-hidden');
        if (item.active && isHidden) {
          item.el.classList.remove('pi-hf-clip-hidden');
        } else if (!item.active && !isHidden) {
          item.el.classList.add('pi-hf-clip-hidden');
        }
      }
    } catch(e){}
    return sig;
  }
  function isVideoOnlyNode(el, depth){
    if (!__piTransparentBg || !el || el.nodeType !== 1) return false;
    var tag = el.tagName;
    if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') return true;
    if (el === document.documentElement || el === document.body) return false;
    if ((depth || 0) > 6) return false;
    try {
      if (!el.querySelector || !el.querySelector('video,audio')) return false;
      var cs = window.getComputedStyle(el);
      if (cs) {
        var bg = cs.backgroundColor;
        if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return false;
        if (cs.backgroundImage && cs.backgroundImage !== 'none') return false;
        if (cs.boxShadow && cs.boxShadow !== 'none') return false;
        if (parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderRightWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0) return false;
        if (cs.outlineStyle && cs.outlineStyle !== 'none' && parseFloat(cs.outlineWidth) > 0) return false;
        var bef = window.getComputedStyle(el, '::before');
        var aft = window.getComputedStyle(el, '::after');
        if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) return false;
      }
      var hasMediaChild = false;
      for (var c = el.firstChild; c; c = c.nextSibling) {
        if (c.nodeType === 3) {
          if (c.nodeValue && c.nodeValue.trim().length > 0) return false;
        } else if (c.nodeType === 1) {
          var ct = c.tagName;
          if (ct === 'SCRIPT' || ct === 'STYLE' || ct === 'META' || ct === 'LINK') continue;
          if (!isVideoOnlyNode(c, (depth || 0) + 1)) return false;
          hasMediaChild = true;
        }
      }
      return hasMediaChild;
    } catch(_) {
      return false;
    }
  }
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.type === 'attributes') {
        if (rec.target && rec.target.id === '__pi_tile_stamp') continue;
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
        if (rec.target && isVideoOnlyNode(rec.target, 0)) continue;
        effectiveChanges++;
      } else if (rec.type === 'characterData') {
        if (rec.target && rec.target.nodeValue === rec.oldValue) continue;
        effectiveChanges++;
      } else {
        var added = rec.addedNodes;
        var removed = rec.removedNodes;
        if ((!added || added.length === 0) && (!removed || removed.length === 0)) continue;
        if (added && added.length === 1 && (!removed || removed.length === 0) && added[0] && added[0].id === '__pi_tile_stamp') continue;
        effectiveChanges++;
        __piTimedNodesDirty = true;
        if (added && added.length > 0 && !hasNewMedia) {
          for (var j = 0; j < added.length; j++) {
            var nd = added[j];
            if (nd && nd.nodeType === 1) {
              if (nd.tagName === 'VIDEO' || nd.tagName === 'AUDIO' || (nd.querySelector && nd.querySelector('video,audio'))) {
                hasNewMedia = true;
                break;
              }
            }
          }
        }
      }
    }
    if (effectiveChanges > 0) __piDomRev += effectiveChanges;
    if (hasNewMedia) silenceDomMedia();
  }
  function computeVisibleVerticalBand(){
    try {
      if (document.querySelector('svg filter')) return '0:' + __piRenderH;
      var els = document.querySelectorAll('body *');
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var tag = el.tagName;
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'META' || tag === 'LINK' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') continue;
        var cs = window.getComputedStyle(el);
        if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
        var op = parseFloat(cs.opacity);
        if (!isNaN(op) && op <= 0.002) continue;
        if (cs.backdropFilter && cs.backdropFilter !== 'none') return '0:' + __piRenderH;
        if (cs.filter && cs.filter !== 'none') return '0:' + __piRenderH;
        var hasPaint = (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS');
        if (!hasPaint) {
          var bg = cs.backgroundColor;
          if ((bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none') || (cs.boxShadow && cs.boxShadow !== 'none') || parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) {
            hasPaint = true;
          } else {
            var bef = window.getComputedStyle(el, '::before');
            var aft = window.getComputedStyle(el, '::after');
            if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) {
              hasPaint = true;
            }
          }
          if (!hasPaint) {
            for (var c = el.firstChild; c; c = c.nextSibling) {
              if (c.nodeType === 3 && c.nodeValue && c.nodeValue.trim().length > 0) { hasPaint = true; break; }
            }
          }
        }
        if (!hasPaint) continue;
        var r = el.getBoundingClientRect();
        if (r.width <= 0 && r.height <= 0) continue;
        if (r.top < minY) minY = r.top;
        if (r.bottom > maxY) maxY = r.bottom;
      }
      if (maxY <= minY) return '-1:-1';
      var pad = 64;
      var top = Math.max(0, Math.floor(minY - pad));
      var bot = Math.min(__piRenderH, Math.ceil(maxY + pad));
      return top + ':' + bot;
    } catch(e) {
      return '0:' + __piRenderH;
    }
  }
  function computeVisualFrameSig(clipSig){
    try {
      // Never skip when imperative pixel buffers, SMIL/Lottie/Anime, or registered frame sources are present
      if (document.querySelector('canvas, animate, animateTransform, animateMotion')) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      var parts = [clipSig, String(__piDomRev)];
      if (document.getAnimations) {
        var anims = document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          var tgt = a.effect && a.effect.target;
          if (tgt && isVideoOnlyNode(tgt, 0)) continue;
          var ct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
          var prog = (ct && ct.progress != null && !isNaN(ct.progress)) ? Math.round(ct.progress * 100000) : 'n';
          var iter = (ct && ct.currentIteration != null && !isNaN(ct.currentIteration)) ? ct.currentIteration : 'n';
          parts.push(prog + ':' + iter);
        }
      }
      return parts.join('|');
    } catch(e) {
      return null;
    }
  }
  function __piVidNum(s){ var v = parseFloat(s); return isFinite(v) ? v : 0; }
  function __piVidColorMatrix(filterStr){
    var m = [1,0,0,0, 0,1,0,0, 0,0,1,0];
    var blur = 0;
    if (!filterStr || filterStr === 'none') return { m: m, blur: 0 };
    function mul(a, b) {
      var out = new Array(12);
      for (var r = 0; r < 3; r++) {
        for (var c = 0; c < 4; c++) {
          var v = 0;
          for (var k = 0; k < 3; k++) v += a[r*4+k] * b[k*4+c];
          if (c === 3) v += a[r*4+3];
          out[r*4+c] = v;
        }
      }
      return out;
    }
    var re = /([a-z-]+)\s*\(([^)]*)\)/gi, mm;
    while ((mm = re.exec(filterStr)) !== null) {
      var fn = mm[1].toLowerCase();
      var args = mm[2].trim().split(/\s+/);
      var raw = args.length ? args[0] : '';
      var pct = raw.indexOf('%') >= 0;
      var v = parseFloat(raw);
      if (!isFinite(v)) continue;
      if (pct) v = v / 100.0;
      var f = null;
      if (fn === 'brightness') { f = [v,0,0,0, 0,v,0,0, 0,0,v,0]; }
      else if (fn === 'contrast') { var c = v; f = [c,0,0,0.5*(1-c), 0,c,0,0.5*(1-c), 0,0,c,0.5*(1-c)]; }
      else if (fn === 'saturate') { var s2 = v; f = [0.213+0.787*s2, 0.715-0.715*s2, 0.072-0.072*s2, 0, 0.213-0.213*s2, 0.715+0.285*s2, 0.072-0.072*s2, 0, 0.213-0.213*s2, 0.715-0.715*s2, 0.072+0.928*s2, 0]; }
      else if (fn === 'grayscale') { var a1 = 1 - v; f = [0.2126+0.7874*a1, 0.7152-0.7152*a1, 0.0722-0.0722*a1, 0, 0.2126-0.2126*a1, 0.7152+0.2848*a1, 0.0722-0.0722*a1, 0, 0.2126-0.2126*a1, 0.7152-0.7152*a1, 0.0722+0.9278*a1, 0]; }
      else if (fn === 'sepia') { var a2 = 1 - v; f = [0.393+0.607*a2, 0.769-0.769*a2, 0.189-0.189*a2, 0, 0.349-0.349*a2, 0.686+0.314*a2, 0.168-0.168*a2, 0, 0.272-0.272*a2, 0.534-0.534*a2, 0.131+0.869*a2, 0]; }
      else if (fn === 'hue-rotate') {
        var deg = v;
        if (raw.indexOf('rad') >= 0) deg = v * 180 / Math.PI;
        else if (raw.indexOf('turn') >= 0) deg = v * 360;
        else if (raw.indexOf('grad') >= 0) deg = v * 0.9;
        var rad = deg * Math.PI / 180.0, cs = Math.cos(rad), sn = Math.sin(rad);
        f = [0.213+cs*0.787-sn*0.213, 0.715-cs*0.715-sn*0.715, 0.072-cs*0.072+sn*0.928, 0,
             0.213-cs*0.213+sn*0.143, 0.715+cs*0.285+sn*0.140, 0.072-cs*0.072-sn*0.283, 0,
             0.213-cs*0.213-sn*0.787, 0.715-cs*0.715+sn*0.715, 0.072+cs*0.928+sn*0.072, 0];
      }
      else if (fn === 'invert') { var iv = v; var sl = 1 - 2*iv; f = [sl,0,0,iv, 0,sl,0,iv, 0,0,sl,iv]; }
      else if (fn === 'blur') { blur += v; continue; }
      else { continue; }
      m = mul(f, m);
    }
    return { m: m, blur: blur };
  }
  function __piVidMul(a, b) {
    var out = new Array(12);
    for (var r = 0; r < 3; r++) {
      for (var c = 0; c < 4; c++) {
        var v = 0;
        for (var k = 0; k < 3; k++) v += a[r*4+k] * b[k*4+c];
        if (c === 3) v += a[r*4+3];
        out[r*4+c] = v;
      }
    }
    return out;
  }
  function __piVideoFxPayload(){
    try {
      var vids = document.querySelectorAll('video');
      if (!vids || vids.length === 0) return '';
      var active = null;
      for (var i = 0; i < vids.length; i++) {
        var vv = vids[i];
        if (vv.classList && vv.classList.contains('pi-hf-clip-hidden')) continue;
        active = vv; break;
      }
      if (!active) return '';
      var canvasW = (typeof __piRenderW === 'number' && __piRenderW > 0) ? __piRenderW : (window.innerWidth || 720);
      var canvasH = (typeof __piRenderH === 'number' && __piRenderH > 0) ? __piRenderH : (window.innerHeight || 1280);
      var chain = [];
      var el = active;
      while (el) { chain.unshift(el); el = el.parentElement; }
      var M = new DOMMatrix();
      var opacity = 1.0;
      var cmTotal = [1,0,0,0, 0,1,0,0, 0,0,1,0];
      var blurTotal = 0;
      var clipStr = 'none';
      var clipM = null, clipBoxW = 0, clipBoxH = 0;
      var prevEl = null;
      var prevOffsetParent = null;
      var prevOffX = 0, prevOffY = 0;
      for (var k = 0; k < chain.length; k++) {
        var e = chain[k];
        var cs = window.getComputedStyle(e);
        var ox = 0, oy = 0;
        var curOp = e.offsetParent || null;
        var curOx = e.offsetLeft || 0, curOy = e.offsetTop || 0;
        if (e !== document.documentElement) {
          if (curOp === prevEl) {
            ox = curOx;
            oy = curOy;
          } else if (curOp === prevOffsetParent) {
            ox = curOx - prevOffX;
            oy = curOy - prevOffY;
          } else {
            ox = curOx;
            oy = curOy;
          }
        }
        prevEl = e;
        prevOffsetParent = curOp;
        prevOffX = curOx;
        prevOffY = curOy;
        var local = new DOMMatrix();
        local = local.translate(ox, oy);
        var t = cs.transform;
        if (t && t !== 'none') {
          var tm = null;
          try { tm = new DOMMatrix(t); } catch(_) {}
          if (tm) {
            var to = (cs.transformOrigin || '0px 0px').split(/\s+/);
            var tox = __piVidNum(to[0]);
            var toy = to.length > 1 ? __piVidNum(to[1]) : tox;
            local = local.translate(tox, toy).multiply(tm).translate(-tox, -toy);
          }
        }
        M = M.multiply(local);
        // CSS filter on the video or any ancestor wrapper (outer filter applies after inner).
        try {
          var eflt = cs.filter || 'none';
          if (eflt && eflt !== 'none') {
            var ecm = __piVidColorMatrix(eflt);
            cmTotal = __piVidMul(cmTotal, ecm.m);
            blurTotal += (ecm.blur || 0);
          }
        } catch(_){}
        // clip-path on the video or the nearest clipped ancestor wrapper.
        try {
          var ecp = cs.clipPath || 'none';
          if (ecp && ecp !== 'none') {
            clipStr = ecp;
            clipM = new DOMMatrix([M.a, M.b, M.c, M.d, M.e, M.f]);
            clipBoxW = e.offsetWidth || canvasW;
            clipBoxH = e.offsetHeight || canvasH;
          }
        } catch(_){}
        var op = parseFloat(cs.opacity);
        if (isFinite(op)) opacity *= Math.max(0, Math.min(1, op));
      }
      var boxW = active.offsetWidth || canvasW;
      var boxH = active.offsetHeight || canvasH;
      var nat = null;
      if (window.__piVideoNatural && active.id && window.__piVideoNatural[active.id]) nat = window.__piVideoNatural[active.id];
      var nw = (nat && nat[0] > 0) ? nat[0] : canvasW;
      var nh = (nat && nat[1] > 0) ? nat[1] : canvasH;
      var acs = window.getComputedStyle(active);
      var fit = ((acs.objectFit || 'fill') + '').toLowerCase();
      var pos = ((acs.objectPosition || '50% 50%') + '').split(/\s+/);
      function posFrac(p){ if (!p) return 0.5; if (p.indexOf('%') >= 0) return parseFloat(p)/100; var pv = parseFloat(p); return isFinite(pv) ? pv : 0.5; }
      var px0 = posFrac(pos[0]); var py0 = posFrac(pos[1]);
      var fitS = Math.min(canvasW / nw, canvasH / nh);
      var fw = nw * fitS, fh = nh * fitS;
      var fOffX = (canvasW - fw) / 2, fOffY = (canvasH - fh) / 2;
      var Minv = M.inverse();
      var total;
      if (fit === 'cover' || fit === 'contain' || fit === 'scale-down' || fit === 'none') {
        var s = 1;
        if (fit !== 'none') {
          s = (fit === 'cover') ? Math.max(boxW / nw, boxH / nh) : Math.min(boxW / nw, boxH / nh);
          if (fit === 'scale-down') s = Math.min(1, s);
        }
        var dw = nw * s, dh = nh * s;
        var ox2 = (boxW - dw) * px0, oy2 = (boxH - dh) * py0;
        var kk = fitS / s;
        var localToBase = new DOMMatrix([kk, 0, 0, kk, fOffX - kk * ox2, fOffY - kk * oy2]);
        total = localToBase.multiply(Minv);
      } else {
        var kx = (nw / boxW) * fitS, ky = (nh / boxH) * fitS;
        var localToBaseFill = new DOMMatrix([kx, 0, 0, ky, fOffX, fOffY]);
        total = localToBaseFill.multiply(Minv);
      }
      var A = total.a;
      var C = total.c * canvasH / canvasW;
      var E = total.e / canvasW;
      var B = total.b * canvasW / canvasH;
      var D = total.d;
      var F = total.f / canvasH;
      // Clip-path is evaluated in the clipped element's border-box normalized coords.
      var clipInv = clipM ? clipM.inverse() : Minv;
      var cbW = clipM ? clipBoxW : boxW;
      var cbH = clipM ? clipBoxH : boxH;
      var La = clipInv.a * canvasW / cbW;
      var Lc = clipInv.c * canvasH / cbW;
      var Le = clipInv.e / cbW;
      var Lb = clipInv.b * canvasW / cbH;
      var Ld = clipInv.d * canvasH / cbH;
      var Lf = clipInv.f / cbH;
      var clipType = 0, p0 = 0, p1 = 0, p2 = 0, p3 = 0;
      var cp = clipStr;
      if (cp && cp !== 'none') {
        function cpLen(s, base) {
          if (!s) return 0;
          if (s.indexOf('%') >= 0) return parseFloat(s) / 100.0;
          var pv = parseFloat(s); return isFinite(pv) ? pv / base : 0;
        }
        var mi = /^inset\(([^)]*)\)/i.exec(cp);
        if (mi) {
          var iv = mi[1].replace(/round[^)]*/i, '').trim().split(/\s+/);
          var t1 = cpLen(iv[0], cbH), r1 = cpLen(iv[1] || iv[0], cbW), b1 = cpLen(iv[2] || iv[0], cbH), l1 = cpLen(iv[3] || iv[1] || iv[0], cbW);
          clipType = 1; p0 = l1; p1 = t1; p2 = 1 - r1; p3 = 1 - b1;
        } else {
          var mc = /^circle\(([^)]*)\)/i.exec(cp);
          var me = /^ellipse\(([^)]*)\)/i.exec(cp);
          if (mc) {
            var cv = mc[1].trim();
            var atParts = cv.split(/\s+at\s+/i);
            var refDiag = Math.sqrt((cbW * cbW + cbH * cbH) * 0.5) || Math.min(cbW, cbH);
            var rr = cpLen((atParts[0] || '50%').trim(), refDiag);
            var cxy = (atParts[1] || '50% 50%').trim().split(/\s+/);
            var cx = cpLen(cxy[0], cbW), cy = cpLen(cxy[1] || '50%', cbH);
            clipType = 2; p0 = cx; p1 = cy; p2 = rr * refDiag / cbW; p3 = rr * refDiag / cbH;
          } else if (me) {
            var ev = me[1].trim();
            var eParts = ev.split(/\s+at\s+/i);
            var rr2 = (eParts[0] || '50% 50%').trim().split(/\s+/);
            var cxy2 = (eParts[1] || '50% 50%').trim().split(/\s+/);
            clipType = 2; p0 = cpLen(cxy2[0], cbW); p1 = cpLen(cxy2[1] || '50%', cbH);
            p2 = cpLen(rr2[0] || '50%', cbW); p3 = cpLen(rr2[1] || rr2[0] || '50%', cbH);
          }
        }
      }
      var cm = { m: cmTotal, blur: blurTotal };
      // No real visual effect (identity mapping, identity color matrix, no blur/clip, opacity 1):
      // return an empty payload so the native shader takes its fast default path.
      var mIdentity = Math.abs(A - 1) < 1e-4 && Math.abs(B) < 1e-4 && Math.abs(C) < 1e-4 &&
        Math.abs(D - 1) < 1e-4 && Math.abs(E) < 1e-4 && Math.abs(F) < 1e-4;
      var cIdentity = true;
      for (var ci2 = 0; ci2 < 12; ci2++) {
        var wantC = ((ci2 % 5) === 0) ? 1 : 0;
        if (Math.abs(cm.m[ci2] - wantC) > 1e-4) { cIdentity = false; break; }
      }
      if (mIdentity && cIdentity && (cm.blur || 0) <= 0.001 && clipType === 0 && opacity >= 0.999) return '';
      var parts = [A, B, C, D, E, F];
      for (var ci = 0; ci < 12; ci++) parts.push(cm.m[ci]);
      parts.push(La, Lb, Lc, Ld, Le, Lf);
      parts.push(clipType, p0, p1, p2, p3);
      parts.push(opacity);
      parts.push(cm.blur || 0);
      var out = [];
      for (var pi = 0; pi < parts.length; pi++) {
        var pv2 = parts[pi];
        if (!isFinite(pv2)) pv2 = 0;
        out.push((Math.round(pv2 * 100000) / 100000).toString());
      }
      return out.join(',');
    } catch(e) { return ''; }
  }
  function __piAppendVideoFx(sig){
    try { var p = __piVideoFxPayload(); return p ? (sig + '|V:' + p) : sig; } catch(e) { return sig; }
  }
  window.__piStudioSeek = function(ms, forceRepaint){
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    var pendingPromises = [];
    var clipSig = syncTimedClips(sec);
    // CRITICAL: If a timed clip/badge/stamp just became visible (display:none -> visible),
    // flush layout BEFORE document.getAnimations() so Blink instantiates its CSS animations
    // immediately instead of leaving them un-seeked at keyframe 0% (opacity: 0) on cold stills!
    if (clipSig !== __piLastClipSig) {
      try { if (document.body) void document.body.offsetHeight; } catch(e){}
    }
    if (clipSig !== __piLastClipSig || !__piPaintedOnce || forceRepaint) {
      try {
        var vImgs = document.querySelectorAll('img');
        for (var vi = 0; vi < vImgs.length; vi++) {
          if (vImgs[vi].closest && vImgs[vi].closest('.pi-hf-clip-hidden')) continue;
          var vdp = __piDecodeImg(vImgs[vi], 4000, Boolean(forceRepaint));
          if (vdp) pendingPromises.push(vdp);
        }
      } catch(e){}
    }
    try {
      if (window.gsap && window.gsap.globalTimeline) {
        window.gsap.globalTimeline.pause();
        window.gsap.globalTimeline.time(sec, false);
      }
    } catch(e){}
    try {
      if (document.getAnimations) {
        var anims = document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          try {
            var a = anims[i];
            var localMs = ms;
            var tgt = a.effect && a.effect.target;
            if (tgt && tgt.closest) {
              var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration]');
              if (clipEl && !clipEl.hasAttribute('data-composition-id')) {
                var cs = parseSec(clipEl.getAttribute('data-start'));
                if (cs !== null && cs > 0) localMs = Math.max(0, ms - cs * 1000.0);
              }
            }
            a.pause();
            a.currentTime = localMs;
          } catch(e){}
        }
      }
    } catch(e){}
    try {
      var lotties = [];
      if (Array.isArray(window.__hfLottie)) lotties = lotties.concat(window.__hfLottie);
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function') {
        var reg = window.lottie.getRegisteredAnimations();
        if (Array.isArray(reg)) {
          for (var rli = 0; rli < reg.length; rli++) {
            if (lotties.indexOf(reg[rli]) < 0) lotties.push(reg[rli]);
          }
        }
      }
      for (var li = 0; li < lotties.length; li++) {
        var lp = lotties[li];
        if (!lp) continue;
        if (typeof lp.goToAndStop === 'function') {
          lp.goToAndStop(ms, false);
        } else if (typeof lp.setFrame === 'function') {
          var total = Number(lp.totalFrames || 0);
          var dur = Number(lp.duration || 0);
          if (total > 0 && dur > 0) {
            var frac = lp.loop ? ((sec % dur) / dur) : Math.min(1, Math.max(0, sec / dur));
            lp.setFrame(frac * (total - 1));
          }
        }
      }
    } catch(e){}
    try {
      var animes = [];
      if (Array.isArray(window.__hfAnime)) animes = animes.concat(window.__hfAnime);
      if (window.anime && Array.isArray(window.anime.running)) {
        for (var rai = 0; rai < window.anime.running.length; rai++) {
          if (animes.indexOf(window.anime.running[rai]) < 0) animes.push(window.anime.running[rai]);
        }
      }
      for (var ai = 0; ai < animes.length; ai++) {
        var an = animes[ai];
        if (an && typeof an.seek === 'function') an.seek(ms);
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fsi = 0; fsi < fsrcs.length; fsi++) {
        var pfs = fsrcs[fsi].seek(sec);
        if (pfs && typeof pfs.then === 'function') pendingPromises.push(pfs);
      }
    } catch(e){}
    try {
      if (window.__timelines && typeof window.__timelines === 'object') {
        var keys = Object.keys(window.__timelines);
        for (var k = 0; k < keys.length; k++) {
          var tl = window.__timelines[keys[k]];
          if (tl && typeof tl.pause === 'function' && typeof tl.time === 'function') {
            tl.pause(); tl.time(sec, false);
          }
        }
      }
    } catch(e){}
    try {
      window.dispatchEvent(new CustomEvent('hf-seek', {
        detail: {
          time: sec,
          ms: ms,
          waitUntil: function(p) {
            if (p && typeof p.then === 'function') pendingPromises.push(p);
          }
        }
      }));
    } catch(e){}
    try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
    try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
    try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
    try { if (window.__hyperframes && typeof window.__hyperframes.seek === 'function') window.__hyperframes.seek(ms); } catch(e){}
    try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
    try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
    try {
      if (document.fonts && document.fonts.status === 'loading' && document.fonts.ready) {
        pendingPromises.push(document.fonts.ready);
      }
    } catch(e){}
    if (pendingPromises.length > 0) {
      __piPaintedOnce = true;
      __piLastClipSig = clipSig;
      __piLastVisualSig = null;
      window.__piStudioSeekPending = pendingPromises.length;
      Promise.all(pendingPromises.map(function(p){ return Promise.resolve(p).catch(function(){}); })).then(function(){
        window.__piStudioSeekPending = 0;
      });
      return __piAppendVideoFx('2');
    }
    window.__piStudioSeekPending = 0;
    var visualSig = computeVisualFrameSig(clipSig);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return __piAppendVideoFx('3');
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    try { if (document.body) void document.body.offsetHeight; } catch(e){}
    if (__piReportDirtyBand) {
      return __piAppendVideoFx('1:' + computeVisibleVerticalBand());
    }
    return __piAppendVideoFx('1');
  };
  function transparentizeVideoAncestors(){
    if (!__piTransparentBg) return;
    try {
      var videos = document.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var cur = videos[i].parentElement;
        while (cur && cur !== document.documentElement) {
          if (cur.getAttribute && cur.getAttribute('data-keep-bg') !== 'true') {
            if (cur.style.getPropertyValue('background-color') !== 'transparent') {
              cur.style.setProperty('background', 'transparent', 'important');
              cur.style.setProperty('background-color', 'transparent', 'important');
              cur.style.setProperty('background-image', 'none', 'important');
            }
          }
          cur = cur.parentElement;
        }
      }
    } catch(e){}
  }
  function silenceDomMedia(){
    if (__piSilencingMedia) return;
    __piSilencingMedia = true;
    try {
      var mediaEls = document.querySelectorAll('video,audio');
      for (var i = 0; i < mediaEls.length; i++) {
        var me = mediaEls[i];
        me.muted = true;
        try { me.volume = 0; } catch(e){}
        try { me.pause(); } catch(e){}
        if (me.tagName === 'VIDEO') {
          me.style.setProperty('visibility', 'hidden', 'important');
          me.style.setProperty('background', 'transparent', 'important');
        }
      }
      transparentizeVideoAncestors();
    } catch(e){} finally {
      __piSilencingMedia = false;
    }
  }
  document.addEventListener('DOMContentLoaded', function(){
    silenceDomMedia();
    syncTimedClips(window.__piStudioTimeMs / 1000.0);
    try {
      if (typeof MutationObserver === 'function' && document.documentElement) {
        __piDomObserver = new MutationObserver(drainDomMutations);
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeOldValue: true,
          characterData: true,
          characterDataOldValue: true
        });
      }
    } catch(e){}
  });
})();
</script>
""".trimIndent()
        val sanitizedHtml = stripViewportMetaTags(html)
        val headClose = sanitizedHtml.indexOf("</head>", ignoreCase = true)
        return if (headClose >= 0) {
            sanitizedHtml.substring(0, headClose) + shim + sanitizedHtml.substring(headClose)
        } else {
            "<!doctype html><html><head>$shim</head><body>$sanitizedHtml</body></html>"
        }
    }

    // ----------------------------------------- In-Pipeline Zero-Redundant-Pass Frame Tap ----

    private const val PASSTHROUGH_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
    gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
}
"""

    class InPipelineFrameTapEffect(
        targetTimesMs: List<Long>,
        private val outputDir: File,
        private val maxWidth: Int = 480,
        private val preserveResolution: Boolean = false,
        private val compressFormat: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
        private val compressQuality: Int = 82,
        private val explicitOutputFile: File? = null,
    ) : GlEffect {

        data class CapturedFrame(
            val requestedMs: Long,
            val actualMs: Long,
            val file: File,
            val width: Int,
            val height: Int,
        )

        val sortedTargets: List<Long> = targetTimesMs.distinct().sorted()
        private val capturedFlags = AtomicIntegerArray(sortedTargets.size)
        val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()

        private val encodeExecutor = Executors.newSingleThreadExecutor { r ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                r.run()
            }, "PiStudioFrameTap").apply { isDaemon = true }
        }

        fun awaitPendingEncodes(timeoutMs: Long = 5_000L) {
            encodeExecutor.shutdown()
            runCatching { encodeExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) }
        }

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            return object : BaseGlShaderProgram(useHdr, 1) {
                private val program = GlProgram(VERTEX_SHADER, PASSTHROUGH_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private var w = 1
                private var h = 1
                private var hdrScratchTexId = 0
                private var hdrScratchFboId = 0
                private var hdrScratchW = 0
                private var hdrScratchH = 0

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    w = inputWidth.coerceAtLeast(1)
                    h = inputHeight.coerceAtLeast(1)
                    return Size(w, h)
                }

                private fun ensureHdrScratchFbo(width: Int, height: Int): Boolean {
                    if (hdrScratchFboId != 0 && hdrScratchTexId != 0 && hdrScratchW == width && hdrScratchH == height) {
                        return true
                    }
                    releaseHdrScratch()
                    val texIds = IntArray(1)
                    val fboIds = IntArray(1)
                    GLES20.glGenTextures(1, texIds, 0)
                    GLES20.glGenFramebuffers(1, fboIds, 0)
                    if (texIds[0] == 0 || fboIds[0] == 0) {
                        if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                        if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D,
                        0,
                        GLES20.GL_RGBA,
                        width,
                        height,
                        0,
                        GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE,
                        null,
                    )
                    val prevFbo = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        texIds[0],
                        0,
                    )
                    val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    hdrScratchTexId = texIds[0]
                    hdrScratchFboId = fboIds[0]
                    hdrScratchW = width
                    hdrScratchH = height
                    return true
                }

                private fun releaseHdrScratch() {
                    if (hdrScratchFboId != 0) {
                        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(hdrScratchFboId), 0) }
                        hdrScratchFboId = 0
                    }
                    if (hdrScratchTexId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(hdrScratchTexId), 0) }
                        hdrScratchTexId = 0
                    }
                    hdrScratchW = 0
                    hdrScratchH = 0
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()

                        val nowMs = presentationTimeUs / 1000L
                        for (i in sortedTargets.indices) {
                            if (nowMs < sortedTargets[i]) break
                            if (capturedFlags.get(i) == 0 && capturedFlags.compareAndSet(i, 0, 1)) {
                                captureCurrentFramebufferAsync(inputTexId, i, sortedTargets[i], nowMs, w, h)
                            }
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("InPipelineFrameTapEffect draw failed: ${err.message}", err)
                    }
                }

                private fun captureCurrentFramebufferAsync(
                    inputTexId: Int,
                    targetIdx: Int,
                    reqMs: Long,
                    actualMs: Long,
                    width: Int,
                    height: Int,
                ) {
                    val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
                    var readSucceeded = false
                    if (useHdr) {
                        val prevFbo = IntArray(1)
                        val prevViewport = IntArray(4)
                        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
                        if (ensureHdrScratchFbo(width, height)) {
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hdrScratchFboId)
                            GLES20.glViewport(0, 0, width, height)
                            program.use()
                            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            program.bindAttributesAndUniforms()
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                            readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                        }
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                    } else {
                        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                    }
                    // Always drain any local readback error so the next frame's GlUtil.checkGlError() never aborts render.
                    while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                        readSucceeded = false
                    }
                    if (!readSucceeded) return
                    buf.rewind()
                    runCatching {
                        encodeExecutor.submit {
                            runCatching {
                                outputDir.mkdirs()
                                val rawBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                var scaled: Bitmap? = null
                                try {
                                    rawBmp.copyPixelsFromBuffer(buf)
                                    val targetW = if (preserveResolution) width else min(width, maxWidth).coerceAtLeast(64)
                                    val targetH = if (preserveResolution) {
                                        height
                                    } else {
                                        ((height.toDouble() * targetW) / width.toDouble()).roundToInt().coerceAtLeast(64)
                                    }
                                    val matrix = android.graphics.Matrix().apply {
                                        postScale(targetW.toFloat() / width.toFloat(), -targetH.toFloat() / height.toFloat())
                                        postTranslate(0f, targetH.toFloat())
                                    }
                                    val dst = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                    scaled = dst
                                    Canvas(dst).drawBitmap(rawBmp, matrix, Paint(Paint.FILTER_BITMAP_FLAG))

                                    val outFile = if (explicitOutputFile != null && sortedTargets.size == 1) {
                                        explicitOutputFile.also { it.parentFile?.mkdirs() }
                                    } else {
                                        File(outputDir, "verify_${targetIdx}_${actualMs}ms.jpg")
                                    }
                                    FileOutputStream(outFile).use { fos ->
                                        dst.compress(compressFormat, compressQuality, fos)
                                    }
                                    capturedFrames.add(CapturedFrame(reqMs, actualMs, outFile, targetW, targetH))
                                } finally {
                                    runCatching { if (!rawBmp.isRecycled) rawBmp.recycle() }
                                    runCatching { scaled?.let { if (!it.isRecycled) it.recycle() } }
                                }
                            }
                        }
                    }
                }

                override fun release() {
                    super.release()
                    releaseHdrScratch()
                    runCatching { program.delete() }
                    runCatching { encodeExecutor.shutdown() }
                }
            }
        }
    }

    // ----------------------------------------- PCM Audio Volume + Fade + Auto-Duck Processor ----

    class StudioAudioGainFadeProcessor(
        private val volume: Float = 1f,
        private val fadeInMs: Long = 0L,
        private val fadeOutMs: Long = 0L,
        private val durationMs: Long = 0L,
        duckWindowsMs: List<LongRange> = emptyList(),
        private val duckGainLinear: Float = 0.2f,
        private val timelineStartMs: Long = 0L,
    ) : BaseAudioProcessor() {

        private val mergedDuckWindows: List<LongRange> = mergeDuckWindows(duckWindowsMs)

        private var pendingSampleRate = 48_000
        private var pendingChannels = 2
        private var pendingIsFloat = false

        private var sampleRate = 48_000
        private var channels = 2
        private var isFloat = false
        private var localFrames = 0L
        private var duckCursor = 0
        private var currentDuckGain = 1f

        fun isNoOp(): Boolean =
            abs(volume - 1f) < 0.001f &&
                fadeInMs <= 0L &&
                fadeOutMs <= 0L &&
                mergedDuckWindows.isEmpty()

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
            ) {
                throw UnhandledAudioFormatException(inputAudioFormat)
            }
            pendingSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
            pendingChannels = inputAudioFormat.channelCount.coerceAtLeast(1)
            pendingIsFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            return inputAudioFormat
        }

        override fun onFlush(streamMetadata: StreamMetadata) {
            sampleRate = pendingSampleRate
            channels = pendingChannels
            isFloat = pendingIsFloat
            localFrames = 0L
            duckCursor = 0
            currentDuckGain = 1f
        }

        override fun onReset() {
            localFrames = 0L
            duckCursor = 0
            currentDuckGain = 1f
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining <= 0) return
            val bytesPerSample = if (isFloat) 4 else 2
            val frameCount = remaining / (bytesPerSample * channels)
            if (frameCount <= 0) return

            val out = replaceOutputBuffer(frameCount * bytesPerSample * channels)
            val fadeInFrames = (fadeInMs * sampleRate) / 1000L
            val fadeOutFrames = (fadeOutMs * sampleRate) / 1000L
            val totalFrames = (durationMs * sampleRate) / 1000L
            val hasDuck = mergedDuckWindows.isNotEmpty()
            val rampFrames = (sampleRate * 0.04f).coerceAtLeast(1f)
            val maxDuckStep = abs(1f - duckGainLinear) / rampFrames

            for (f in 0 until frameCount) {
                val curLocalFrame = localFrames + f
                var gain = volume
                if (fadeInFrames > 0L && curLocalFrame < fadeInFrames) {
                    gain *= (curLocalFrame.toFloat() / fadeInFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (fadeOutFrames > 0L && totalFrames > 0L && curLocalFrame > (totalFrames - fadeOutFrames)) {
                    gain *= ((totalFrames - curLocalFrame).toFloat() / fadeOutFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (hasDuck) {
                    val timelineMs = timelineStartMs + (curLocalFrame * 1000L) / sampleRate
                    while (duckCursor < mergedDuckWindows.size && timelineMs > mergedDuckWindows[duckCursor].last) {
                        duckCursor++
                    }
                    val targetDuck = if (duckCursor < mergedDuckWindows.size && timelineMs >= mergedDuckWindows[duckCursor].first) {
                        duckGainLinear
                    } else {
                        1f
                    }
                    if (currentDuckGain > targetDuck) {
                        currentDuckGain = (currentDuckGain - maxDuckStep).coerceAtLeast(targetDuck)
                    } else if (currentDuckGain < targetDuck) {
                        currentDuckGain = (currentDuckGain + maxDuckStep).coerceAtMost(targetDuck)
                    }
                    gain *= currentDuckGain
                }
                for (ch in 0 until channels) {
                    if (isFloat) {
                        val s = inputBuffer.float * gain
                        out.putFloat(s.coerceIn(-4f, 4f))
                    } else {
                        val s = (inputBuffer.short.toFloat() * gain).roundToInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        out.putShort(s.toShort())
                    }
                }
            }
            localFrames += frameCount
            out.flip()
        }

        companion object {
            private fun mergeDuckWindows(windows: List<LongRange>): List<LongRange> {
                if (windows.isEmpty()) return emptyList()
                val sorted = windows.filter { it.last >= it.first }.sortedBy { it.first }
                if (sorted.isEmpty()) return emptyList()
                val merged = ArrayList<LongRange>(sorted.size)
                var cur = sorted[0]
                for (i in 1 until sorted.size) {
                    val next = sorted[i]
                    if (next.first <= cur.last) {
                        cur = LongRange(cur.first, maxOf(cur.last, next.last))
                    } else {
                        merged.add(cur)
                        cur = next
                    }
                }
                merged.add(cur)
                return merged
            }
        }
    }
}
