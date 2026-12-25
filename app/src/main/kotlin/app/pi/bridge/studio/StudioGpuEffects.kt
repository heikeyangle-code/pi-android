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
import android.hardware.display.VirtualDisplayConfig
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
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
import kotlin.math.roundToLong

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
uniform vec3 uVideoInvMatA;
uniform vec3 uVideoInvMatB;
uniform vec4 uVideoFilterA;
uniform vec4 uVideoFilterB;
uniform vec4 uVideoFlags;
uniform vec3 uBgColor;
varying vec2 vTexSamplingCoord;

vec3 applyCssHueRotate(vec3 c, float deg) {
    float rad = radians(deg);
    float cs = cos(rad);
    float sn = sin(rad);
    vec3 k = vec3(0.213, 0.715, 0.072);
    float m00 = k.x + cs * (1.0 - k.x) + sn * (-k.x);
    float m01 = k.y + cs * (-k.y) + sn * (-k.y);
    float m02 = k.z + cs * (-k.z) + sn * (1.0 - k.z);
    float m10 = k.x + cs * (-k.x) + sn * 0.143;
    float m11 = k.y + cs * (1.0 - k.y) + sn * 0.140;
    float m12 = k.z + cs * (-k.z) + sn * (-0.283);
    float m20 = k.x + cs * (-k.x) + sn * (-(1.0 - k.x));
    float m21 = k.y + cs * (-k.y) + sn * k.y;
    float m22 = k.z + cs * (1.0 - k.z) + sn * k.z;
    return clamp(vec3(
        c.r * m00 + c.g * m01 + c.b * m02,
        c.r * m10 + c.g * m11 + c.b * m12,
        c.r * m20 + c.g * m21 + c.b * m22
    ), 0.0, 1.0);
}

void main() {
    vec4 base;
    if (uVideoFlags.x < 0.5 && uVideoFlags.y < 0.5 && uVideoFlags.z > 0.999) {
        base = texture2D(uTexSampler, vTexSamplingCoord);
    } else {
        vec2 cssUv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        vec2 srcCss = (uVideoFlags.x > 0.5)
            ? vec2(
                uVideoInvMatA.x * cssUv.x + uVideoInvMatA.y * cssUv.y + uVideoInvMatA.z,
                uVideoInvMatB.x * cssUv.x + uVideoInvMatB.y * cssUv.y + uVideoInvMatB.z
            )
            : cssUv;
        if (srcCss.x < 0.0 || srcCss.x > 1.0 || srcCss.y < 0.0 || srcCss.y > 1.0) {
            base = vec4(uBgColor, 1.0);
        } else {
            vec2 srcGl = vec2(srcCss.x, 1.0 - srcCss.y);
            float blurNorm = uVideoFilterB.w;
            if (blurNorm > 0.0004) {
                vec2 r = vec2(blurNorm, blurNorm * uVideoFlags.w);
                vec4 acc = texture2D(uTexSampler, clamp(srcGl, 0.0, 1.0)) * 0.24;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(r.x, 0.0), 0.0, 1.0)) * 0.11;
                acc += texture2D(uTexSampler, clamp(srcGl - vec2(r.x, 0.0), 0.0, 1.0)) * 0.11;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(0.0, r.y), 0.0, 1.0)) * 0.11;
                acc += texture2D(uTexSampler, clamp(srcGl - vec2(0.0, r.y), 0.0, 1.0)) * 0.11;
                vec2 d = r * 0.7071;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(d.x, d.y), 0.0, 1.0)) * 0.08;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(-d.x, d.y), 0.0, 1.0)) * 0.08;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(d.x, -d.y), 0.0, 1.0)) * 0.08;
                acc += texture2D(uTexSampler, clamp(srcGl + vec2(-d.x, -d.y), 0.0, 1.0)) * 0.08;
                base = acc;
            } else {
                base = texture2D(uTexSampler, srcGl);
            }
            if (uVideoFlags.y > 0.5) {
                vec3 col = base.rgb;
                col = clamp(col * uVideoFilterA.x, 0.0, 1.0);
                col = clamp((col - 0.5) * uVideoFilterA.y + 0.5, 0.0, 1.0);
                float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                col = clamp(mix(vec3(luma), col, uVideoFilterA.z), 0.0, 1.0);
                if (uVideoFilterA.w > 0.001) {
                    float gl = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    col = mix(col, vec3(gl), clamp(uVideoFilterA.w, 0.0, 1.0));
                }
                if (uVideoFilterB.x > 0.001) {
                    vec3 sepCol = clamp(vec3(
                        dot(col, vec3(0.393, 0.769, 0.189)),
                        dot(col, vec3(0.349, 0.686, 0.168)),
                        dot(col, vec3(0.272, 0.534, 0.131))
                    ), 0.0, 1.0);
                    col = mix(col, sepCol, clamp(uVideoFilterB.x, 0.0, 1.0));
                }
                if (abs(uVideoFilterB.y) > 0.05) {
                    col = applyCssHueRotate(col, uVideoFilterB.y);
                }
                if (uVideoFilterB.z > 0.001) {
                    col = mix(col, 1.0 - col, clamp(uVideoFilterB.z, 0.0, 1.0));
                }
                base.rgb = col;
            }
            if (uVideoFlags.z < 0.999) {
                base.rgb = mix(uBgColor, base.rgb, clamp(uVideoFlags.z, 0.0, 1.0));
            }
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

    private const val OES_OPAQUE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
varying vec2 vTexSamplingCoord;

