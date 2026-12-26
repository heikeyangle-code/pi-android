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
import android.net.Uri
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
import android.webkit.WebMessage
import android.webkit.WebMessagePort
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
precision highp float;
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    private const val OES_OPAQUE_TILE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform vec4 uTileBounds;
varying vec2 vTexSamplingCoord;

void main() {
    vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
    vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
    gl_FragColor = vec4(texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0)).rgb, 1.0);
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
uniform vec4 uVideoInvRow0;
uniform vec4 uVideoInvRow1;
uniform vec4 uVideoInvRow2;
uniform vec4 uVideoClipRect;
uniform vec4 uVideoColorRow0;
uniform vec4 uVideoColorRow1;
uniform vec4 uVideoColorRow2;
uniform vec4 uVideoBgAndMeta;
uniform vec4 uVideoTexelAndFlags;
varying vec2 vTexSamplingCoord;

vec3 sampleVideoColor(vec2 uv, float blurPx, vec2 texel) {
    if (blurPx < 0.25) {
        return texture2D(uTexSampler, uv).rgb;
    }
    vec2 r = texel * blurPx;
    vec2 rA = r * 0.7;
    vec3 sum = texture2D(uTexSampler, uv).rgb * 0.25;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
    sum += texture2D(uTexSampler, clamp(uv - vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
    sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
    sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
    sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
    sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
    return sum;
}

void main() {
    vec4 base;
    if (uVideoTexelAndFlags.z < 0.5 && uVideoTexelAndFlags.w < 0.5 && uVideoInvRow1.w < 0.25) {
        base = texture2D(uTexSampler, vTexSamplingCoord);
    } else {
        vec2 domUv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        float clipAlpha;
        if (uVideoInvRow2.w > 0.0001) {
            float aspect = uVideoBgAndMeta.a;
            vec2 cMin = vec2(uVideoClipRect.x * aspect, uVideoClipRect.y);
            vec2 cMax = vec2(uVideoClipRect.z * aspect, uVideoClipRect.w);
            vec2 halfSz = max((cMax - cMin) * 0.5, vec2(0.0001));
            vec2 center = (cMin + cMax) * 0.5;
            float rad = min(uVideoInvRow2.w, min(halfSz.x, halfSz.y));
            vec2 q = abs(vec2(domUv.x * aspect, domUv.y) - center) - (halfSz - vec2(rad));
            float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - rad;
            clipAlpha = clamp(0.5 - dist / max(uVideoTexelAndFlags.y, 0.0001), 0.0, 1.0);
        } else {
            clipAlpha = step(uVideoClipRect.x, domUv.x) * step(domUv.x, uVideoClipRect.z) *
                        step(uVideoClipRect.y, domUv.y) * step(domUv.y, uVideoClipRect.w);
        }
        vec3 p = vec3(domUv, 1.0);
        vec3 srcH = vec3(dot(uVideoInvRow0.xyz, p), dot(uVideoInvRow1.xyz, p), dot(uVideoInvRow2.xyz, p));
        float validW = step(0.0001, srcH.z);
        vec2 vidDomUv = srcH.xy / max(srcH.z, 0.0001);
        float inBounds = validW * step(0.0, vidDomUv.x) * step(vidDomUv.x, 1.0) *
                         step(0.0, vidDomUv.y) * step(vidDomUv.y, 1.0);
        float visAlpha = clamp(uVideoInvRow0.w, 0.0, 1.0) * clipAlpha * inBounds;
        if (visAlpha > 0.0005) {
            vec2 vidTexUv = vec2(vidDomUv.x, 1.0 - vidDomUv.y);
            vec3 rgb = sampleVideoColor(clamp(vidTexUv, 0.0, 1.0), uVideoInvRow1.w, uVideoTexelAndFlags.xy);
            if (uVideoTexelAndFlags.w > 0.5) {
                rgb = clamp(vec3(
                    dot(uVideoColorRow0.rgb, rgb) + uVideoColorRow0.a,
                    dot(uVideoColorRow1.rgb, rgb) + uVideoColorRow1.a,
                    dot(uVideoColorRow2.rgb, rgb) + uVideoColorRow2.a
                ), 0.0, 1.0);
            }
            base = vec4(mix(uVideoBgAndMeta.rgb, rgb, visAlpha), 1.0);
        } else {
            base = vec4(uVideoBgAndMeta.rgb, 1.0);
        }
    }
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 ovUv2d = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        ov = texture2D(uOverlay2dSampler, clamp(ovUv2d, 0.0, 1.0));
    } else {
        vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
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

    // Process-wide cached result of the 1ms GPU FBO alpha self-probe on this device's SurfaceFlinger:
    // true  = VirtualDisplay + translucent Presentation preserves alpha=0 -> 100% zero-copy GPU OES!
    // false = OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap + Dirty-Band path.
    @Volatile
    private var cachedVirtualDisplayPreservesAlpha: Boolean? = null

    @Volatile
    private var cachedTransparentLayerType: Int? = null

    internal fun createOesTextureId(nearestFilter: Boolean = false): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        val filter = if (nearestFilter) GLES20.GL_NEAREST else GLES20.GL_LINEAR
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, filter)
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
        requestedRefreshRateHz: Float = 120f,
        translucent: Boolean = false,
    ): VirtualDisplay? {
        // Transparent overlays use the v0.6.0-proven OWN_CONTENT_ONLY VirtualDisplay flags
        // (no VIRTUAL_DISPLAY_FLAG_PRESENTATION or 120Hz VirtualDisplayConfig override) so OEM
        // SurfaceFlinger keeps alpha=0 intact instead of forcing an opaque presentation layer.
        if (translucent) {
            return dm.createVirtualDisplay(
                name,
                w,
                h,
                DisplayMetrics.DENSITY_MEDIUM,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            )
        }
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val safeHz = requestedRefreshRateHz.coerceIn(30f, 144f)
            val configured = runCatching {
                val cfg = android.hardware.display.VirtualDisplayConfig.Builder(
                    name,
                    w,
                    h,
                    DisplayMetrics.DENSITY_MEDIUM,
                )
                    .setSurface(surface)
                    .setFlags(flags)
                    .setRequestedRefreshRate(safeHz)
                    .build()
                dm.createVirtualDisplay(cfg)
            }.getOrNull()
            if (configured != null) return configured
        }
        return dm.createVirtualDisplay(
            name,
            w,
            h,
            DisplayMetrics.DENSITY_MEDIUM,
            surface,
            flags,
        )
    }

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
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        } else {
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            )
        }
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

    internal class OesFrameSync {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = Object()
        private var producedSeq = 0L
        private var consumedSeq = 0L

        fun onFrameAvailable() {
            synchronized(lock) {
                producedSeq++
                lock.notifyAll()
            }
        }

        fun wakeAll() {
            synchronized(lock) {
                lock.notifyAll()
            }
        }

        fun currentProducedSeq(): Long = synchronized(lock) { producedSeq }

        fun drainPending(consume: () -> Unit): Long {
            val latest = synchronized(lock) { producedSeq }
            if (latest > consumedSeq) {
                consume()
                consumedSeq = latest
            }
            return latest
        }

        fun awaitFrameAfter(
            baselineSeq: Long,
            timeoutMs: Long,
            isCancelled: () -> Boolean = { false },
        ): Boolean {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            synchronized(lock) {
                while (producedSeq <= baselineSeq && !isCancelled()) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val remMs = (remainingNs / 1_000_000L).coerceAtLeast(1L)
                    lock.wait(remMs)
                }
                return producedSeq > baselineSeq
            }
        }

        fun consumeLatest(consume: () -> Unit): Boolean {
            val latest = synchronized(lock) { producedSeq }
            if (latest > consumedSeq) {
                consume()
                consumedSeq = latest
                return true
            }
            return false
        }

        fun consumeLatestAll(consumeEach: () -> Unit): Boolean {
            val latest = synchronized(lock) { producedSeq }
            val delta = (latest - consumedSeq).coerceIn(0L, 4L)
            if (delta <= 0L) return false
            for (i in 0L until delta) {
                consumeEach()
            }
            consumedSeq = latest
            return true
        }
    }

    /**
     * Persistent `WebMessagePort` IPC bridge eliminating per-frame `evaluateJavascript` compilation
     * overhead for seek, tiled batch seek, and async pending checks, with transparent fallback to
     * `evaluateJavascript` before handshake completion or if the port closes.
     */
    internal class StudioWebMessageChannel {
        private val hostPortRef = AtomicReference<WebMessagePort?>(null)
        private val portReady = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val nextSeq = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, (String?) -> Unit>()

        fun attach(wv: WebView, handler: Handler) {
            if (closed.get() || hostPortRef.get() != null) return
            runCatching {
                val channel = wv.createWebMessageChannel()
                if (channel.size < 2) return
                val hostPort = channel[0]
                val jsPort = channel[1]
                hostPort.setWebMessageCallback(
                    object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort?, message: WebMessage?) {
                            val data = message?.data ?: return
                            if (data == "READY") {
                                portReady.set(true)
                                return
                            }
                            if (data.startsWith("R:")) {
                                val sep = data.indexOf(':', 2)
                                if (sep > 2) {
                                    val seq = data.substring(2, sep).toIntOrNull()
                                    if (seq != null) {
                                        val payload = data.substring(sep + 1)
                                        pending.remove(seq)?.invoke(payload)
                                    }
                                }
                            } else if (data.startsWith("E:")) {
                                val sep = data.indexOf(':', 2)
                                if (sep > 2) {
                                    val seq = data.substring(2, sep).toIntOrNull()
                                    if (seq != null) {
                                        val err = data.substring(sep + 1)
                                        pending.remove(seq)?.invoke("ERR:$err")
                                    }
                                }
                            }
                        }
                    },
                    handler,
                )
                if (!hostPortRef.compareAndSet(null, hostPort)) {
                    runCatching { hostPort.close() }
                    runCatching { jsPort.close() }
                    return
                }
                wv.postWebMessage(WebMessage("pi-studio-port", arrayOf(jsPort)), Uri.parse("*"))
            }
        }

        private fun formatMs(ms: Double): String {
            val safe = if (ms.isFinite() && ms >= 0.0) ms else 0.0
            return String.format(Locale.US, "%.3f", safe)
        }

        private fun postOrFallback(
            msgBuilder: (Int) -> String,
            fallback: () -> Unit,
            onResult: (String?) -> Unit,
        ) {
            if (closed.get()) {
                onResult(null)
                return
            }
            val port = hostPortRef.get()
            if (portReady.get() && port != null) {
                val seq = nextSeq.getAndIncrement()
                pending[seq] = onResult
                val posted = runCatching {
                    port.postMessage(WebMessage(msgBuilder(seq)))
                    true
                }.getOrDefault(false)
                if (posted) return
                pending.remove(seq)
                portReady.set(false)
            }
            fallback()
        }

        fun seek(
            wv: WebView,
            targetMs: Double,
            forceRepaint: Boolean,
            onResult: (String?) -> Unit,
        ) {
            val msStr = formatMs(targetMs)
            val forceBit = if (forceRepaint) 1 else 0
            postOrFallback(
                msgBuilder = { seq -> "S:$seq:$forceBit:$msStr" },
                fallback = {
                    val forceLit = if (forceRepaint) "true" else "false"
                    wv.evaluateJavascript("window.__piStudioSeek ? window.__piStudioSeek($msStr, $forceLit) : '1';", onResult)
                },
                onResult = onResult,
            )
        }

        fun seekBatch(
            wv: WebView,
            timesMs: DoubleArray,
            forceRepaint: Boolean,
            onResult: (String?) -> Unit,
        ) {
            val csv = buildString(timesMs.size * 10) {
                for (i in timesMs.indices) {
                    if (i > 0) append(',')
                    append(formatMs(timesMs[i]))
                }
            }
            val forceBit = if (forceRepaint) 1 else 0
            postOrFallback(
                msgBuilder = { seq -> "B:$seq:$forceBit:$csv" },
                fallback = {
                    val forceLit = if (forceRepaint) "true" else "false"
                    wv.evaluateJavascript(
                        "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$csv],$forceLit):'0';})()",
                        onResult,
                    )
                },
                onResult = onResult,
            )
        }

        fun pollPending(
            wv: WebView,
            onResult: (String?) -> Unit,
        ) {
            postOrFallback(
                msgBuilder = { seq -> "P:$seq:" },
                fallback = {
                    wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'", onResult)
                },
                onResult = onResult,
            )
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            portReady.set(false)
            runCatching { hostPortRef.getAndSet(null)?.close() }
            val keys = pending.keys.toList()
            for (k in keys) {
                pending.remove(k)?.invoke(null)
            }
        }
    }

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
        private val targetWidth: Int = 0,
        private val targetHeight: Int = 0,
        private val fps: Int = 30,
        private val totalFrames: Int = 0,
        private val bgColorArgb: Int = Color.BLACK,
        private val videoPtsSchedule: VideoPtsSchedule? = null,
    ) : GlEffect {
        internal data class RenderTelemetry(
            val overlayMode: String,
            val videoDomFxFrames: Int,
            val atlasBatchSize: Int,
            val workersUsed: Int,
        )

        @Volatile
        internal var lastTelemetry: RenderTelemetry? = null

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
            val safeFps = fps.coerceIn(1, 120)
            val effectiveTotalFrames = if (totalFrames > 0) {
                totalFrames
            } else {
                kotlin.math.max(1, ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt())
            }
            val useOpaqueTileShader = !transparentBackground && staticFadeInMs == 0L && staticFadeOutMs == 0L
            val poolCapacity = if (
                (if (targetWidth > 0) targetWidth else authoredWidth) <= 2048 &&
                (if (targetHeight > 0) targetHeight else authoredHeight) <= 2048
            ) {
                3
            } else {
                2
            }
            return object : BaseGlShaderProgram(useHdr, poolCapacity) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val callbackToken = Any()
                private val released = AtomicBoolean(false)
                // Dedicated callback thread prevents SurfaceTexture.onFrameAvailable from stalling
                // on Looper-less GL threads or competing with UI/WebView work on the main Looper.
                private val oesCallbackThread = HandlerThread("PiStudioOesCallback").apply { start() }
                private val oesCallbackHandler = Handler(oesCallbackThread.looper)
                private var program = GlProgram(
                    VERTEX_SHADER,
                    if (useOpaqueTileShader) OES_OPAQUE_TILE_FRAG_SHADER else OES_COMPOSITE_FRAG_SHADER,
                ).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private var usingOpaqueProgram = useOpaqueTileShader
                private var oesTexId = createOesTextureId(nearestFilter = false)
                private val overlay2dTexId = create2dTextureId()
                private var surfaceTexture = SurfaceTexture(oesTexId)
                private var surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val fullUvBounds = floatArrayOf(0f, 0f, 1f, 1f)
                private val oesSync = OesFrameSync()
                private val msgChannel = StudioWebMessageChannel()
                private val probeBaseSeq = AtomicLong(0L)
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
                private var renderW = (if (targetWidth > 0) targetWidth else authoredWidth).coerceIn(64, 4096)
                private var renderH = (if (targetHeight > 0) targetHeight else authoredHeight).coerceIn(64, 4096)
                private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH)
                private var preparedTileHtml: String = ""
                private var strippedHtmlCache: String = ""
                private var boostSession: StudioRenderBoost.BoostSession = StudioRenderBoost.BoostSession.NO_OP
                private var remotePool: StudioRemoteSurfacePool? = null
                private var activeLocalBatch: LocalBatchState? = null
                private var inFlightLocalBatch: LocalBatchState? = null
                private var activeRemoteBatch: StudioRemoteSurfacePool.AssignedBatch? = null
                private var batch0EndFrame = 0
                private var nextLocalSeqCursor = 0
                private var steadyWindowStartNs = 0L
                private var steadyWindowFrames = 0
                private var ewmaMsPerFrame = 0.0
                private var lastBatchKickNs = 0L
                // Dedicated Branch B (<video> + transparent HTML overlay) state, isolated from Branch A (2A).
                private var overlayPrimeBatch: LocalBatchState? = null
                private var inFlightOverlayPrefetch: LocalBatchState? = null
                private var overlayKickNs = 0L
                private val cadencePredictor = ObservedCadencePredictor()
                private var lastOverlayRenderedMs = Double.NaN
                private var ptsScheduleDisabled = false
                private var ptsScheduleHits = 0
                private var ptsScheduleMisses = 0

                private var currentVideoTransform = StudioVideoDomBridge.VideoGpuTransformState.IDENTITY
                private var videoDomFxFrames = 0

                private fun publishTelemetry() {
                    val mode = when {
                        staticSinglePaint -> "static_oes"
                        useBitmapAlphaOverlay -> "sw_bitmap"
                        else -> "hw_oes"
                    }
                    lastTelemetry = RenderTelemetry(
                        overlayMode = mode,
                        videoDomFxFrames = videoDomFxFrames,
                        atlasBatchSize = atlasLayout.batchSize,
                        workersUsed = remotePool?.peakWorkersUsed() ?: 1,
                    )
                }
                private val bgRgbNorm = floatArrayOf(
                    Color.red(bgColorArgb) / 255f,
                    Color.green(bgColorArgb) / 255f,
                    Color.blue(bgColorArgb) / 255f,
                    1f,
                )

                private inner class LocalBatchState(
                    val startFrame: Int,
                    val frameCount: Int,
                    val batchTimesMs: DoubleArray,
                    val baselineSeq: Long,
                    val doneLatch: CountDownLatch = CountDownLatch(1),
                    @Volatile var unchanged: Boolean = false,
                    @Volatile var error: Throwable? = null,
                    @Volatile var videoTransform: StudioVideoDomBridge.VideoGpuTransformState? = null,
                )

                init {
                    surfaceTexture.setOnFrameAvailableListener(
                        { oesSync.onFrameAvailable() },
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

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    renderW = (if (targetWidth > 0) targetWidth else inputWidth).coerceIn(64, 4096)
                    renderH = (if (targetHeight > 0) targetHeight else inputHeight).coerceIn(64, 4096)
                    bgRgbNorm[3] = renderW.toFloat() / renderH.coerceAtLeast(1).toFloat()
                    if (!initialized) {
                        initialized = true
                        val memSnap = StudioRenderBoost.queryMemorySnapshot(appContext)
                        atlasLayout = StudioTileAtlas.selectAtlasLayout(
                            tileW = renderW,
                            tileH = renderH,
                            html = html,
                            totalFrames = effectiveTotalFrames,
                            staticSinglePaint = staticSinglePaint,
                            transparentBackground = transparentBackground,
                            availableRamBytes = memSnap.availBytes,
                        )
                        if (atlasLayout.isTiled) {
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        // Disable ADPF big-core boost on real-footage overlays (hw decoder + hw encoder
                        // + GPU + WebView already saturate thermal budget on mobile SoCs).
                        boostSession = if (!transparentBackground) {
                            StudioRenderBoost.beginBoost(appContext, safeFps)
                        } else {
                            StudioRenderBoost.BoostSession.NO_OP
                        }
                        initOffscreenWebView(appContext, renderW, renderH)
                        if (usingOpaqueProgram && useBitmapAlphaOverlay) {
                            runCatching { program.delete() }
                            program = GlProgram(VERTEX_SHADER, OES_COMPOSITE_FRAG_SHADER).apply {
                                setBufferAttribute(
                                    "aFramePosition",
                                    GlUtil.getNormalizedCoordinateBounds(),
                                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                                )
                            }
                            usingOpaqueProgram = false
                        }
                        if (
                            !useBitmapAlphaOverlay &&
                            !transparentBackground &&
                            !staticSinglePaint &&
                            effectiveTotalFrames >= 600 &&
                            StudioRemoteSurfacePool.crossProcessSurfaceSupported &&
                            StudioRenderBoost.safeExtraChromiumWorkers(appContext) > 0 &&
                            !StudioTileAtlas.htmlIsAtlasIneligible(html)
                        ) {
                            remotePool = StudioRemoteSurfacePool(
                                appContext = appContext,
                                strippedHtml = strippedHtmlCache,
                                baseDir = baseDir,
                                capturedCwd = capturedCwd,
                                tileW = renderW,
                                tileH = renderH,
                                authoredW = authoredWidth,
                                authoredH = authoredHeight,
                                fps = safeFps,
                                timeOffsetMs = timeOffsetMs,
                                totalFrames = effectiveTotalFrames,
                                bgColorArgb = bgColorArgb,
                            ).also { pool ->
                                pool.allocateSlotsOnGlThread()
                                if (batch0EndFrame > 0) {
                                    pool.seedInitialLocalBatch(batch0EndFrame)
                                }
                            }
                        }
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
                    val probePageLatchRef = AtomicReference(CountDownLatch(1))
                    val probeHtmlDoc = "<!doctype html><html><head><style>html,body{margin:0;padding:0;width:100%;height:100%;background:transparent!important;}</style></head><body><div style=\"position:fixed;left:0;top:0;width:2px;height:2px;background:#0f0;\"></div></body></html>"
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // Strip <video>/<audio> src & poster when Media3 owns those streams so Chromium never
                    // fetches video bytes or competes for hardware MediaCodec decoder slots!
                    val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                        html = html,
                        stripVideo = transparentBackground,
                        stripAudio = true,
                    )
                    strippedHtmlCache = strippedHtml
                    preparedTileHtml = injectDeterministicClockShim(
                        html = strippedHtml,
                        authoredW = authoredWidth,
                        authoredH = authoredHeight,
                        renderW = w,
                        renderH = h,
                        transparentBg = transparentBackground,
                        disableWillChange = false,
                        reportDirtyBand = false,
                    )

                    fun signalReady() {
                        if (readySignaled.compareAndSet(false, true)) {
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        msgChannel.attach(targetView, mainHandler)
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
                            "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                        ) { initRes ->
                            val initClean = initRes?.trim()?.removeSurrounding("\"").orEmpty()
                            if (initClean.startsWith("ERR:")) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("Composition startup error: ${initClean.removePrefix("ERR:")}"),
                                )
                                signalReady()
                                return@evaluateJavascript
                            }
                            if (initClean == "1") {
                                signalReady()
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollOnce() {
                                if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                                    signalReady()
                                    return
                                }
                                if (tries >= 1200) {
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
                                        cleaned == "1" -> signalReady()
                                        else -> postMainDelayed(8L) { pollOnce() }
                                    }
                                }
                            }
                            postMainDelayed(4L) { pollOnce() }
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
                            // useWideViewPort=false guarantees Chromium's AdjustForAndroidWebViewQuirks
                            // resolves layout viewport identically to (w, h) with 1 CSS px == 1 output px
                            // (no 980px fallback width, no <meta viewport> clamping to 1920x1080).
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            // Transparent overlays start with LAYER_TYPE_HARDWARE (v0.6.0-proven for OEM
                            // SurfaceFlinger alpha preservation) and negotiate LAYER_TYPE_NONE on probe if needed.
                            // Opaque renders use LAYER_TYPE_NONE to avoid a 33MB+ 4K HWUI offscreen FBO.
                            val hwLayerType = if (transparentBackground) {
                                cachedTransparentLayerType ?: View.LAYER_TYPE_HARDWARE
                            } else {
                                View.LAYER_TYPE_NONE
                            }
                            setLayerType(
                                if (software) View.LAYER_TYPE_SOFTWARE else hwLayerType,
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
                                    msgChannel.close()
                                    oesSync.wakeAll()
                                    if (view != null && webViewRef.compareAndSet(view, null)) {
                                        runCatching { view.destroy() }
                                    }
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    probePageLatchRef.get().countDown()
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
                                        val latch = probePageLatchRef.get()
                                        if (view != null) {
                                            postMainDelayed(120L) { latch.countDown() }
                                            try {
                                                view.invalidate()
                                                view.postVisualStateCallback(
                                                    visualStateSeq.incrementAndGet(),
                                                    object : WebView.VisualStateCallback() {
                                                        override fun onComplete(requestId: Long) {
                                                            latch.countDown()
                                                        }
                                                    },
                                                )
                                            } catch (_: Throwable) {
                                                latch.countDown()
                                            }
                                        } else {
                                            latch.countDown()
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
                    val maxDisplayHz = StudioRenderBoost.queryMaxDisplayRefreshRate(ctx)
                    val dispW = atlasLayout.atlasW
                    val dispH = atlasLayout.atlasH
                    val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                    val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"

                    fun loadInitialDocument(targetWv: WebView) {
                        try {
                            // If first transparent render in process on Hardware VirtualDisplay, run 1ms GPU alpha probe.
                            // A 2x2 corner dot guarantees a non-empty Chromium damage rect (so SurfaceTexture ALWAYS
                            // delivers a frame) while sitting far outside the 4x4 FBO GL_NEAREST sample points (12.5%+).
                            if (transparentBackground && !useBitmapAlphaOverlay && cachedVirtualDisplayPreservesAlpha == null) {
                                needsAlphaProbe.set(true)
                                probePhase.set(true)
                                probeBaseSeq.set(oesSync.currentProducedSeq())
                                targetWv.loadDataWithBaseURL(
                                    baseUrl,
                                    probeHtmlDoc,
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                                val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                    layout = atlasLayout,
                                    tileUrl = tileUrl,
                                    bgColorArgb = bgColorArgb,
                                )
                                targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                            } else {
                                val preparedHtml = injectDeterministicClockShim(
                                    html = strippedHtml,
                                    authoredW = authoredWidth,
                                    authoredH = authoredHeight,
                                    renderW = w,
                                    renderH = h,
                                    transparentBg = transparentBackground,
                                    disableWillChange = useBitmapAlphaOverlay,
                                    reportDirtyBand = useBitmapAlphaOverlay,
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
                                createRenderVirtualDisplay(
                                    dm = dm,
                                    name = "PiStudioOes_${System.nanoTime()}",
                                    w = dispW,
                                    h = dispH,
                                    surface = surface,
                                    requestedRefreshRateHz = maxDisplayHz,
                                    translucent = transparentBackground,
                                )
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
                                        configurePresentationWindow(window, dispW, dispH, translucent = transparentBackground)
                                        setContentView(contentWv, android.view.ViewGroup.LayoutParams(dispW, dispH))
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
                                    atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, w, h)
                                    surfaceTexture.setDefaultBufferSize(w, h)
                                    runCatching { pres.dismiss() }
                                    presentationRef.set(null)
                                    runCatching { hwWv.destroy() }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, w, h)
                                    }
                                }
                            } else {
                                vd?.release()
                                useBitmapAlphaOverlay = true
                                atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, w, h)
                                surfaceTexture.setDefaultBufferSize(w, h)
                                wv = createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                    layoutSoftwareWebView(swWv, w, h)
                                }
                            }
                            webViewRef.set(wv)

                            if (usingPresentation) {
                                deferredLoad = true
                                awaitPresentationLayoutThen(
                                    wv = wv,
                                    targetW = dispW,
                                    targetH = dispH,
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

                    // Step 2 (one-time per process): Execute 1ms GPU alpha self-probe on the GL thread.
                    // Try LAYER_TYPE_HARDWARE first (v0.6.0-proven), then retry once with LAYER_TYPE_NONE
                    // before concluding OEM SurfaceFlinger forces opaque VirtualDisplay.
                    if (needsAlphaProbe.get() && loadError.get() == null && !released.get()) {
                        fun runAlphaProbeSample(latch: CountDownLatch, baseSeq: Long): Boolean {
                            latch.await(1000, TimeUnit.MILLISECONDS)
                            if (oesSync.currentProducedSeq() <= baseSeq) {
                                postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                                oesSync.awaitFrameAfter(baseSeq, 250L) { released.get() || renderProcessDead.get() }
                            }
                            val gotFrame = oesSync.currentProducedSeq() > baseSeq
                            return if (gotFrame) {
                                runCatching {
                                    oesSync.consumeLatestAll {
                                        surfaceTexture.updateTexImage()
                                        surfaceTexture.getTransformMatrix(stMatrix)
                                    }
                                    probeOesAlphaTransparent()
                                }.getOrDefault(false)
                            } else {
                                false
                            }
                        }

                        var winningLayerType = cachedTransparentLayerType ?: View.LAYER_TYPE_HARDWARE
                        var supportsAlpha = runAlphaProbeSample(probePageLatchRef.get(), probeBaseSeq.get())
                        if (!supportsAlpha && !released.get() && !renderProcessDead.get()) {
                            val altLayerType = if (winningLayerType == View.LAYER_TYPE_HARDWARE) {
                                View.LAYER_TYPE_NONE
                            } else {
                                View.LAYER_TYPE_HARDWARE
                            }
                            val retryLatch = CountDownLatch(1)
                            probePageLatchRef.set(retryLatch)
                            val retryBaseSeq = oesSync.currentProducedSeq()
                            val retryInitLatch = CountDownLatch(1)
                            postMainDelayed(0L) {
                                try {
                                    val wv = webViewRef.get()
                                    if (wv != null && !released.get()) {
                                        wv.setLayerType(altLayerType, null)
                                        wv.setBackgroundColor(Color.TRANSPARENT)
                                        wv.loadDataWithBaseURL(baseUrl, probeHtmlDoc, "text/html", "UTF-8", null)
                                    } else {
                                        retryLatch.countDown()
                                    }
                                } finally {
                                    retryInitLatch.countDown()
                                }
                            }
                            retryInitLatch.await(1000, TimeUnit.MILLISECONDS)
                            if (runAlphaProbeSample(retryLatch, retryBaseSeq)) {
                                supportsAlpha = true
                                winningLayerType = altLayerType
                            }
                        }
                        if (supportsAlpha) {
                            cachedTransparentLayerType = winningLayerType
                        }
                        cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    // OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap fallback
                                    useBitmapAlphaOverlay = true
                                    atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, w, h)
                                    surfaceTexture.setDefaultBufferSize(w, h)
                                    runCatching { presentationRef.getAndSet(null)?.dismiss() }
                                    runCatching { webViewRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, w, h)
                                        webViewRef.set(swWv)
                                    }
                                } else {
                                    webViewRef.get()
                                }
                                if (targetWv != null) {
                                    val preparedHtml = injectDeterministicClockShim(
                                        html = strippedHtml,
                                        authoredW = authoredWidth,
                                        authoredH = authoredHeight,
                                        renderW = w,
                                        renderH = h,
                                        transparentBg = transparentBackground,
                                        disableWillChange = useBitmapAlphaOverlay,
                                        reportDirtyBand = useBitmapAlphaOverlay,
                                    )
                                    targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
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
                    if (!useBitmapAlphaOverlay && !staticSinglePaint) {
                        // Double-barrier prime on Batch 0 eliminates cold-start checkerboard/blank first frames.
                        val initCount = min(atlasLayout.batchSize, effectiveTotalFrames.coerceAtLeast(1))
                        val batch0 = startLocalBatchAsync(
                            startFrame = 0,
                            frameCount = initCount,
                            exactSingleMs = null,
                            forceRepaint = true,
                        )
                        awaitAndLatchLocalBatch(batch0, waitBudgetMs = 1500L)
                        if (transparentBackground) {
                            overlayPrimeBatch = batch0
                        } else {
                            activeLocalBatch = batch0
                        }
                        batch0EndFrame = initCount
                        nextLocalSeqCursor = initCount
                        // Only run fallback compositor nudge if Batch 0 did not already deliver an OES frame.
                        if (oesSync.currentProducedSeq() <= batch0.baselineSeq) {
                            val nudgeLatch = CountDownLatch(1)
                            val nudgeBaseSeq = oesSync.currentProducedSeq()
                            postMainDelayed(0L) {
                                val wv = webViewRef.get()
                                if (wv == null || released.get() || renderProcessDead.get()) {
                                    nudgeLatch.countDown()
                                    return@postMainDelayed
                                }
                                wv.evaluateJavascript(
                                    "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return '1';})()",
                                ) {
                                    val done = AtomicBoolean(false)
                                    fun finish() { if (done.compareAndSet(false, true)) nudgeLatch.countDown() }
                                    runCatching { wv.invalidate() }
                                    postMainDelayed(200L) { finish() }
                                    try {
                                        wv.postVisualStateCallback(
                                            visualStateSeq.incrementAndGet(),
                                            object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) { finish() }
                                            },
                                        )
                                    } catch (_: Throwable) {
                                        finish()
                                    }
                                }
                            }
                            nudgeLatch.await(400L, TimeUnit.MILLISECONDS)
                            if (oesSync.awaitFrameAfter(nudgeBaseSeq, 200L) { released.get() || renderProcessDead.get() }) {
                                oesSync.consumeLatestAll {
                                    runCatching {
                                        surfaceTexture.updateTexImage()
                                        surfaceTexture.getTransformMatrix(stMatrix)
                                    }
                                }
                            }
                        }
                        hasRenderedOverlayFrame = true
                    } else {
                        waitJsFrame(timeOffsetMs.toDouble())
                        lastSeekMs = timeOffsetMs
                        if (staticSinglePaint) {
                            staticPainted = true
                        }
                    }
                    publishTelemetry()
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    msgChannel.close()
                    oesSync.wakeAll()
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

                private fun buildLocalSeekBatchScript(
                    startFrame: Int,
                    frameCount: Int,
                    exactSingleMs: Double?,
                    forceRepaint: Boolean,
                ): String {
                    val forceLit = if (forceRepaint) "true" else "false"
                    val nudge = if (!hasRenderedOverlayFrame || forceRepaint) {
                        "if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();"
                    } else {
                        ""
                    }
                    return if (atlasLayout.isTiled) {
                        val safeCount = frameCount.coerceAtLeast(1)
                        val lastIdx = startFrame + safeCount - 1
                        val lastMs = StudioTileAtlas.frameTimeMs(lastIdx, safeFps, timeOffsetMs)
                        val arrLit = (0 until atlasLayout.batchSize).joinToString(
                            prefix = "[",
                            postfix = "]",
                            separator = ",",
                        ) { i ->
                            val t = if (i < safeCount) {
                                exactSingleMs ?: StudioTileAtlas.frameTimeMs(startFrame + i, safeFps, timeOffsetMs)
                            } else {
                                exactSingleMs ?: lastMs
                            }
                            String.format(java.util.Locale.US, "%.3f", t)
                        }
                        "(function(){${nudge}return window.__piStudioSeekBatch?window.__piStudioSeekBatch($arrLit,$forceLit):'0';})()"
                    } else {
                        val t = exactSingleMs ?: StudioTileAtlas.frameTimeMs(startFrame, safeFps, timeOffsetMs)
                        val tLit = String.format(java.util.Locale.US, "%.3f", t)
                        "(function(){${nudge}return window.__piStudioSeek?window.__piStudioSeek($tLit,$forceLit):'1';})()"
                    }
                }

                private fun startLocalBatchAsync(
                    startFrame: Int,
                    frameCount: Int,
                    exactSingleMs: Double?,
                    forceRepaint: Boolean,
                ): LocalBatchState {
                    val safeCount = frameCount.coerceAtLeast(1)
                    val batchTimesMs = DoubleArray(safeCount) { i ->
                        exactSingleMs ?: StudioTileAtlas.frameTimeMs(startFrame + i, safeFps, timeOffsetMs)
                    }
                    val baselineSeq = oesSync.currentProducedSeq()
                    val state = LocalBatchState(
                        startFrame = startFrame,
                        frameCount = safeCount,
                        batchTimesMs = batchTimesMs,
                        baselineSeq = baselineSeq,
                    )
                    val wv = webViewRef.get()
                    if (released.get() || renderProcessDead.get() || wv == null) {
                        if (renderProcessDead.get() || wv == null) {
                            state.error = IllegalStateException("WebView unavailable for batch at frame $startFrame")
                        }
                        state.doneLatch.countDown()
                        return state
                    }
                    val needsNudge = !hasRenderedOverlayFrame || forceRepaint
                    val js = if (needsNudge) buildLocalSeekBatchScript(startFrame, frameCount, exactSingleMs, forceRepaint) else ""
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            if (renderProcessDead.get()) {
                                state.error = IllegalStateException("WebView render process exited at frame $startFrame")
                            }
                            state.doneLatch.countDown()
                            return@postMainDelayed
                        }
                        val onSeekResult: (String?) -> Unit = onSeek@{ rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                if (renderProcessDead.get()) {
                                    state.error = IllegalStateException("WebView render process exited at frame $startFrame")
                                }
                                state.doneLatch.countDown()
                                return@onSeek
                            }
                            if (rawRes != null && rawRes.startsWith("ERR:")) {
                                state.error = IllegalStateException(rawRes.removePrefix("ERR:"))
                                state.doneLatch.countDown()
                                return@onSeek
                            }
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            if (atlasLayout.isTiled && cleaned == "0") {
                                wv.evaluateJavascript("window.__piBatchError || 'Atlas batch seek failed'") { errRaw ->
                                    state.error = IllegalStateException(
                                        errRaw?.trim()?.removeSurrounding("\"") ?: "Atlas batch seek failed at frame $startFrame",
                                    )
                                    state.doneLatch.countDown()
                                }
                                return@onSeek
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            state.videoTransform = directive.videoTransform
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && !forceRepaint) {
                                state.unchanged = true
                                state.doneLatch.countDown()
                                return@onSeek
                            }
                            fun commitHw() {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        state.error = IllegalStateException("WebView render process exited at frame $startFrame")
                                    }
                                    state.doneLatch.countDown()
                                    return
                                }
                                val committed = AtomicBoolean(false)
                                fun onCommitted() {
                                    if (committed.compareAndSet(false, true)) {
                                        state.doneLatch.countDown()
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
                            if (directive.statusCode != 2) {
                                commitHw()
                            } else {
                                var tries = 0
                                fun pollAsync() {
                                    if (released.get() || renderProcessDead.get()) {
                                        if (renderProcessDead.get()) {
                                            state.error = IllegalStateException("WebView exited during async batch at frame $startFrame")
                                        }
                                        state.doneLatch.countDown()
                                        return
                                    }
                                    if (tries >= 2500) {
                                        state.error = IllegalStateException("Async hf-seek waitUntil() timed out after 5s at frame $startFrame")
                                        state.doneLatch.countDown()
                                        return
                                    }
                                    tries++
                                    msgChannel.pollPending(wv) { doneStr ->
                                        if (doneStr?.contains("1") == true) {
                                            commitHw()
                                        } else {
                                            postMainDelayed(2L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(2L) { pollAsync() }
                            }
                        }
                        if (needsNudge) {
                            wv.evaluateJavascript(js, onSeekResult)
                        } else if (atlasLayout.isTiled) {
                            val padTimes = DoubleArray(atlasLayout.batchSize) { i ->
                                if (i < batchTimesMs.size) batchTimesMs[i] else batchTimesMs.last()
                            }
                            msgChannel.seekBatch(wv, padTimes, forceRepaint = false, onResult = onSeekResult)
                        } else {
                            msgChannel.seek(wv, batchTimesMs[0], forceRepaint = false, onResult = onSeekResult)
                        }
                    }
                    return state
                }

                private fun awaitAndLatchLocalBatch(state: LocalBatchState, waitBudgetMs: Long = 200L) {
                    val jsCompleted = state.doneLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    state.error?.let { err ->
                        throw VideoFrameProcessingException("WebView batch seek failed at frame ${state.startFrame}: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView batch seek timed out after 6s at frame ${state.startFrame}")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after batch at frame ${state.startFrame}")
                    }
                    state.videoTransform?.let { currentVideoTransform = it }
                    if (!state.unchanged) {
                        oesSync.awaitFrameAfter(state.baselineSeq, waitBudgetMs) {
                            released.get() || renderProcessDead.get()
                        }
                        oesSync.consumeLatestAll {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                            }
                        }
                        hasRenderedOverlayFrame = true
                    }
                }

                private fun waitJsFrame(targetMs: Double) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMs}ms")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during frame seek at ${targetMs}ms")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val baselineSeq = if (!useBitmapAlphaOverlay) {
                        // Drain any stale OES frame on the GL thread BEFORE issuing next seek
                        oesSync.drainPending {
                            runCatching { surfaceTexture.updateTexImage() }
                        }
                    } else {
                        0L
                    }
                    val tLit = String.format(java.util.Locale.US, "%.3f", targetMs)
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val needsNudge = !hasRenderedOverlayFrame && !useBitmapAlphaOverlay
                        val onSeekResult: (String?) -> Unit = onSeek@{ rawRes ->
                            if (rawRes != null && rawRes.startsWith("ERR:")) {
                                frameError.compareAndSet(null, IllegalStateException(rawRes.removePrefix("ERR:")))
                                jsLatch.countDown()
                                return@onSeek
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            directive.videoTransform?.let { currentVideoTransform = it }
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (overlayTexUploadedW > 0 || !useBitmapAlphaOverlay)) {
                                // Overlay DOM/animations did not change since previous frame — zero-cost GPU reuse!
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@onSeek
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
                                    // Hardware VirtualDisplay: pump HWUI draw immediately, then wait for
                                    // Chromium compositor commit via official WebView.postVisualStateCallback
                                    // (with 150ms watchdog). Never clear OesFrameSync here — a frame that
                                    // arrived before onComplete() is the freshly committed frame for baselineSeq.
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
                                    if (tries >= 1250) {
                                        frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async hf-seek waitUntil() timed out after 5s at ${targetMs}ms"),
                                        )
                                        jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    msgChannel.pollPending(wv) { doneStr ->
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
                        if (needsNudge) {
                            wv.evaluateJavascript(
                                "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return window.__piStudioSeek?window.__piStudioSeek($tLit):'1';})()",
                                onSeekResult,
                            )
                        } else {
                            msgChannel.seek(wv, targetMs, forceRepaint = false, onResult = onSeekResult)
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
                        val waitBudgetMs = if (!hasRenderedOverlayFrame) 1500L else 200L
                        oesSync.awaitFrameAfter(baselineSeq, waitBudgetMs) {
                            released.get() || renderProcessDead.get()
                        }
                        oesSync.consumeLatestAll {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                            }
                        }
                        hasRenderedOverlayFrame = true
                    }
                }

                private fun drawQuad(
                    inputTexId: Int,
                    overlayOesTexId: Int,
                    matrix: FloatArray,
                    tileBounds: FloatArray,
                    alpha: Float,
                ) {
                    try {
                        program.use()
                        if (usingOpaqueProgram) {
                            program.setSamplerTexIdUniform("uOverlaySampler", overlayOesTexId, 0)
                            program.setFloatsUniform("uOverlayMatrix", matrix)
                            program.setFloatsUniform("uTileBounds", tileBounds)
                        } else {
                            val vt = currentVideoTransform
                            if (vt.hasTransformOrClip || vt.hasColorFilter || vt.blurPx >= 0.25f) {
                                videoDomFxFrames++
                            }
                            val texelAndFlags = floatArrayOf(
                                1f / renderW.coerceAtLeast(1).toFloat(),
                                1f / renderH.coerceAtLeast(1).toFloat(),
                                if (vt.hasTransformOrClip) 1f else 0f,
                                if (vt.hasColorFilter) 1f else 0f,
                            )
                            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            program.setSamplerTexIdUniform("uOverlaySampler", overlayOesTexId, 1)
                            program.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
                            program.setFloatsUniform("uOverlayMatrix", matrix)
                            program.setFloatUniform("uOverlayAlpha", alpha)
                            program.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
                            program.setFloatsUniform("uVideoInvRow0", vt.invRow0)
                            program.setFloatsUniform("uVideoInvRow1", vt.invRow1)
                            program.setFloatsUniform("uVideoInvRow2", vt.invRow2)
                            program.setFloatsUniform("uVideoClipRect", vt.clipRect)
                            program.setFloatsUniform("uVideoColorRow0", vt.colorRow0)
                            program.setFloatsUniform("uVideoColorRow1", vt.colorRow1)
                            program.setFloatsUniform("uVideoColorRow2", vt.colorRow2)
                            program.setFloatsUniform("uVideoBgAndMeta", bgRgbNorm)
                            program.setFloatsUniform("uVideoTexelAndFlags", texelAndFlags)
                        }
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }
                }

                private fun matchesPlannedTime(
                    batch: LocalBatchState,
                    tileIdx: Int,
                    globalMsExact: Double,
                ): Boolean {
                    if (tileIdx !in batch.batchTimesMs.indices) return false
                    return abs(globalMsExact - batch.batchTimesMs[tileIdx]) <= StudioTileAtlas.frameMatchToleranceMs(safeFps)
                }

                private fun recordSteadyBatchFinished(batchFrameCount: Int, currentFrameIdx: Int) {
                    if (batchFrameCount <= 0) return
                    val now = System.nanoTime()
                    if (steadyWindowStartNs == 0L) {
                        steadyWindowStartNs = now
                        steadyWindowFrames = 0
                        return
                    }
                    steadyWindowFrames += batchFrameCount
                    val minWindow = max(4, atlasLayout.batchSize)
                    if (steadyWindowFrames >= minWindow) {
                        val elapsedMs = (now - steadyWindowStartNs).toDouble() / 1_000_000.0
                        val sampleMsPerFrame = elapsedMs / steadyWindowFrames.toDouble()
                        ewmaMsPerFrame = if (ewmaMsPerFrame <= 0.0) {
                            sampleMsPerFrame
                        } else {
                            0.45 * sampleMsPerFrame + 0.55 * ewmaMsPerFrame
                        }
                        steadyWindowStartNs = now
                        steadyWindowFrames = 0
                        remotePool?.onThroughputSample(
                            ewmaMsPerFrame = ewmaMsPerFrame,
                            remainingFrames = (effectiveTotalFrames - currentFrameIdx - 1).coerceAtLeast(0),
                        )
                    }
                }

                private fun maybeScheduleLocalPrefetch() {
                    if (inFlightLocalBatch != null) return
                    val pool = remotePool
                    val start: Int
                    val count: Int
                    if (pool != null) {
                        val claimed = pool.claimNextLocalBatch(atlasLayout.batchSize) ?: return
                        start = claimed.first
                        count = claimed.last - claimed.first + 1
                    } else {
                        start = nextLocalSeqCursor
                        if (effectiveTotalFrames > 0 && start >= effectiveTotalFrames) return
                        count = if (effectiveTotalFrames > 0) {
                            min(atlasLayout.batchSize, effectiveTotalFrames - start)
                        } else {
                            atlasLayout.batchSize
                        }
                        if (count <= 0) return
                        nextLocalSeqCursor = start + count
                    }
                    lastBatchKickNs = System.nanoTime()
                    inFlightLocalBatch = startLocalBatchAsync(
                        startFrame = start,
                        frameCount = count,
                        exactSingleMs = null,
                        forceRepaint = false,
                    )
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMsExact = (presentationTimeUs.toDouble() / 1000.0).coerceAtLeast(0.0)
                    val localMs = localMsExact.toLong()
                    val globalMsExact = localMsExact + timeOffsetMs.toDouble()
                    when {
                        !useBitmapAlphaOverlay && !transparentBackground && !staticSinglePaint ->
                            drawOpaqueCfrFrame(inputTexId, presentationTimeUs, globalMsExact)
                        !useBitmapAlphaOverlay && transparentBackground && !staticSinglePaint ->
                            drawTransparentVideoOverlayFrame(inputTexId, globalMsExact)
                        else ->
                            drawSoftwareOrStaticFrame(inputTexId, localMs, globalMsExact)
                    }
                }

                // Branch 2A: Pure opaque HTML CFR — Tile Atlas + Remote Surface Pool + depth-1 prefetch.
                private fun drawOpaqueCfrFrame(
                    inputTexId: Int,
                    presentationTimeUs: Long,
                    globalMsExact: Double,
                ) {
                    val frameIdx = kotlin.math.round((presentationTimeUs.toDouble() / 1_000_000.0) * safeFps).toInt().coerceAtLeast(0)

                    // Start steady-state clock strictly after Batch 0 so prime warmup never biases EWMA.
                    if (steadyWindowStartNs == 0L && frameIdx >= batch0EndFrame) {
                        steadyWindowStartNs = System.nanoTime()
                        steadyWindowFrames = 0
                    }

                    // 1. Active remote peer batch (R1/R2) — keep R0 prefetching in parallel!
                    val curRemote = activeRemoteBatch
                    if (curRemote != null && frameIdx >= curRemote.startFrame && frameIdx < curRemote.startFrame + curRemote.frameCount) {
                        activeLocalBatch = null
                        maybeScheduleLocalPrefetch()
                        val tileIdx = frameIdx - curRemote.startFrame
                        val uv = StudioTileAtlas.computeTileUvBounds(curRemote.slot.layout, tileIdx)
                        drawQuad(inputTexId, curRemote.slot.oesTexId, curRemote.slot.stMatrix, uv, 1f)
                        if (frameIdx == curRemote.startFrame + curRemote.frameCount - 1) {
                            activeRemoteBatch = null
                            remotePool?.onRemoteBatchConsumed(curRemote)
                            recordSteadyBatchFinished(curRemote.frameCount, frameIdx)
                        }
                        return
                    }

                    // 2. Active local batch (R0) — verify planned timestamp for VFR safety.
                    val curLocal = activeLocalBatch
                    if (curLocal != null && frameIdx >= curLocal.startFrame && frameIdx < curLocal.startFrame + curLocal.frameCount) {
                        val tileIdx = frameIdx - curLocal.startFrame
                        if (matchesPlannedTime(curLocal, tileIdx, globalMsExact)) {
                            if (tileIdx == 0) {
                                maybeScheduleLocalPrefetch()
                            }
                            val uv = StudioTileAtlas.computeTileUvBounds(atlasLayout, tileIdx)
                            drawQuad(inputTexId, oesTexId, stMatrix, uv, 1f)
                            if (tileIdx == curLocal.frameCount - 1) {
                                activeLocalBatch = null
                                if (curLocal.startFrame >= batch0EndFrame) {
                                    recordSteadyBatchFinished(curLocal.frameCount, frameIdx)
                                } else {
                                    steadyWindowStartNs = System.nanoTime()
                                    steadyWindowFrames = 0
                                }
                            }
                            return
                        }
                        activeLocalBatch = null
                    }

                    // 3. Transition to next batch (remote work-stolen OR local prefetched OR synchronous fallback)
                    val pendingRemote = remotePool?.findInFlightBatchStartingAt(frameIdx)
                    if (pendingRemote != null && remotePool?.awaitAndLatchRemoteBatch(pendingRemote) == true) {
                        activeLocalBatch = null
                        maybeScheduleLocalPrefetch()
                        val uv = StudioTileAtlas.computeTileUvBounds(pendingRemote.slot.layout, 0)
                        drawQuad(inputTexId, pendingRemote.slot.oesTexId, pendingRemote.slot.stMatrix, uv, 1f)
                        if (pendingRemote.frameCount > 1) {
                            activeRemoteBatch = pendingRemote
                        } else {
                            remotePool?.onRemoteBatchConsumed(pendingRemote)
                            recordSteadyBatchFinished(1, frameIdx)
                        }
                        return
                    }

                    val inflight = inFlightLocalBatch
                    val nextLocal: LocalBatchState
                    val inflightOffset = if (inflight != null) frameIdx - inflight.startFrame else -1
                    if (
                        inflight != null &&
                        inflightOffset in 0 until inflight.frameCount &&
                        matchesPlannedTime(inflight, inflightOffset, globalMsExact)
                    ) {
                        inFlightLocalBatch = null
                        awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                        nextLocal = inflight
                    } else {
                        var requeuedFuture = false
                        if (inflight != null) {
                            inFlightLocalBatch = null
                            awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                            if (inflight.startFrame > frameIdx) {
                                if (remotePool != null) {
                                    remotePool?.requeueLocalBatch(inflight.startFrame, inflight.frameCount)
                                } else {
                                    requeuedFuture = true
                                }
                            }
                        }
                        val fallbackCount = remotePool?.maxLocalFallbackSpan(frameIdx, atlasLayout.batchSize)
                            ?: if (effectiveTotalFrames > frameIdx) {
                                min(atlasLayout.batchSize, effectiveTotalFrames - frameIdx)
                            } else {
                                1
                            }
                        val safeCount = fallbackCount.coerceAtLeast(1)
                        if (remotePool == null) {
                            nextLocalSeqCursor = if (requeuedFuture) {
                                frameIdx + safeCount
                            } else {
                                maxOf(nextLocalSeqCursor, frameIdx + safeCount)
                            }
                        }
                        val exactOverride = if (safeCount == 1 && !atlasLayout.isTiled) globalMsExact else null
                        lastBatchKickNs = System.nanoTime()
                        nextLocal = startLocalBatchAsync(
                            startFrame = frameIdx,
                            frameCount = safeCount,
                            exactSingleMs = exactOverride,
                            forceRepaint = false,
                        )
                        awaitAndLatchLocalBatch(nextLocal, waitBudgetMs = 200L)
                    }
                    if (lastBatchKickNs > 0L) {
                        boostSession.reportWorkDurationNs(
                            (System.nanoTime() - lastBatchKickNs) / nextLocal.frameCount.coerceAtLeast(1).toLong(),
                        )
                    }
                    activeLocalBatch = nextLocal
                    val tileIdx = (frameIdx - nextLocal.startFrame).coerceIn(0, nextLocal.frameCount - 1)
                    val uv = StudioTileAtlas.computeTileUvBounds(atlasLayout, tileIdx)
                    if (tileIdx == 0 && nextLocal.frameCount > 1) {
                        maybeScheduleLocalPrefetch()
                    }
                    drawQuad(inputTexId, oesTexId, stMatrix, uv, 1f)
                    if (tileIdx == nextLocal.frameCount - 1) {
                        activeLocalBatch = null
                        if (nextLocal.startFrame >= batch0EndFrame) {
                            recordSteadyBatchFinished(nextLocal.frameCount, frameIdx)
                        }
                        maybeScheduleLocalPrefetch()
                    }
                }

                // Branch 2B: Hardware transparent <video> + HTML overlay (isolated state + exact PTS schedule / observed-dt fallback).
                private fun drawTransparentVideoOverlayFrame(
                    inputTexId: Int,
                    globalMsExact: Double,
                ) {
                    val activeSchedule = if (!ptsScheduleDisabled) videoPtsSchedule else null
                    val cur0 = overlayPrimeBatch
                    if (cur0 != null) {
                        overlayPrimeBatch = null
                        if (abs(globalMsExact - cur0.batchTimesMs[0]) <= 0.5) {
                            lastOverlayRenderedMs = globalMsExact
                            cadencePredictor.recordFrame(globalMsExact, 0.0, unchanged = true)
                            drawQuad(inputTexId, oesTexId, stMatrix, fullUvBounds, 1f)
                            return
                        }
                    }

                    var missedPrefetch = false
                    val inflight = inFlightOverlayPrefetch
                    if (inflight != null) {
                        inFlightOverlayPrefetch = null
                        val matched = if (activeSchedule != null) {
                            activeSchedule.matchesExact(globalMsExact, inflight.batchTimesMs[0])
                        } else {
                            cadencePredictor.matchesPrediction(globalMsExact, inflight.batchTimesMs[0])
                        }
                        if (matched) {
                            if (activeSchedule != null) {
                                ptsScheduleHits++
                            } else {
                                cadencePredictor.onPrefetchHit()
                            }
                            val t0 = System.nanoTime()
                            awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                            val finishNs = System.nanoTime()
                            // Measure total end-to-end render time from prefetch kick, not just leftover wait time.
                            val totalRenderNs = if (overlayKickNs > 0L) {
                                (finishNs - overlayKickNs).coerceAtLeast(0L)
                            } else {
                                (finishNs - t0).coerceAtLeast(0L)
                            }
                            val totalRenderMs = totalRenderNs.toDouble() / 1_000_000.0
                            if (!inflight.unchanged) {
                                boostSession.reportWorkDurationNs(totalRenderNs)
                            }
                            lastOverlayRenderedMs = globalMsExact
                            cadencePredictor.recordFrame(
                                globalMsExact = globalMsExact,
                                renderDurationMs = if (inflight.unchanged) 0.0 else totalRenderMs,
                                unchanged = inflight.unchanged,
                            )
                            drawQuad(inputTexId, oesTexId, stMatrix, fullUvBounds, 1f)
                            if (!inflight.unchanged) {
                                val nextMs = activeSchedule?.nextAfter(globalMsExact)
                                    ?: cadencePredictor.predictNextTargetMs(globalMsExact)
                                if (nextMs != null && nextMs > globalMsExact + 0.5) {
                                    overlayKickNs = System.nanoTime()
                                    inFlightOverlayPrefetch = startLocalBatchAsync(
                                        startFrame = 0,
                                        frameCount = 1,
                                        exactSingleMs = nextMs,
                                        forceRepaint = false,
                                    )
                                }
                            }
                            return
                        } else {
                            missedPrefetch = true
                            if (activeSchedule != null) {
                                ptsScheduleMisses++
                                if (ptsScheduleMisses >= 4 && ptsScheduleHits < ptsScheduleMisses * 2) {
                                    ptsScheduleDisabled = true
                                }
                            } else {
                                cadencePredictor.onPrefetchMiss()
                            }
                            // Drain cleanly so WebView JS queue stays serialized before exact-timestamp seek.
                            awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                        }
                    }

                    if (hasRenderedOverlayFrame && !lastOverlayRenderedMs.isNaN() && abs(globalMsExact - lastOverlayRenderedMs) <= 0.05) {
                        drawQuad(inputTexId, oesTexId, stMatrix, fullUvBounds, 1f)
                        return
                    }

                    oesSync.drainPending {
                        runCatching { surfaceTexture.updateTexImage() }
                    }
                    val startNs = System.nanoTime()
                    val batch = startLocalBatchAsync(
                        startFrame = 0,
                        frameCount = 1,
                        exactSingleMs = globalMsExact,
                        forceRepaint = false,
                    )
                    awaitAndLatchLocalBatch(batch, waitBudgetMs = 200L)
                    val elapsedNs = System.nanoTime() - startNs
                    val elapsedMs = elapsedNs.toDouble() / 1_000_000.0
                    if (!batch.unchanged) {
                        boostSession.reportWorkDurationNs(elapsedNs)
                    }
                    lastOverlayRenderedMs = globalMsExact
                    cadencePredictor.recordFrame(
                        globalMsExact = globalMsExact,
                        renderDurationMs = if (batch.unchanged) 0.0 else elapsedMs,
                        unchanged = batch.unchanged,
                    )
                    drawQuad(inputTexId, oesTexId, stMatrix, fullUvBounds, 1f)
                    if (!batch.unchanged && !missedPrefetch) {
                        val nextSchedule = if (!ptsScheduleDisabled) videoPtsSchedule else null
                        val nextMs = nextSchedule?.nextAfter(globalMsExact)
                            ?: cadencePredictor.predictNextTargetMs(globalMsExact)
                        if (nextMs != null && nextMs > globalMsExact + 0.5) {
                            overlayKickNs = System.nanoTime()
                            inFlightOverlayPrefetch = startLocalBatchAsync(
                                startFrame = 0,
                                frameCount = 1,
                                exactSingleMs = nextMs,
                                forceRepaint = false,
                            )
                        }
                    }
                }

                // Branch 2C: Software bitmap alpha overlay or static single-paint path.
                private fun drawSoftwareOrStaticFrame(
                    inputTexId: Int,
                    localMs: Long,
                    globalMsExact: Double,
                ) {
                    if (staticSinglePaint) {
                        if (!staticPainted) {
                            waitJsFrame(globalMsExact)
                            staticPainted = true
                        }
                    } else if (localMs + timeOffsetMs != lastSeekMs) {
                        waitJsFrame(globalMsExact)
                        lastSeekMs = localMs + timeOffsetMs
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
                    drawQuad(inputTexId, oesTexId, stMatrix, fullUvBounds, alpha)
                }

                override fun release() {
                    publishTelemetry()
                    super.release()
                    runCatching { remotePool?.releaseOnGlThread() }
                    remotePool = null
                    runCatching { boostSession.close() }
                    boostSession = StudioRenderBoost.BoostSession.NO_OP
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
        val videoTransform: StudioVideoDomBridge.VideoGpuTransformState? = null,
    )

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val cleaned = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (cleaned.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        val sep = cleaned.indexOf("|V:")
        val head = if (sep >= 0) cleaned.substring(0, sep) else cleaned
        val videoTransform = if (sep >= 0) {
            StudioVideoDomBridge.parseVideoTransformPayload(cleaned.substring(sep + 3), totalHeight)
        } else {
            null
        }
        if (!head.contains(':')) {
            val code = head.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, videoTransform)
        }
        val parts = head.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, videoTransform)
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
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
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
        val scaleCss = if (abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002) {
            "transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
        } else {
            ""
        }
        val transparentBgFlag = if (transparentBg) "true" else "false"
        val reportDirtyBandFlag = if (reportDirtyBand) "true" else "false"
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0!important;padding:0!important;width:${renderW}px!important;height:${renderH}px!important;overflow:hidden!important;$bgCss}
body{margin:0!important;padding:0!important;width:${authoredW}px!important;height:${authoredH}px!important;overflow:hidden!important;$bgCss$scaleCss}
${willChangeRule}${transparentOverlayRules}.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
<script data-pi-studio-shim="1">
(function(){
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piRenderW = $renderW;
  var __piRenderH = $renderH;
  var __piAuthoredW = $authoredW;
  var __piAuthoredH = $authoredH;
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piChildListRev = 0;
  var __piClipStructRev = 0;
  var __piSyncingClips = false;
  var __piTimedClipCacheRev = -1;
  var __piTimedClipCache = null;
  var __piImperativeCacheRev = -1;
  var __piImperativeCached = false;
  var __piPureVideoCacheRev = -1;
  var __piPureVideoSet = (typeof WeakSet === 'function') ? new WeakSet() : null;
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
  var __piNudgeTick = 0;
  function __piBounded(p, ms){
    return Promise.race([
      Promise.resolve(p).catch(function(){}),
      new Promise(function(resolve){ setTimeout(resolve, ms); })
    ]);
  }
  function __piDecodeImg(im, ms, force){
    if (!im) return null;
    var srcKey = String(im.currentSrc || im.getAttribute('src') || '');
    if (!srcKey) return null;
    if (!force && im.__piDecodedSrc === srcKey && im.complete && im.naturalWidth > 0) return null;
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    p.then(function(){
      try {
        if (im.complete && im.naturalWidth > 0) {
          im.__piDecodedSrc = srcKey;
          if (__piDecodedImgs) __piDecodedImgs.add(im);
        }
      } catch(_){}
    });
    return p;
  }
  function __piPulseCompositor(){
    try {
      if (__piReportDirtyBand || window !== window.top) return;
      var el = document.getElementById('__pi_viz_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
    } catch(_){}
  }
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
      var imgs = document.images;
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
  function syncTimedClips(sec){
    var sig = '';
    try {
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      var cached = __piTimedClipCache;
      if (!__piDomObserver || __piTimedClipCacheRev !== __piClipStructRev || !cached) {
        var nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration]');
        var root = document.querySelector('[data-composition-id]');
        var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
        var parsed = [];
        for (var i = 0; i < nodes.length; i++) {
          var el = nodes[i];
          if (el === root || el.hasAttribute('data-composition-id')) continue;
          var startSec = parseSec(el.getAttribute('data-start'));
          if (startSec === null) startSec = 0;
          var durSec = parseSec(el.getAttribute('data-duration'));
          var endSec = parseSec(el.getAttribute('data-end'));
          if (endSec === null && durSec !== null) endSec = startSec + durSec;
          parsed.push({ el: el, startSec: startSec, endSec: endSec });
        }
        cached = { totalDur: totalDur, entries: parsed };
        if (__piDomObserver) {
          __piTimedClipCache = cached;
          __piTimedClipCacheRev = __piClipStructRev;
        }
      }
      var entries = cached.entries;
      if (!entries || entries.length === 0) return '';
      var totalDurCached = cached.totalDur;
      var activeCount = 0;
      var activeFlags = new Array(entries.length);
      for (var j = 0; j < entries.length; j++) {
        var entry = entries[j];
        var active = (sec >= entry.startSec - 0.0005) && (entry.endSec === null || sec < entry.endSec - 0.0005);
        if (active) activeCount++;
        activeFlags[j] = active;
      }
      if (activeCount === 0 && totalDurCached !== null && sec >= totalDurCached - 0.05) {
        for (var m = 0; m < entries.length; m++) {
          var e = entries[m];
          if (e.endSec !== null && Math.abs(e.endSec - totalDurCached) < 0.05) {
            activeFlags[m] = true;
          }
        }
      }
      __piSyncingClips = true;
      try {
        for (var k = 0; k < entries.length; k++) {
          var item = entries[k];
          var isAct = activeFlags[k];
          sig += isAct ? '1' : '0';
          var isHidden = item.el.classList.contains('pi-hf-clip-hidden');
          if (isAct && isHidden) {
            item.el.classList.remove('pi-hf-clip-hidden');
          } else if (!isAct && !isHidden) {
            item.el.classList.add('pi-hf-clip-hidden');
          }
        }
        if (__piDomObserver) drainDomMutations(__piDomObserver.takeRecords());
      } finally {
        __piSyncingClips = false;
      }
    } catch(e){}
    return sig;
  }
  function hasOwnVisiblePaint(el){
    try {
      var tag = el.tagName;
      if (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS' || tag === 'HR' || tag === 'INPUT' || tag === 'BUTTON' || tag === 'TABLE') return true;
      var cs = window.getComputedStyle(el);
      if (!cs) return false;
      if (parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) return true;
      if (cs.boxShadow && cs.boxShadow !== 'none') return true;
      var bg = cs.backgroundColor;
      if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return true;
      if (cs.backgroundImage && cs.backgroundImage !== 'none') return true;
      var bef = window.getComputedStyle(el, '::before');
      var aft = window.getComputedStyle(el, '::after');
      if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) return true;
      for (var c = el.firstChild; c; c = c.nextSibling) {
        if (c.nodeType === 3 && c.nodeValue && c.nodeValue.trim().length > 0) return true;
      }
      return false;
    } catch(e) {
      return true;
    }
  }
  function isSubtreePureVideo(el, set){
    if (!el || el.nodeType !== 1) return true;
    var tag = el.tagName;
    if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE' || tag === 'SCRIPT' || tag === 'STYLE') return true;
    if (set && set.has(el)) return true;
    if (hasOwnVisiblePaint(el)) return false;
    for (var ch = el.firstChild; ch; ch = ch.nextSibling) {
      if (ch.nodeType === 3) {
        if (ch.nodeValue && ch.nodeValue.trim().length > 0) return false;
      } else if (ch.nodeType === 1) {
        if (!isSubtreePureVideo(ch, set)) return false;
      }
    }
    return true;
  }
  function rebuildPureVideoNodes(){
    var set = (typeof WeakSet === 'function') ? new WeakSet() : null;
    __piPureVideoSet = set;
    __piPureVideoCacheRev = __piChildListRev + __piClipStructRev * 1048576;
    if (!__piTransparentBg || !set) return;
    try {
      var vids = document.querySelectorAll('video');
      for (var i = 0; i < vids.length; i++) {
        var v = vids[i];
        set.add(v);
        var cur = v.parentElement;
        while (cur && cur !== document.body && cur !== document.documentElement) {
          if (set.has(cur)) break;
          if (!isSubtreePureVideo(cur, set)) break;
          set.add(cur);
          cur = cur.parentElement;
        }
      }
    } catch(e){}
  }
  function isPureVideoOnlyNode(el){
    if (!__piTransparentBg || !el || el.nodeType !== 1) return false;
    if (el.tagName === 'VIDEO') return true;
    var revKey = __piChildListRev + __piClipStructRev * 1048576;
    if (__piPureVideoCacheRev !== revKey || !__piPureVideoSet) {
      rebuildPureVideoNodes();
    }
    return Boolean(__piPureVideoSet && __piPureVideoSet.has(el));
  }
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.target && rec.target.id === '__pi_viz_nudge') continue;
      if (rec.type === 'attributes') {
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
        var an = rec.attributeName;
        if (!__piSyncingClips) {
          if (an === 'data-start' || an === 'data-duration' || an === 'data-end' || an === 'data-clip-id' || an === 'data-scene-id' || an === 'data-composition-id' || an === 'class') {
            __piClipStructRev++;
          }
        }
        if (__piTransparentBg && an === 'style' && isPureVideoOnlyNode(rec.target)) {
          continue;
        }
        effectiveChanges++;
      } else if (rec.type === 'characterData') {
        if (rec.target && rec.target.nodeValue === rec.oldValue) continue;
        effectiveChanges++;
      } else {
        var added = rec.addedNodes;
        var removed = rec.removedNodes;
        if ((!added || added.length === 0) && (!removed || removed.length === 0)) continue;
        effectiveChanges++;
        __piChildListRev++;
        __piClipStructRev++;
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
  function computeVisualFrameSig(clipSig, cachedAnims){
    try {
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      // Never skip when imperative pixel buffers, SMIL/Lottie/Anime, or registered frame sources are present
      var hasImperative = false;
      if (__piDomObserver && __piImperativeCacheRev === __piChildListRev) {
        hasImperative = __piImperativeCached;
      } else {
        hasImperative = Boolean(document.querySelector('canvas, animate, animateTransform, animateMotion'));
        if (__piDomObserver) {
          __piImperativeCached = hasImperative;
          __piImperativeCacheRev = __piChildListRev;
        }
      }
      if (hasImperative) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      var parts = [clipSig, String(__piDomRev)];
      var anims = cachedAnims || (document.getAnimations ? document.getAnimations() : null);
      if (anims) {
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          var tgt = a.effect && a.effect.target;
          if (__piTransparentBg && tgt && isPureVideoOnlyNode(tgt)) continue;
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
  function __piParseOriginPair(raw, defX, defY){
    if (!raw) return [defX, defY];
    var toks = String(raw).trim().split(/\s+/);
    var ox = parseFloat(toks[0]);
    var oy = toks.length > 1 ? parseFloat(toks[1]) : defY;
    return [isFinite(ox) ? ox : defX, isFinite(oy) ? oy : defY];
  }
  function __piParseInsetPx(tok, dimPx){
    if (!tok) return 0;
    var s = String(tok).trim().toLowerCase();
    var v = parseFloat(s);
    if (!isFinite(v)) return 0;
    if (s.slice(-1) === '%') return (v / 100.0) * dimPx;
    return v;
  }
  function __piParseAngleDeg(tok){
    if (!tok) return 0;
    var s = String(tok).trim().toLowerCase();
    var v = parseFloat(s);
    if (!isFinite(v)) return 0;
    if (s.slice(-4) === 'turn') return v * 360.0;
    if (s.slice(-4) === 'grad') return v * 0.9;
    if (s.slice(-3) === 'rad') return v * (180.0 / Math.PI);
    return v;
  }
  function __piBuildElementTransformMatrix(cs, elW, elH){
    var hasInd = (cs.translate && cs.translate !== 'none') ||
      (cs.rotate && cs.rotate !== 'none') ||
      (cs.scale && cs.scale !== 'none');
    var hasTr = Boolean(cs.transform && cs.transform !== 'none');
    if (!hasInd && !hasTr) return null;
    // W3C CSS Transforms Level 2 exact composition order: translate * rotate * scale * transform
    var localM = new DOMMatrix();
    if (cs.translate && cs.translate !== 'none') {
      var tt = String(cs.translate).trim().split(/\s+/);
      var tx = __piParseInsetPx(tt[0], elW);
      var ty = tt.length > 1 ? __piParseInsetPx(tt[1], elH) : 0;
      var tz = tt.length > 2 ? (parseFloat(tt[2]) || 0) : 0;
      if (tx !== 0 || ty !== 0 || tz !== 0) {
        localM = localM.multiply(new DOMMatrix().translate(tx, ty, tz));
      }
    }
    if (cs.rotate && cs.rotate !== 'none') {
      var rt = String(cs.rotate).trim().split(/\s+/);
      var rMat = null;
      if (rt.length === 1) {
        var deg = __piParseAngleDeg(rt[0]);
        if (deg !== 0) rMat = new DOMMatrix().rotate(0, 0, deg);
      } else if (rt.length === 2) {
        var axis = rt[0].toLowerCase();
        var deg2 = __piParseAngleDeg(rt[1]);
        if (deg2 !== 0) {
          if (axis === 'x') rMat = new DOMMatrix().rotateAxisAngle(1, 0, 0, deg2);
          else if (axis === 'y') rMat = new DOMMatrix().rotateAxisAngle(0, 1, 0, deg2);
          else rMat = new DOMMatrix().rotateAxisAngle(0, 0, 1, deg2);
        }
      } else if (rt.length >= 4) {
        var ax = parseFloat(rt[0]) || 0, ay = parseFloat(rt[1]) || 0, az = parseFloat(rt[2]) || 0;
        var deg4 = __piParseAngleDeg(rt[3]);
        if (deg4 !== 0 && (ax !== 0 || ay !== 0 || az !== 0)) {
          rMat = new DOMMatrix().rotateAxisAngle(ax, ay, az, deg4);
        }
      }
      if (rMat) localM = localM.multiply(rMat);
    }
    if (cs.scale && cs.scale !== 'none') {
      var st = String(cs.scale).trim().split(/\s+/);
      var sx = __piParseInsetPx(st[0], 1.0);
      var sy = st.length > 1 ? __piParseInsetPx(st[1], 1.0) : sx;
      var sz = st.length > 2 ? __piParseInsetPx(st[2], 1.0) : 1.0;
      if (st[0].slice(-1) !== '%') { sx = parseFloat(st[0]); if (!isFinite(sx)) sx = 1.0; }
      if (st.length > 1 && st[1].slice(-1) !== '%') { sy = parseFloat(st[1]); if (!isFinite(sy)) sy = sx; } else if (st.length === 1) { sy = sx; }
      if (st.length > 2 && st[2].slice(-1) !== '%') { sz = parseFloat(st[2]); if (!isFinite(sz)) sz = 1.0; }
      if (sx !== 1.0 || sy !== 1.0 || sz !== 1.0) {
        localM = localM.multiply(new DOMMatrix().scale(sx, sy, sz));
      }
    }
    if (hasTr) {
      localM = localM.multiply(new DOMMatrix(cs.transform));
    }
    return localM;
  }
  function __piExtractVideoGpuState(){
    if (!__piTransparentBg) return '';
    try {
      var videos = document.querySelectorAll('video');
      if (!videos || videos.length === 0) return '';
      var nowSec = (window.__piStudioTimeMs || 0) / 1000.0;
      var bestVisible = null;
      var bestFallback = null;
      for (var vi = 0; vi < videos.length; vi++) {
        var cand = videos[vi];
        if (cand.closest && cand.closest('.pi-hf-clip-hidden')) continue;
        var hidden = false;
        var cumOp = 1.0;
        var maxZ = 0;
        var inWindow = -1;
        var p = cand;
        while (p && p !== document.documentElement) {
          var pcs = window.getComputedStyle(p);
          if (pcs) {
            if (pcs.display === 'none') { hidden = true; break; }
            if (p !== cand && pcs.visibility === 'hidden') { hidden = true; break; }
            var opv = parseFloat(pcs.opacity);
            if (isFinite(opv)) cumOp *= Math.max(0.0, Math.min(1.0, opv));
            var zv = parseInt(pcs.zIndex, 10);
            if (isFinite(zv) && zv > maxZ) maxZ = zv;
          }
          if (inWindow < 0 && p.hasAttribute && p.hasAttribute('data-start') && !p.hasAttribute('data-composition-id')) {
            var ds = parseSec(p.getAttribute('data-start'));
            var dd = parseSec(p.getAttribute('data-duration'));
            if (ds !== null) {
              var activeNow = nowSec >= ds - 1e-4 && (dd === null || nowSec < ds + dd + 1e-4);
              inWindow = activeNow ? 1 : 0;
            }
          }
          if (p === document.body) break;
          p = p.parentElement;
        }
        if (hidden) continue;
        var info = { el: cand, op: cumOp, z: maxZ, idx: vi, inWin: inWindow };
        if (cumOp > 0.002) {
          if (!bestVisible) {
            bestVisible = info;
          } else {
            var winBetter = (info.inWin === 1 && bestVisible.inWin !== 1);
            var winWorse = (info.inWin !== 1 && bestVisible.inWin === 1);
            if (winBetter) {
              bestVisible = info;
            } else if (!winWorse) {
              var opDiff = info.op - bestVisible.op;
              if (opDiff > 0.05 || (Math.abs(opDiff) <= 0.05 && (info.z > bestVisible.z || (info.z === bestVisible.z && info.idx > bestVisible.idx)))) {
                bestVisible = info;
              }
            }
          }
        } else {
          if (!bestFallback || (info.inWin === 1 && bestFallback.inWin !== 1) || (info.inWin === bestFallback.inWin && info.idx > bestFallback.idx)) {
            bestFallback = info;
          }
        }
      }
      var picked = bestVisible || bestFallback;
      var activeVideo = picked ? picked.el : null;
      if (!activeVideo) return '|V:I';
      var chain = [];
      var cur = activeVideo;
      while (cur && cur !== document.documentElement) {
        chain.push(cur);
        if (cur === document.body) break;
        cur = cur.parentElement;
      }
      var hasDomMatrix = typeof DOMMatrix === 'function';
      var vw = activeVideo.offsetWidth || __piAuthoredW;
      var vh = activeVideo.offsetHeight || __piAuthoredH;
      // Guard HTML replaced-element 300x150 default collapse after <video src> is stripped for Media3.
      if (activeVideo.videoWidth === 0 && vw === 300 && vh === 150 && !activeVideo.hasAttribute('width') && !activeVideo.hasAttribute('height')) {
        var vPar = activeVideo.parentElement;
        vw = (vPar && vPar.offsetWidth > 0) ? vPar.offsetWidth : __piAuthoredW;
        vh = (vPar && vPar.offsetHeight > 0) ? vPar.offsetHeight : __piAuthoredH;
      }
      var M = hasDomMatrix ? new DOMMatrix().scale(vw, vh) : null;
      var opacity = 1.0;
      var clipL = 0.0, clipT = 0.0, clipR = 1.0, clipB = 1.0;
      var maxRadPx = 0.0;
      var filters = [];
      for (var i = 0; i < chain.length; i++) {
        var el = chain[i];
        var cs = window.getComputedStyle(el);
        if (!cs) continue;
        var opVal = parseFloat(cs.opacity);
        if (isFinite(opVal)) opacity *= Math.max(0.0, Math.min(1.0, opVal));
        if (cs.filter && cs.filter !== 'none') filters.push(cs.filter);
        if (M && hasDomMatrix) {
          var elW = (el === activeVideo) ? vw : (el.offsetWidth || vw);
          var elH = (el === activeVideo) ? vh : (el.offsetHeight || vh);
          var localM = __piBuildElementTransformMatrix(cs, elW, elH);
          if (localM) {
            var ori = __piParseOriginPair(cs.transformOrigin, elW * 0.5, elH * 0.5);
            M = new DOMMatrix().translate(ori[0], ori[1]).multiply(localM).translate(-ori[0], -ori[1]).multiply(M);
          }
          if (el !== document.body) {
            var par = el.parentElement;
            var dx = 0, dy = 0;
            if (el.offsetParent === par && par) {
              dx = (el.offsetLeft || 0) + (par.clientLeft || 0);
              dy = (el.offsetTop || 0) + (par.clientTop || 0);
            } else if (el.offsetParent && par && el.offsetParent === par.offsetParent) {
              dx = (el.offsetLeft || 0) - (par.offsetLeft || 0);
              dy = (el.offsetTop || 0) - (par.offsetTop || 0);
            } else {
              dx = el.offsetLeft || 0;
              dy = el.offsetTop || 0;
            }
            M = new DOMMatrix().translate(dx, dy).multiply(M);
            if (par) {
              var csP = window.getComputedStyle(par);
              if (csP && csP.perspective && csP.perspective !== 'none') {
                var persp = parseFloat(csP.perspective);
                if (isFinite(persp) && persp > 0.0) {
                  var po = __piParseOriginPair(csP.perspectiveOrigin, (par.offsetWidth || __piAuthoredW) * 0.5, (par.offsetHeight || __piAuthoredH) * 0.5);
                  var P = new DOMMatrix([1,0,0,0, 0,1,0,0, 0,0,1,-1.0/persp, 0,0,0,1]);
                  M = new DOMMatrix().translate(po[0], po[1]).multiply(P).translate(-po[0], -po[1]).multiply(M);
                }
              }
            }
          }
        }
        var isOverflowClip = (el !== document.body) && (
          cs.overflow === 'hidden' || cs.overflow === 'clip' ||
          cs.overflowX === 'hidden' || cs.overflowX === 'clip' ||
          cs.overflowY === 'hidden' || cs.overflowY === 'clip'
        );
        var hasInset = cs.clipPath && cs.clipPath.indexOf('inset(') === 0;
        if (isOverflowClip || hasInset) {
          var rc = el.getBoundingClientRect();
          if (rc && rc.width > 0 && rc.height > 0) {
            var rScaleY = rc.height / Math.max(1, el.offsetHeight || rc.height);
            if (isOverflowClip) {
              clipL = Math.max(clipL, rc.left / __piRenderW);
              clipT = Math.max(clipT, rc.top / __piRenderH);
              clipR = Math.min(clipR, rc.right / __piRenderW);
              clipB = Math.min(clipB, rc.bottom / __piRenderH);
              var br = parseFloat(cs.borderTopLeftRadius);
              if (isFinite(br) && br > 0) {
                maxRadPx = Math.max(maxRadPx, br * rScaleY);
              }
            }
            if (hasInset) {
              var inner = cs.clipPath.slice(6, cs.clipPath.lastIndexOf(')'));
              var roundIdx = inner.indexOf('round');
              var rectPart = roundIdx >= 0 ? inner.slice(0, roundIdx).trim() : inner.trim();
              var radPart = roundIdx >= 0 ? inner.slice(roundIdx + 5).trim() : '';
              var rToks = rectPart.split(/\s+/);
              var it = __piParseInsetPx(rToks[0], rc.height);
              var ir = __piParseInsetPx(rToks.length > 1 ? rToks[1] : rToks[0], rc.width);
              var ib = __piParseInsetPx(rToks.length > 2 ? rToks[2] : rToks[0], rc.height);
              var il = __piParseInsetPx(rToks.length > 3 ? rToks[3] : (rToks.length > 1 ? rToks[1] : rToks[0]), rc.width);
              clipL = Math.max(clipL, (rc.left + il) / __piRenderW);
              clipT = Math.max(clipT, (rc.top + it) / __piRenderH);
              clipR = Math.min(clipR, (rc.right - ir) / __piRenderW);
              clipB = Math.min(clipB, (rc.bottom - ib) / __piRenderH);
              if (radPart) {
                var rr = __piParseInsetPx(radPart.split(/\s+/)[0], Math.min(rc.width, rc.height));
                if (isFinite(rr) && rr > 0) maxRadPx = Math.max(maxRadPx, rr);
              }
            }
          }
        }
      }
      var hArr = [1,0,0, 0,1,0, 0,0,1];
      if (M && hasDomMatrix) {
        M = new DOMMatrix().scale(1.0 / __piRenderW, 1.0 / __piRenderH).multiply(M);
        hArr = [M.m11, M.m21, M.m41, M.m12, M.m22, M.m42, M.m14, M.m24, M.m44];
      }
      var hIdentity = Math.abs(hArr[0] - 1) < 1e-4 && Math.abs(hArr[1]) < 1e-4 && Math.abs(hArr[2]) < 1e-4 &&
        Math.abs(hArr[3]) < 1e-4 && Math.abs(hArr[4] - 1) < 1e-4 && Math.abs(hArr[5]) < 1e-4 &&
        Math.abs(hArr[6]) < 1e-4 && Math.abs(hArr[7]) < 1e-4 && Math.abs(hArr[8] - 1) < 1e-4;
      var clipIdentity = Math.abs(clipL) < 1e-4 && Math.abs(clipT) < 1e-4 &&
        Math.abs(clipR - 1) < 1e-4 && Math.abs(clipB - 1) < 1e-4 && maxRadPx < 0.5;
      var filterStr = filters.join(' ');
      if (hIdentity && clipIdentity && opacity >= 0.999 && !filterStr) {
        return '|V:I';
      }
      var hStr = hIdentity ? 'I' : hArr.map(function(n){ return Number(n).toFixed(6); }).join(',');
      var clipStr = clipIdentity ? 'I' : [clipL, clipT, clipR, clipB, maxRadPx].map(function(n){ return Number(n).toFixed(5); }).join(',');
      return '|V:' + hStr + ';' + opacity.toFixed(4) + ';' + clipStr + ';' + filterStr;
    } catch(e) {
      return '';
    }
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
        var vImgs = document.images;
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
    var seekAnims = null;
    try {
      if (document.getAnimations) {
        seekAnims = document.getAnimations();
        for (var i = 0; i < seekAnims.length; i++) {
          try {
            var a = seekAnims[i];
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
    // Post-seek image decode sweep catches images newly revealed or src-swapped by GSAP / hf-seek / seekTo.
    try {
      var postImgs = document.images;
      for (var pvi = 0; pvi < postImgs.length; pvi++) {
        var pim = postImgs[pvi];
        if (pim.closest && pim.closest('.pi-hf-clip-hidden')) continue;
        var pdp = __piDecodeImg(pim, 4000, false);
        if (pdp) pendingPromises.push(pdp);
      }
    } catch(e){}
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
      __piPulseCompositor();
      return '2' + __piExtractVideoGpuState();
    }
    window.__piStudioSeekPending = 0;
    var vSuffix = __piExtractVideoGpuState();
    var visualSig = computeVisualFrameSig(clipSig, seekAnims);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return '3' + vSuffix;
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    __piPulseCompositor();
    if (__piReportDirtyBand) {
      return '1:' + computeVisibleVerticalBand() + vSuffix;
    }
    return '1' + vSuffix;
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
  window.addEventListener('message', function(ev){
    if (!ev || ev.data !== 'pi-studio-port' || !ev.ports || !ev.ports[0]) return;
    var port = ev.ports[0];
    port.onmessage = function(me){
      var raw = String((me && me.data) || '');
      var c1 = raw.indexOf(':');
      if (c1 < 0) return;
      var cmd = raw.slice(0, c1);
      var c2 = raw.indexOf(':', c1 + 1);
      if (c2 < 0) return;
      var seq = raw.slice(c1 + 1, c2);
      try {
        if (cmd === 'P') {
          port.postMessage('R:' + seq + ':' + (window.__piStudioSeekPending === 0 ? '1' : '0'));
          return;
        }
        var c3 = raw.indexOf(':', c2 + 1);
        if (c3 < 0) return;
        var force = raw.slice(c2 + 1, c3) === '1';
        var payload = raw.slice(c3 + 1);
        if (cmd === 'S') {
          var sRes = window.__piStudioSeek ? window.__piStudioSeek(Number(payload), force) : '1';
          port.postMessage('R:' + seq + ':' + String(sRes));
        } else if (cmd === 'B') {
          var parts = payload ? payload.split(',') : [];
          var times = new Array(parts.length);
          for (var i = 0; i < parts.length; i++) times[i] = Number(parts[i]);
          var bRes = window.__piStudioSeekBatch ? window.__piStudioSeekBatch(times, force) : '0';
          port.postMessage('R:' + seq + ':' + String(bRes));
        }
      } catch(err) {
        port.postMessage('E:' + seq + ':' + String(err && err.message || err));
      }
    };
    if (typeof port.start === 'function') port.start();
    port.postMessage('READY');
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