void main() {
    vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
    vec4 ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    gl_FragColor = vec4(ov.rgb * uOverlayAlpha, 1.0);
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
        requestedRefreshRateHz: Float = 0f,
        preserveAlpha: Boolean = false,
    ): VirtualDisplay? {
        val flags = if (preserveAlpha) {
            // Matching v0.6.0: omit VIRTUAL_DISPLAY_FLAG_PRESENTATION on transparent alpha overlays
            // so SurfaceFlinger HALs don't treat the virtual display as an opaque external screen.
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        } else {
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && requestedRefreshRateHz > 0f) {
            val safeHz = requestedRefreshRateHz.coerceIn(60f, 144f)
            val created = runCatching {
                val cfg = VirtualDisplayConfig.Builder(name, w, h, DisplayMetrics.DENSITY_MEDIUM)
                    .setSurface(surface)
                    .setFlags(flags)
                    .setRequestedRefreshRate(safeHz)
                    .build()
                dm.createVirtualDisplay(cfg)
            }.getOrNull()
            if (created != null) return created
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
        usePrivatePresentationType: Boolean = false,
    ) {
        if (window == null) return
        if (usePrivatePresentationType) {
            runCatching {
                window.setType(WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION)
            }
        }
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
     * Race-free monotonic OES SurfaceTexture frame synchronizer.
     * Anchors a sequence number right before issuing a WebView seek so frames delivered
     * before or during `VisualStateCallback.onComplete()` are NEVER discarded (eliminating
     * false 300ms stalls caused by clearing a boolean flag inside `onCommitted()`).
     */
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

        fun currentSeq(): Long = synchronized(lock) { producedSeq }

        fun currentProducedSeq(): Long = synchronized(lock) { producedSeq }

        fun drainPending(consume: () -> Unit): Long {
            val toDrain: Long
            val baseline: Long
            synchronized(lock) {
                toDrain = (producedSeq - consumedSeq).coerceAtLeast(0L)
                consumedSeq = producedSeq
                baseline = producedSeq
            }
            for (i in 0L until toDrain) {
                consume()
            }
            return baseline
        }

        fun awaitFrameAfter(
            anchorSeq: Long,
            timeoutMs: Long,
            isAborted: () -> Boolean = { false },
        ): Boolean {
            val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
            synchronized(lock) {
                while (producedSeq <= anchorSeq && !isAborted()) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val waitMs = (remainingNs / 1_000_000L).coerceAtLeast(1L)
                    lock.wait(waitMs)
                }
                return producedSeq > anchorSeq
            }
        }

        fun consumeLatestAll(consumeEach: () -> Unit): Boolean {
            val count: Long
            synchronized(lock) {
                count = (producedSeq - consumedSeq).coerceAtLeast(0L)
                consumedSeq = producedSeq
            }
            if (count <= 0L) return false
            for (i in 0L until count) {
                consumeEach()
            }
            return true
        }

        fun wakeAll() {
            synchronized(lock) {
                lock.notifyAll()
            }
        }
    }

    /**
     * Sub-millisecond native WebMessagePort IPC channel for WebView seek & async-poll commands.
     * Avoids Chromium JS script parsing/compilation overhead on every frame while automatically
     * falling back to `evaluateJavascript` before the port handshake completes or on error.
     */
    internal class WebMessageSeekBridge {
        private val hostPortRef = AtomicReference<WebMessagePort?>(null)
        private val portReady = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val nextSeq = AtomicLong(1L)
        private val pendingCallbacks = ConcurrentHashMap<Long, (String?) -> Unit>()

        fun attach(wv: WebView, mainHandler: Handler) {
            if (closed.get() || hostPortRef.get() != null) return
            runCatching {
                val ports = wv.createWebMessageChannel()
                if (ports.size < 2) return
                val hostPort = ports[0]
                val jsPort = ports[1]
                hostPort.setWebMessageCallback(
                    object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort?, message: WebMessage?) {
                            if (closed.get()) return
                            val data = message?.data ?: return
                            if (data == "READY") {
                                portReady.set(true)
                                return
                            }
                            if (data.startsWith("R:") || data.startsWith("P:")) {
                                val secondColon = data.indexOf(':', 2)
                                if (secondColon > 2) {
                                    val seq = data.substring(2, secondColon).toLongOrNull() ?: return
                                    val payload = data.substring(secondColon + 1)
                                    pendingCallbacks.remove(seq)?.invoke(payload)
                                }
                            }
                        }
                    },
                    mainHandler,
                )
                if (hostPortRef.compareAndSet(null, hostPort)) {
                    wv.postWebMessage(WebMessage("pi-studio-port", arrayOf(jsPort)), Uri.parse("*"))
                } else {
                    runCatching { hostPort.close() }
                    runCatching { jsPort.close() }
                }
            }
        }

        private fun formatMs(ms: Double): String {
            val safe = if (ms.isFinite() && ms >= 0.0) ms else 0.0
            val rounded = kotlin.math.round(safe * 1000.0) / 1000.0
            return if (rounded == rounded.toLong().toDouble()) {
                rounded.toLong().toString()
            } else {
                String.format(java.util.Locale.US, "%.3f", rounded)
            }
        }

        fun seek(
            wv: WebView,
            targetMs: Double,
            forceRepaint: Boolean = false,
            onResult: (String?) -> Unit,
        ) {
            if (closed.get()) {
                onResult(null)
                return
            }
            val msStr = formatMs(targetMs)
            val hostPort = hostPortRef.get()
            if (portReady.get() && hostPort != null) {
                val seq = nextSeq.getAndIncrement()
                pendingCallbacks[seq] = onResult
                val posted = runCatching {
                    hostPort.postMessage(WebMessage("S:$seq:$msStr:${if (forceRepaint) 1 else 0}"))
                    true
                }.getOrDefault(false)
                if (posted) return
                pendingCallbacks.remove(seq)
                portReady.set(false)
            }
            val js = if (forceRepaint) {
                "window.__piStudioSeek ? window.__piStudioSeek($msStr, true) : '1';"
            } else {
                "window.__piStudioSeek ? window.__piStudioSeek($msStr) : '1';"
            }
            wv.evaluateJavascript(js, onResult)
        }

        fun seekBatch(
            wv: WebView,
            timesMs: DoubleArray,
            forceRepaint: Boolean = false,
            onResult: (String?) -> Unit,
        ) {
            if (closed.get()) {
                onResult(null)
                return
            }
            val csv = buildString(timesMs.size * 10) {
                for (i in timesMs.indices) {
                    if (i > 0) append(',')
                    append(formatMs(timesMs[i]))
                }
            }
            val hostPort = hostPortRef.get()
            if (portReady.get() && hostPort != null) {
                val seq = nextSeq.getAndIncrement()
                pendingCallbacks[seq] = onResult
                val posted = runCatching {
                    hostPort.postMessage(WebMessage("B:$seq:${if (forceRepaint) 1 else 0}:$csv"))
                    true
                }.getOrDefault(false)
                if (posted) return
                pendingCallbacks.remove(seq)
                portReady.set(false)
            }
            val forceLit = if (forceRepaint) "true" else "false"
            val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$csv],$forceLit):'0';})()"
            wv.evaluateJavascript(js, onResult)
        }

        fun pollPending(wv: WebView, onResult: (String?) -> Unit) {
            if (closed.get()) {
                onResult("1")
                return
            }
            val hostPort = hostPortRef.get()
            if (portReady.get() && hostPort != null) {
                val seq = nextSeq.getAndIncrement()
                pendingCallbacks[seq] = onResult
                val posted = runCatching {
                    hostPort.postMessage(WebMessage("P:$seq"))
                    true
                }.getOrDefault(false)
                if (posted) return
                pendingCallbacks.remove(seq)
                portReady.set(false)
            }
            wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'", onResult)
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            portReady.set(false)
            runCatching { hostPortRef.getAndSet(null)?.close() }
            val iter = pendingCallbacks.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                iter.remove()
                runCatching { entry.value.invoke(null) }
            }
        }
    }

    internal data class ExternalizedHtmlAssets(
        val html: String,
        val assets: Map<String, Pair<String, ByteArray>>,
    )

    private val LARGE_DATA_URI_IMAGE_REGEX = Regex(
        """data:image/(png|jpeg|jpg|webp|gif);base64,([A-Za-z0-9+/=\r\n]{65536,})""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Replaces huge (>64 KB) inline `data:image/...;base64,...` blobs with synthetic local asset URLs
     * served straight from memory in `shouldInterceptRequest`, avoiding multi-megabyte HTML parser stalls.
     */
    internal fun externalizeInlineBase64Images(
        html: String,
        minBase64Chars: Int = 65_536,
    ): ExternalizedHtmlAssets {
        if (!html.contains("data:image/", ignoreCase = true)) {
            return ExternalizedHtmlAssets(html, emptyMap())
        }
        val regex = if (minBase64Chars == 65_536) {
            LARGE_DATA_URI_IMAGE_REGEX
        } else {
            val safeMin = minBase64Chars.coerceAtLeast(16)
            Regex(
                """data:image/(png|jpeg|jpg|webp|gif);base64,([A-Za-z0-9+/=\r\n]{$safeMin,})""",
                RegexOption.IGNORE_CASE,
            )
        }
        val assets = HashMap<String, Pair<String, ByteArray>>()
        var counter = 0
        val rewritten = regex.replace(html) { match ->
            val rawExt = match.groupValues[1].lowercase()
            val b64 = match.groupValues[2]
            val decoded = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull()
            if (decoded == null || decoded.isEmpty()) {
                match.value
            } else {
                val mime = if (rawExt == "jpg") "image/jpeg" else "image/$rawExt"
                val key = "__pi_inline_blob_${counter++}.$rawExt"
                assets[key] = mime to decoded
                "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}$key"
            }
        }
        return ExternalizedHtmlAssets(rewritten, assets)
    }

    internal fun interceptExternalizedAsset(
        url: String?,
        assets: Map<String, Pair<String, ByteArray>>,
    ): WebResourceResponse? {
        if (url.isNullOrEmpty() || assets.isEmpty()) return null
        val marker = "${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}__pi_inline_blob_"
        val idx = url.indexOf(marker)
        if (idx < 0) return null
        val rawKey = url.substring(idx + WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX.length)
            .substringBefore('?')
            .substringBefore('#')
        val entry = assets[rawKey] ?: return null
        val headers = HashMap<String, String>(2).apply {
            put("Access-Control-Allow-Origin", "*")
            put("Cache-Control", "public, max-age=3600")
        }
        return WebResourceResponse(
            entry.first,
            null,
            200,
            "OK",
            headers,
            ByteArrayInputStream(entry.second),
        )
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
        private val bgColorArgb: Int = Color.BLACK,
        private val exactPtsTable: StudioPtsLookahead.PtsTable? = null,
    ) : GlEffect {

        private class InFlightSeek(
            val targetMsExact: Double,
            val targetMsLong: Long,
            val anchorSeq: AtomicLong,
            val jsLatch: CountDownLatch,
            val unchanged: AtomicBoolean,
            val videoEffect: AtomicReference<VideoDomEffect>,
            val frameError: AtomicReference<Throwable?>,
        )

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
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
                private val opaqueProgram: GlProgram? = if (!transparentBackground) {
                    GlProgram(VERTEX_SHADER, OES_OPAQUE_FRAG_SHADER).apply {
                        setBufferAttribute(
                            "aFramePosition",
                            GlUtil.getNormalizedCoordinateBounds(),
                            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                        )
                    }
                } else {
                    null
                }
                private val oesTexId = createOesTextureId()
                private val overlay2dTexId = create2dTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val oesSync = OesFrameSync()
                private val seekBridge = WebMessageSeekBridge()
                private val bitmapLock = Any()
                private val overlayBitmaps = arrayOfNulls<Bitmap>(2)
                private val overlayBitmapMaxW = IntArray(2)
                private val overlayBitmapMaxH = IntArray(2)
                private var writeBitmapIdx = 0
                private var readyBitmapIdx = 0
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
                private var externalizedAssets: Map<String, Pair<String, ByteArray>> = emptyMap()
                private var adpfSession: StudioHardwareOptimizer.BoostSession? = null
                private var pendingPrefetch: InFlightSeek? = null
                private val cadencePredictor = AdaptiveCadencePredictor(exactPtsTable)
                private var currentVideoEffect: VideoDomEffect = VideoDomEffect.IDENTITY
                private val bgColorRgb = floatArrayOf(
                    Color.red(bgColorArgb) / 255f,
                    Color.green(bgColorArgb) / 255f,
                    Color.blue(bgColorArgb) / 255f,
                )
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMsExact = Double.NaN
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)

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
                    renderW = inputWidth.coerceIn(64, 4096)
                    renderH = inputHeight.coerceIn(64, 4096)
                    surfaceTexture.setDefaultBufferSize(renderW, renderH)
                    if (!initialized) {
                        initialized = true
                        adpfSession = StudioHardwareOptimizer.beginBoost(appContext, fps)
                        initOffscreenWebView(appContext, renderW, renderH)
                    }
                    return Size(renderW, renderH)
                }

                private fun ensureOverlayBitmapLocked(slot: Int, maxW: Int, maxH: Int, targetH: Int): Bitmap {
                    val safeH = targetH.coerceIn(1, maxH)
                    val cur = overlayBitmaps[slot]
                    if (cur != null && !cur.isRecycled && overlayBitmapMaxW[slot] == maxW && overlayBitmapMaxH[slot] == maxH) {
                        if (cur.width != maxW || cur.height != safeH) {
                            cur.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                        }
                        return cur
                    }
                    runCatching { cur?.recycle() }
                    val created = Bitmap.createBitmap(maxW, maxH, Bitmap.Config.ARGB_8888)
                    overlayBitmapMaxW[slot] = maxW
                    overlayBitmapMaxH[slot] = maxH
                    if (safeH != maxH) {
                        created.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                    }
                    overlayBitmaps[slot] = created
                    return created
                }

                /**
                 * 1ms GPU FBO self-probe (runs at most ONCE per process on the Media3 GL thread):
                 * renders a blank transparent VirtualDisplay OES frame into a 4x4 RGBA FBO (cleared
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
                    val readySignaled = AtomicBoolean(false)
                    val loadError = AtomicReference<Throwable?>(null)
                    val probePhase = AtomicBoolean(false)
                    val probePageLatch = CountDownLatch(1)
                    val probeAnchorSeq = AtomicLong(0L)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // Strip <video>/<audio> src & poster when Media3 owns those streams so Chromium never
                    // fetches video bytes or competes for hardware MediaCodec decoder slots!
                    val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                        html = html,
                        stripVideo = transparentBackground,
                        stripAudio = true,
                    )
                    val externalized = externalizeInlineBase64Images(strippedHtml)
                    externalizedAssets = externalized.assets
                    val effectiveHtml = externalized.html
                    val targetRefreshHz = StudioHardwareOptimizer.queryMaxDisplayRefreshRate(ctx)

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
                            setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else bgColorArgb)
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
                                    interceptExternalizedAsset(req.url?.toString(), externalizedAssets)?.let { return it }
                                    return WebViewLocalMediaResponder.intercept(ctx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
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
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    probePageLatch.countDown()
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
                                            runCatching { view.invalidate() }
                                            try {
                                                view.postVisualStateCallback(
                                                    visualStateSeq.incrementAndGet(),
                                                    object : WebView.VisualStateCallback() {
                                                        override fun onComplete(requestId: Long) {
                                                            runCatching { view.invalidate() }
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
                            if (transparentBackground && !useBitmapAlphaOverlay && cachedVirtualDisplayPreservesAlpha == null) {
                                needsAlphaProbe.set(true)
                                probePhase.set(true)
                                probeAnchorSeq.set(oesSync.currentSeq())
                                targetWv.loadDataWithBaseURL(
                                    baseUrl,
                                    "<!doctype html><html><head><style>html,body{margin:0;padding:0;width:100%;height:100%;background:transparent!important;}</style></head><body><div style=\"position:fixed;left:0;top:0;width:2px;height:2px;background:#0f0;\"></div></body></html>",
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else {
                                val preparedHtml = injectDeterministicClockShim(
                                    html = effectiveHtml,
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
                                    w = w,
                                    h = h,
                                    surface = surface,
                                    requestedRefreshRateHz = targetRefreshHz,
                                    preserveAlpha = transparentBackground,
                                )
                            } else {
                                null
                            }
                            val activity = PiActivityTracker.currentActivity()
                            val hasLiveActivity = activity != null && !activity.isFinishing && !activity.isDestroyed
                            val presContext: Context? = when {
                                vd == null -> null
                                hasLiveActivity -> activity
                                else -> runCatching { ctx.createDisplayContext(vd.display) }.getOrNull()
                            }
                            var wv: WebView
                            var usingPresentation = false
                            if (!preferAlphaBitmap && vd != null && presContext != null) {
                                virtualDisplayRef.set(vd)
                                val hwWvHolder = AtomicReference<WebView?>(null)
                                val usePrivateType = !hasLiveActivity
                                val pres = object : android.app.Presentation(
                                    presContext,
                                    vd.display,
                                    android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                                ) {
                                    override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                        super.onCreate(savedInstanceState)
                                        // CRITICAL (matching v0.6.0): configure translucent pixel format
                                        // BEFORE setContentView so the Window surface is allocated RGBA_8888!
                                        configurePresentationWindow(
                                            window = window,
                                            w = w,
                                            h = h,
                                            translucent = true,
                                            usePrivatePresentationType = usePrivateType,
                                        )
                                        val contentWv = hwWvHolder.get() ?: return
                                        setContentView(contentWv, android.view.ViewGroup.LayoutParams(w, h))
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
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, w, h)
                                    }
                                }
                            } else {
                                vd?.release()
                                useBitmapAlphaOverlay = true
                                wv = createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                    layoutSoftwareWebView(swWv, w, h)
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
                        var gotFrame = oesSync.awaitFrameAfter(probeAnchorSeq.get(), 350L) {
                            released.get() || renderProcessDead.get()
                        }
                        var supportsAlpha = if (gotFrame) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                probeOesAlphaTransparent()
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        // Matching v0.6.0: if LAYER_TYPE_NONE didn't flush transparent alpha on this OEM,
                        // retry once with View.LAYER_TYPE_HARDWARE before falling back to CPU software draw.
                        if (!supportsAlpha && !released.get() && !renderProcessDead.get()) {
                            val retryAnchor = oesSync.currentSeq()
                            val retryLatch = CountDownLatch(1)
                            postMainDelayed(0L) {
                                runCatching {
                                    webViewRef.get()?.let { hw ->
                                        hw.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                                        hw.setBackgroundColor(Color.TRANSPARENT)
                                        hw.invalidate()
                                    }
                                }
                                retryLatch.countDown()
                            }
                            retryLatch.await(500L, TimeUnit.MILLISECONDS)
                            gotFrame = oesSync.awaitFrameAfter(retryAnchor, 250L) {
                                released.get() || renderProcessDead.get()
                            }
                            if (gotFrame) {
                                supportsAlpha = runCatching {
                                    surfaceTexture.updateTexImage()
                                    surfaceTexture.getTransformMatrix(stMatrix)
                                    probeOesAlphaTransparent()
                                }.getOrDefault(false)
                            }
                        }
                        cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    useBitmapAlphaOverlay = true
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
                                        html = effectiveHtml,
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
                    waitJsFrame(timeOffsetMs.toDouble())
                    lastSeekMsExact = timeOffsetMs.toDouble()
                    if (staticSinglePaint) {
                        staticPainted = true
                    }
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    oesSync.wakeAll()
                    seekBridge.close()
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
                            for (i in overlayBitmaps.indices) {
                                runCatching { overlayBitmaps[i]?.recycle() }
                                overlayBitmaps[i] = null
                                overlayBitmapMaxW[i] = 0
                                overlayBitmapMaxH[i] = 0
                            }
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
                    // Ping-pong into the back buffer OUTSIDE the GL upload lock when both slots exist
                    // so the GL thread can upload the previous frame concurrently with Skia software draw!
                    val slot: Int
                    val bmp: Bitmap
                    synchronized(bitmapLock) {
                        slot = writeBitmapIdx
                        bmp = ensureOverlayBitmapLocked(slot, renderW, renderH, bandH)
                    }
                    if (transparentBackground) {
                        bmp.eraseColor(Color.TRANSPARENT)
                    } else {
                        bmp.eraseColor(bgColorArgb)
                    }
                    val canvas = Canvas(bmp)
                    if (safeTop > 0) {
                        canvas.translate(0f, -safeTop.toFloat())
                    }
                    wv.draw(canvas)
                    synchronized(bitmapLock) {
                        readyBitmapIdx = slot
                        writeBitmapIdx = slot xor 1
                        dirtyUploadTop = safeTop
                        dirtyUploadHeight = bandH
                        bitmapDirty = true
                    }
                }

                private fun uploadBitmapTo2dTextureIfDirty() {
                    synchronized(bitmapLock) {
                        if (!bitmapDirty) return
                        val bmp = overlayBitmaps[readyBitmapIdx] ?: return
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

                private fun dispatchSeekAsync(targetMsExact: Double): InFlightSeek {
                    val targetMs = targetMsExact.roundToLong().coerceAtLeast(0L)
                    val seek = InFlightSeek(
                        targetMsExact = targetMsExact,
                        targetMsLong = targetMs,
                        anchorSeq = AtomicLong(oesSync.currentSeq()),
                        jsLatch = CountDownLatch(1),
                        unchanged = AtomicBoolean(false),
                        videoEffect = AtomicReference(VideoDomEffect.IDENTITY),
                        frameError = AtomicReference<Throwable?>(null),
                    )
                    val wv = webViewRef.get()
                    if (wv == null) {
                        seek.frameError.set(IllegalStateException("WebView unavailable during frame seek at ${targetMs}ms"))
                        seek.jsLatch.countDown()
                        return seek
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                seek.frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            seek.jsLatch.countDown()
                            return@postMainDelayed
                        }
                        // Anchor OES sequence RIGHT BEFORE issuing JS seek on main thread so any frame
                        // arriving during Chromium commit or VisualStateCallback is guaranteed to satisfy
                        // `oesSync.awaitFrameAfter(anchorSeq)` with ZERO lost wakeups!
                        seek.anchorSeq.set(oesSync.currentSeq())
                        seekBridge.seek(wv, targetMsExact, forceRepaint = false) { rawRes ->
                            if (rawRes != null && rawRes.startsWith("ERR:")) {
                                seek.frameError.compareAndSet(null, IllegalStateException(rawRes.removePrefix("ERR:")))
                                seek.jsLatch.countDown()
                                return@seek
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            seek.videoEffect.set(directive.videoEffect)
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (overlayTexUploadedW > 0 || !useBitmapAlphaOverlay)) {
                                seek.unchanged.set(true)
                                seek.jsLatch.countDown()
                                return@seek
                            }
                            val hasAsyncWork = directive.statusCode == 2
                            fun finishRenderTick(useFullBand: Boolean) {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        seek.frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                                    }
                                    seek.jsLatch.countDown()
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
                                    seek.jsLatch.countDown()
                                } else {
                                    val committed = AtomicBoolean(false)
                                    fun onCommitted() {
                                        if (committed.compareAndSet(false, true)) {
                                            seek.jsLatch.countDown()
                                        }
                                    }
                                    // CRITICAL: invalidate() MUST fire BEFORE postVisualStateCallback() so
                                    // Chromium's BrowserViewRenderer immediately flushes DrawGL to VirtualDisplay
                                    // on the very next VSync instead of stalling until the 180ms fallback timer!
                                    runCatching { wv.invalidate() }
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
                            }
                            if (!hasAsyncWork) {
                                finishRenderTick(useFullBand = false)
                            } else {
                                var tries = 0
                                fun pollAsync() {
                                    if (released.get() || renderProcessDead.get()) {
                                        if (renderProcessDead.get()) {
                                            seek.frameError.compareAndSet(null, IllegalStateException("WebView render process exited during async seek at ${targetMs}ms"))
                                        }
                                        seek.jsLatch.countDown()
                                        return
                                    }
                                    if (tries >= 500) {
                                        seek.frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async hf-seek waitUntil() timed out after 5s at ${targetMs}ms"),
                                        )
                                        seek.jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    seekBridge.pollPending(wv) { doneStr ->
                                        if (doneStr?.contains("1") == true) {
                                            finishRenderTick(useFullBand = true)
                                        } else {
                                            postMainDelayed(8L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(6L) { pollAsync() }
                            }
                        }
                    }
                    return seek
                }

                private fun awaitSeekAndUpdateTexture(seek: InFlightSeek) {
                    val jsCompleted = seek.jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    seek.frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView frame seek failed at ${seek.targetMsLong}ms: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView frame seek timed out after 6s at ${seek.targetMsLong}ms")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after frame seek at ${seek.targetMsLong}ms")
                    }
                    currentVideoEffect = seek.videoEffect.get()
                    if (useBitmapAlphaOverlay) {
                        uploadBitmapTo2dTextureIfDirty()
                    } else if (!seek.unchanged.get()) {
                        // Safe steady-state timeout (350ms, cold first frame 1500ms); normal path wakes in 1-8ms!
                        val timeoutMs = if (!hasRenderedOverlayFrame) 1500L else 350L
                        oesSync.awaitFrameAfter(seek.anchorSeq.get(), timeoutMs) {
                            released.get() || renderProcessDead.get()
                        }
                        if (!oesSync.consumeLatestAll {
                                runCatching {
                                    surfaceTexture.updateTexImage()
                                    surfaceTexture.getTransformMatrix(stMatrix)
                                }
                            }) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                            }
                        }
                        hasRenderedOverlayFrame = true
                    }
                }

                private fun waitJsFrame(targetMsExact: Double) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMsExact.roundToLong()}ms")
                    }
                    val seek = dispatchSeekAsync(targetMsExact)
                    awaitSeekAndUpdateTexture(seek)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val frameStartNs = System.nanoTime()
                    val localMsExact = (presentationTimeUs.toDouble() / 1000.0).coerceAtLeast(0.0)
                    val localMs = localMsExact.roundToLong()
                    val globalMsExact = localMsExact + timeOffsetMs.toDouble()

                    if (staticSinglePaint) {
                        if (!staticPainted) {
                            waitJsFrame(globalMsExact)
                            staticPainted = true
                        }
                    } else if (lastSeekMsExact.isNaN() || abs(globalMsExact - lastSeekMsExact) >= 0.4) {
                        val prefetched = pendingPrefetch
                        pendingPrefetch = null
                        val hit = prefetched != null && cadencePredictor.matchesPredicted(globalMsExact, prefetched.targetMsExact)
                        if (hit && prefetched != null) {
                            cadencePredictor.recordObserved(globalMsExact, prefetchHit = true)
                            awaitSeekAndUpdateTexture(prefetched)
                        } else {
                            if (prefetched != null) {
                                cadencePredictor.recordObserved(globalMsExact, prefetchHit = false)
                                // Cleanly drain mismatched prefetch before issuing exact synchronous seek
                                prefetched.jsLatch.await(1000, TimeUnit.MILLISECONDS)
                                if (!useBitmapAlphaOverlay && !prefetched.unchanged.get()) {
                                    oesSync.awaitFrameAfter(prefetched.anchorSeq.get(), 80L) {
                                        released.get() || renderProcessDead.get()
                                    }
                                    runCatching { surfaceTexture.updateTexImage() }
                                }
                            } else {
                                cadencePredictor.recordObserved(globalMsExact, prefetchHit = null)
                            }
                            waitJsFrame(globalMsExact)
                        }
                        lastSeekMsExact = globalMsExact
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
                        val opProg = opaqueProgram
                        if (!useBitmapAlphaOverlay && opProg != null) {
                            opProg.use()
                            opProg.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                            opProg.setFloatsUniform("uOverlayMatrix", stMatrix)
                            opProg.setFloatUniform("uOverlayAlpha", alpha)
                            opProg.bindAttributesAndUniforms()
                        } else {
                            val vfx = currentVideoEffect
                            val videoAspect = renderW.toFloat() / renderH.coerceAtLeast(1).toFloat()
                            program.use()
                            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            program.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
                            program.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
                            program.setFloatsUniform("uOverlayMatrix", stMatrix)
                            program.setFloatUniform("uOverlayAlpha", alpha)
                            program.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
                            program.setFloatsUniform("uVideoInvMatA", floatArrayOf(vfx.invA, vfx.invC, vfx.invE))
                            program.setFloatsUniform("uVideoInvMatB", floatArrayOf(vfx.invB, vfx.invD, vfx.invF))
                            program.setFloatsUniform("uVideoFilterA", floatArrayOf(vfx.brightness, vfx.contrast, vfx.saturate, vfx.grayscale))
                            program.setFloatsUniform("uVideoFilterB", floatArrayOf(vfx.sepia, vfx.hueRotateDeg, vfx.invert, vfx.blurNormX))
                            program.setFloatsUniform(
                                "uVideoFlags",
                                floatArrayOf(
                                    if (vfx.hasTransform) 1f else 0f,
                                    if (vfx.hasFilter) 1f else 0f,
                                    vfx.opacity,
                                    videoAspect,
                                ),
                            )
                            program.setFloatsUniform("uBgColor", bgColorRgb)
                            program.bindAttributesAndUniforms()
                        }
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }

                    // Exact-PTS + Adaptive Cadence Async Overlap: works in BOTH zero-copy OES AND
                    // ping-pong double-buffered bitmap mode! Immediately kicks off Chromium rendering
                    // for frame i+1 while the GPU/VPU encodes frame i and decodes video frame i+1.
                    if (transparentBackground && !staticSinglePaint && !released.get()) {
                        GLES20.glFlush()
                        val nextPts = cadencePredictor.predictNextMs(globalMsExact)
                        if (nextPts != null && nextPts > globalMsExact + 0.5) {
                            pendingPrefetch = dispatchSeekAsync(nextPts)
                        }
                    }

                    adpfSession?.reportWorkDurationNs(System.nanoTime() - frameStartNs)
                }

                override fun release() {
                    super.release()
                    pendingPrefetch = null
                    runCatching { adpfSession?.close() }
                    adpfSession = null
                    releaseWebViewOnMain()
                    runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
                    runCatching { oesCallbackThread.quitSafely() }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
                    runCatching { program.delete() }
                    runCatching { opaqueProgram?.delete() }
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

    /**
     * Per-frame GPU transform + CSS filter state extracted from `<video>` and its ancestor
     * wrappers inside WebView, applied zero-copy inside [OES_COMPOSITE_FRAG_SHADER].
     */
    internal data class VideoDomEffect(
        val invA: Float = 1f,
        val invC: Float = 0f,
        val invE: Float = 0f,
        val invB: Float = 0f,
        val invD: Float = 1f,
        val invF: Float = 0f,
        val opacity: Float = 1f,
        val brightness: Float = 1f,
        val contrast: Float = 1f,
        val saturate: Float = 1f,
        val grayscale: Float = 0f,
        val sepia: Float = 0f,
        val hueRotateDeg: Float = 0f,
        val invert: Float = 0f,
        val blurNormX: Float = 0f,
        val hasTransform: Boolean = false,
        val hasFilter: Boolean = false,
    ) {
        companion object {
            val IDENTITY = VideoDomEffect()

            fun parsePayload(raw: String?): VideoDomEffect {
                val trimmed = raw?.trim().orEmpty()
                if (trimmed.isEmpty() || trimmed == "I") return IDENTITY
                val p = trimmed.split(',')
                if (p.size < 15) return IDENTITY
                fun f(idx: Int, def: Float): Float {
                    val v = p[idx].toFloatOrNull() ?: def
                    return if (v.isFinite()) v else def
                }
                val ia = f(0, 1f)
                val ic = f(1, 0f)
                val ie = f(2, 0f)
                val ib = f(3, 0f)
                val id = f(4, 1f)
                val if_ = f(5, 0f)
                val op = f(6, 1f).coerceIn(0f, 1f)
                val br = f(7, 1f).coerceIn(0f, 8f)
                val ct = f(8, 1f).coerceIn(0f, 8f)
                val sat = f(9, 1f).coerceIn(0f, 8f)
                val gray = f(10, 0f).coerceIn(0f, 1f)
                val sep = f(11, 0f).coerceIn(0f, 1f)
                val hue = f(12, 0f)
                val inv = f(13, 0f).coerceIn(0f, 1f)
                val blur = f(14, 0f).coerceIn(0f, 0.08f)
                val hasTx = abs(ia - 1f) > 1e-4f || abs(ic) > 1e-4f || abs(ie) > 1e-4f ||
                    abs(ib) > 1e-4f || abs(id - 1f) > 1e-4f || abs(if_) > 1e-4f
                val hasFlt = abs(br - 1f) > 1e-3f || abs(ct - 1f) > 1e-3f || abs(sat - 1f) > 1e-3f ||
                    gray > 1e-3f || sep > 1e-3f || abs(hue) > 0.05f || inv > 1e-3f || blur > 0.0004f
                if (!hasTx && !hasFlt && op > 0.999f) return IDENTITY
                return VideoDomEffect(
                    invA = ia,
                    invC = ic,
                    invE = ie,
                    invB = ib,
                    invD = id,
                    invF = if_,
                    opacity = op,
                    brightness = br,
                    contrast = ct,
                    saturate = sat,
                    grayscale = gray,
                    sepia = sep,
                    hueRotateDeg = hue,
                    invert = inv,
                    blurNormX = blur,
                    hasTransform = hasTx,
                    hasFilter = hasFlt,
                )
            }
        }
    }

    /**
     * Exact-PTS lookahead with automatic 3-miss circuit breaker falling back to exponentially
     * smoothed real frame-cadence prediction. Prevents double-render thrashing on multi-clip
     * timelines where Media3 spliced PTS offsets diverge from raw MediaExtractor packet headers.
     */
    internal class AdaptiveCadencePredictor(
        private val exactTable: StudioPtsLookahead.PtsTable?,
    ) {
        private var tableDisabled = exactTable == null
        private var consecutiveTableMisses = 0
        private var lastObservedMs = Double.NaN
        private var smoothedDtMs = Double.NaN
        private var stableCadenceStreak = 0
        private var adaptiveCooldownFrames = 0

        fun matchesPredicted(actualMs: Double, predictedMs: Double): Boolean {
            if (!tableDisabled && exactTable != null) {
                return exactTable.matchesExact(actualMs, predictedMs)
            }
            return abs(actualMs - predictedMs) <= 2.0
        }

        fun recordObserved(actualMs: Double, prefetchHit: Boolean?) {
            if (!lastObservedMs.isNaN()) {
                val dt = actualMs - lastObservedMs
                if (dt in 4.0..250.0) {
                    if (smoothedDtMs.isNaN()) {
                        smoothedDtMs = dt
                        stableCadenceStreak = 1
                    } else if (abs(dt - smoothedDtMs) <= 1.8) {
                        smoothedDtMs = smoothedDtMs * 0.65 + dt * 0.35
                        stableCadenceStreak++
                    } else {
                        smoothedDtMs = dt
                        stableCadenceStreak = 1
                    }
                } else {
                    stableCadenceStreak = 0
                }
            }
            lastObservedMs = actualMs

            if (prefetchHit == true) {
                consecutiveTableMisses = 0
                if (adaptiveCooldownFrames > 0) adaptiveCooldownFrames--
            } else if (prefetchHit == false) {
                if (!tableDisabled) {
                    consecutiveTableMisses++
                    if (consecutiveTableMisses >= 3) {
                        tableDisabled = true
                    }
                } else {
                    stableCadenceStreak = 0
                    adaptiveCooldownFrames = 2
                }
            } else if (adaptiveCooldownFrames > 0) {
                adaptiveCooldownFrames--
            }
        }

        fun predictNextMs(currentMs: Double): Double? {
            if (!tableDisabled && exactTable != null) {
                return exactTable.nextAfter(currentMs)
            }
            if (adaptiveCooldownFrames > 0 || stableCadenceStreak < 2 || smoothedDtMs.isNaN()) {
                return null
            }
            return currentMs + smoothedDtMs
        }

        fun isUsingExactTable(): Boolean = !tableDisabled
    }

    internal data class SeekFrameDirective(
        val statusCode: Int,
        val bandTop: Int,
        val bandBottom: Int,
        val videoEffect: VideoDomEffect = VideoDomEffect.IDENTITY,
    )

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val cleaned = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (cleaned.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        val vMarker = cleaned.indexOf("|V:")
        val head = if (vMarker >= 0) cleaned.substring(0, vMarker) else cleaned
        val vfx = if (vMarker >= 0) {
            VideoDomEffect.parsePayload(cleaned.substring(vMarker + 3))
        } else {
            VideoDomEffect.IDENTITY
        }
        if (!head.contains(':')) {
            val code = head.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, vfx)
        }
        val parts = head.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, vfx)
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
  // Deterministic Mulberry32 PRNG so templates using Math.random() produce 100% identical
  // layouts across Tile Atlas iframes and multi-lane workers.
  var __piRandState = 0x6D2B79F5;
  Math.random = function(){
    __piRandState = (__piRandState + 0x6D2B79F5) | 0;
    var t = Math.imul(__piRandState ^ (__piRandState >>> 15), 1 | __piRandState);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296.0;
  };
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piAuthoredW = ${authoredW.coerceAtLeast(1)};
  var __piAuthoredH = ${authoredH.coerceAtLeast(1)};
  var __piRenderH = $renderH;
  var __piVideoCacheEls = null;
  var __piVideoCacheRev = -1;
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piChildListRev = 0;
  var __piDomObserver = null;
  var __piObserverLightMode = false;
  var __piBandCacheEls = null;
  var __piBandCacheRev = -1;
  var __piSilencingMedia = false;
  var __piNudgeTick = 0;
  window.__piStudioNudgeCompositor = function(){
    try {
      if (!document.body) return;
      var el = document.getElementById('__pi_viz_nudge');
      if (!el) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;opacity:0.004;background:#000;';
        document.body.appendChild(el);
      }
      __piNudgeTick = (__piNudgeTick + 1) & 1;
      el.style.transform = __piNudgeTick ? 'translateZ(0) translateY(0.1px)' : 'translateZ(0)';
    } catch(e){}
  };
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
    if (!im || (!force && __piDecodedImgs && __piDecodedImgs.has(im))) return null;
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    if (__piDecodedImgs) p.then(function(){ try { if (im.complete && im.naturalWidth > 0) __piDecodedImgs.add(im); } catch(_){} });
    return p;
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
  function syncTimedClips(sec){
    var sig = '';
    try {
      var nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration]');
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
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.type === 'attributes') {
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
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
      var els = __piBandCacheEls;
      if (!els || __piBandCacheRev !== __piChildListRev) {
        var rawEls = document.querySelectorAll('body *');
        els = [];
        for (var bi = 0; bi < rawEls.length; bi++) {
          var bEl = rawEls[bi];
          var bTag = bEl.tagName;
          if (bTag === 'SCRIPT' || bTag === 'STYLE' || bTag === 'META' || bTag === 'LINK' || bTag === 'VIDEO' || bTag === 'AUDIO' || bTag === 'SOURCE') continue;
          els.push(bEl);
        }
        __piBandCacheEls = els;
        __piBandCacheRev = __piChildListRev;
      }
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var tag = el.tagName;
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
  function ensureObserverMode(lightMode){
    if (!__piDomObserver || __piObserverLightMode === lightMode) return;
    try {
      __piDomObserver.disconnect();
      if (lightMode) {
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true
        });
      } else {
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeOldValue: true,
          characterData: true,
          characterDataOldValue: true
        });
      }
      __piObserverLightMode = lightMode;
    } catch(e){}
  }
  function computeVisualFrameSig(clipSig){
    try {
      // Never skip when imperative pixel buffers, SMIL/Lottie/Anime, or registered frame sources are present
      var hasImperative = Boolean(
        document.querySelector('canvas, animate, animateTransform, animateMotion') ||
        (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) ||
        (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) ||
        (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) ||
        (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) ||
        (window.__hfHasFrameSources && window.__hfHasFrameSources())
      );
      if (hasImperative) {
        ensureObserverMode(true);
        return null;
      }
      if (__piObserverLightMode) ensureObserverMode(false);
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      var parts = [clipSig, String(__piDomRev)];
      if (document.getAnimations) {
        var anims = document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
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
      return '2';
    }
    window.__piStudioSeekPending = 0;
    var videoFxSuffix = __piTransparentBg ? computeVideoDomEffectSuffix() : '';
    var visualSig = computeVisualFrameSig(clipSig);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return '3' + videoFxSuffix;
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    try { if (document.body) void document.body.offsetHeight; } catch(e){}
    if (__piReportDirtyBand) {
      return '1:' + computeVisibleVerticalBand() + videoFxSuffix;
    }
    return '1' + videoFxSuffix;
  };
  function __piParseCssAngleDeg(raw){
    if (!raw) return 0;
    var s = String(raw).trim().toLowerCase();
    var v = parseFloat(s);
    if (isNaN(v)) return 0;
    if (s.endsWith('rad')) return v * (180.0 / Math.PI);
    if (s.endsWith('grad')) return v * 0.9;
    if (s.endsWith('turn')) return v * 360.0;
    return v;
  }
  function __piParseCssFactor(raw, def){
    if (!raw) return def;
    var s = String(raw).trim();
    var v = parseFloat(s);
    if (isNaN(v)) return def;
    return s.endsWith('%') ? (v / 100.0) : v;
  }
  function __piAccumulateCssFilter(filterStr, acc){
    if (!filterStr || filterStr === 'none') return;
    var re = /([a-z-]+)\s*\(([^)]*)\)/gi;
    var m;
    while ((m = re.exec(filterStr)) !== null) {
      var fn = m[1].toLowerCase();
      var arg = (m[2] || '').trim();
      if (fn === 'brightness') acc.br *= Math.max(0, __piParseCssFactor(arg, 1));
      else if (fn === 'contrast') acc.ct *= Math.max(0, __piParseCssFactor(arg, 1));
      else if (fn === 'saturate') acc.sat *= Math.max(0, __piParseCssFactor(arg, 1));
      else if (fn === 'grayscale') acc.gray = Math.max(acc.gray, Math.min(1, Math.max(0, __piParseCssFactor(arg, 1))));
      else if (fn === 'sepia') acc.sep = Math.max(acc.sep, Math.min(1, Math.max(0, __piParseCssFactor(arg, 1))));
      else if (fn === 'hue-rotate') acc.hue += __piParseCssAngleDeg(arg);
      else if (fn === 'invert') acc.inv = Math.max(acc.inv, Math.min(1, Math.max(0, __piParseCssFactor(arg, 1))));
      else if (fn === 'blur') { var bp = parseFloat(arg); if (!isNaN(bp) && bp > 0) acc.blur += bp; }
      else if (fn === 'opacity') acc.op *= Math.min(1, Math.max(0, __piParseCssFactor(arg, 1)));
    }
  }
  function __piApplyNodeTransform(mat, node, cs){
    var hasT = cs.transform && cs.transform !== 'none';
    var hasTr = cs.translate && cs.translate !== 'none';
    var hasRo = cs.rotate && cs.rotate !== 'none';
    var hasSc = cs.scale && cs.scale !== 'none';
    if (!hasT && !hasTr && !hasRo && !hasSc) return;
    var ox = (node.offsetWidth || __piAuthoredW) * 0.5;
    var oy = (node.offsetHeight || __piAuthoredH) * 0.5;
    if (cs.transformOrigin) {
      var og = cs.transformOrigin.trim().split(/\s+/);
      var px = parseFloat(og[0]);
      var py = parseFloat(og[1]);
      if (!isNaN(px)) ox = px;
      if (!isNaN(py)) oy = py;
    }
    mat.translateSelf(ox, oy);
    if (hasTr) {
      var tp = cs.translate.trim().split(/\s+/);
      var tx = parseFloat(tp[0]) || 0;
      var ty = tp.length > 1 ? (parseFloat(tp[1]) || 0) : 0;
      if (tp[0] && tp[0].endsWith('%')) tx = (node.offsetWidth || __piAuthoredW) * (tx / 100.0);
      if (tp[1] && tp[1].endsWith('%')) ty = (node.offsetHeight || __piAuthoredH) * (ty / 100.0);
      mat.translateSelf(tx, ty);
    }
    if (hasRo) {
      var rp = cs.rotate.trim().split(/\s+/);
      var angToken = rp[rp.length - 1];
      mat.rotateSelf(__piParseCssAngleDeg(angToken));
    }
    if (hasSc) {
      var sp = cs.scale.trim().split(/\s+/);
      var sx = __piParseCssFactor(sp[0], 1);
      var sy = sp.length > 1 ? __piParseCssFactor(sp[1], sx) : sx;
      mat.scaleSelf(sx, sy);
    }
    if (hasT) {
      try { mat.multiplySelf(new DOMMatrix(cs.transform)); } catch(e){}
    }
    mat.translateSelf(-ox, -oy);
  }
  function computeVideoDomEffectSuffix(){
    try {
      if (typeof DOMMatrix !== 'function' || !document.body) return '';
      var videos = __piVideoCacheEls;
      if (!videos || __piVideoCacheRev !== __piChildListRev) {
        videos = Array.prototype.slice.call(document.querySelectorAll('video'));
        __piVideoCacheEls = videos;
        __piVideoCacheRev = __piChildListRev;
      }
      if (!videos || videos.length === 0) return '';
      var best = null;
      for (var vi = 0; vi < videos.length; vi++) {
        var vEl = videos[vi];
        if (vEl.closest && vEl.closest('.pi-hf-clip-hidden')) continue;
        var chain = [];
        var cur = vEl;
        var hidden = false;
        while (cur && cur !== document.body && cur !== document.documentElement) {
          var ccs = window.getComputedStyle(cur);
          if (!ccs || ccs.display === 'none' || (cur !== vEl && ccs.visibility === 'hidden')) {
            hidden = true;
            break;
          }
          chain.push({ el: cur, cs: ccs });
          cur = cur.parentElement;
        }
        if (hidden || chain.length === 0) continue;
        chain.reverse();
        var acc = { op: 1, br: 1, ct: 1, sat: 1, gray: 0, sep: 0, hue: 0, inv: 0, blur: 0 };
        var bodyCs = window.getComputedStyle(document.body);
        if (bodyCs) {
          var bop = parseFloat(bodyCs.opacity);
          if (!isNaN(bop)) acc.op *= Math.min(1, Math.max(0, bop));
          __piAccumulateCssFilter(bodyCs.filter, acc);
        }
        var mat = new DOMMatrix();
        var prevEl = document.body;
        for (var ci = 0; ci < chain.length; ci++) {
          var item = chain[ci];
          var el = item.el;
          var cs = item.cs;
          var eop = parseFloat(cs.opacity);
          if (!isNaN(eop)) acc.op *= Math.min(1, Math.max(0, eop));
          __piAccumulateCssFilter(cs.filter, acc);
          var dx = 0, dy = 0;
          if (el.offsetParent === prevEl) {
            dx = (el.offsetLeft || 0) - (prevEl.scrollLeft || 0);
            dy = (el.offsetTop || 0) - (prevEl.scrollTop || 0);
          } else if (prevEl !== document.body && el.offsetParent === prevEl.offsetParent) {
            dx = (el.offsetLeft || 0) - (prevEl.offsetLeft || 0) - (prevEl.scrollLeft || 0);
            dy = (el.offsetTop || 0) - (prevEl.offsetTop || 0) - (prevEl.scrollTop || 0);
          } else {
            dx = el.offsetLeft || 0;
            dy = el.offsetTop || 0;
          }
          if (dx !== 0 || dy !== 0) mat.translateSelf(dx, dy);
          __piApplyNodeTransform(mat, el, cs);
          prevEl = el;
        }
        var vw = vEl.offsetWidth || __piAuthoredW;
        var vh = vEl.offsetHeight || __piAuthoredH;
        var normM = new DOMMatrix()
          .scaleSelf(1.0 / __piAuthoredW, 1.0 / __piAuthoredH)
          .multiplySelf(mat)
          .scaleSelf(vw, vh);
        var invM = normM.inverse();
        if (!isFinite(invM.a) || !isFinite(invM.b) || !isFinite(invM.c) || !isFinite(invM.d) || !isFinite(invM.e) || !isFinite(invM.f)) {
          continue;
        }
        var cand = { invM: invM, acc: acc };
        if (!best || (best.acc.op <= 0.002 && acc.op > 0.002)) {
          best = cand;
          if (acc.op > 0.002) break;
        }
      }
      if (!best) return '';
      var im = best.invM;
      var a = best.acc;
      var isId = Math.abs(im.a - 1) < 1e-4 && Math.abs(im.c) < 1e-4 && Math.abs(im.e) < 1e-4 &&
        Math.abs(im.b) < 1e-4 && Math.abs(im.d - 1) < 1e-4 && Math.abs(im.f) < 1e-4 &&
        a.op > 0.999 && Math.abs(a.br - 1) < 1e-3 && Math.abs(a.ct - 1) < 1e-3 &&
        Math.abs(a.sat - 1) < 1e-3 && a.gray < 1e-3 && a.sep < 1e-3 &&
        Math.abs(a.hue) < 0.05 && a.inv < 1e-3 && a.blur < 0.05;
      if (isId) return '|V:I';
      var vals = [
        im.a, im.c, im.e, im.b, im.d, im.f,
        a.op, a.br, a.ct, a.sat, a.gray, a.sep, a.hue, a.inv,
        a.blur / __piAuthoredW
      ];
      for (var k = 0; k < vals.length; k++) {
        vals[k] = Number(vals[k]).toFixed(5);
      }
      return '|V:' + vals.join(',');
    } catch(e) {
      return '';
    }
  }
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
  window.addEventListener('message', function(ev){
    try {
      if (!ev || ev.data !== 'pi-studio-port' || !ev.ports || !ev.ports[0]) return;
      var port = ev.ports[0];
      port.onmessage = function(msgEv){
        var txt = String((msgEv && msgEv.data) || '');
        if (txt.indexOf('S:') === 0) {
          var parts = txt.split(':');
          var seq = parts[1];
          var targetMs = Number(parts[2]);
          var force = parts[3] === '1';
          var res = '1';
          try {
            res = window.__piStudioSeek ? String(window.__piStudioSeek(targetMs, force)) : '1';
          } catch(e) {
            res = 'ERR:' + String((e && e.message) || e);
          }
          port.postMessage('R:' + seq + ':' + res);
        } else if (txt.indexOf('P:') === 0) {
          var pseq = txt.split(':')[1];
          port.postMessage('P:' + pseq + ':' + (window.__piStudioSeekPending === 0 ? '1' : '0'));
        }
      };
      port.postMessage('READY');
    } catch(e){}
  });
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
