package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.C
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
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.pi.bridge.MediaPathResolver
import app.pi.PiActivityTracker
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
import java.util.concurrent.atomic.AtomicBooleanArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pi Media v4 — Unified Zero-Copy Hardware GLES Effects, VSYNC-Free RenderNode Subtitles,
 * Zero-Copy WebView OES Compositor, In-Pipeline Self-Check Frame Tap, and PCM Audio Fades.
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

    private const val UNIFIED_FRAG_SHADER = """
#version 100
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform float uTime;
uniform float uExposure;
uniform float uContrast;
uniform float uSaturation;
uniform float uWarmth;
uniform float uVignette;
uniform float uOpacity;
uniform float uCornerRadiusPx;
uniform float uFadeInSec;
uniform float uFadeOutSec;
uniform float uDurationSec;
uniform int uTransitionType;
uniform float uTransitionDelaySec;
uniform float uTransitionSec;
uniform int uOutDipType;
uniform float uOutDipStartSec;
uniform float uOutDipEndSec;
uniform int uPremultiplyAlpha;
varying vec2 vTexSamplingCoord;

float roundedBoxSdf(vec2 p, vec2 halfSize, float radius) {
    vec2 q = abs(p) - halfSize + vec2(radius);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - radius;
}

void main() {
    vec2 uv = vTexSamplingCoord;
    float alpha = uOpacity;
    float inDipMix = 0.0;
    vec3 inDipColor = vec3(0.0);
    float blurRadius = 0.0;
    float lumaFadeEase = -1.0;

    if (uTransitionType > 0 && uTransitionSec > 0.001) {
        float tLocal = uTime - uTransitionDelaySec;
        if (tLocal < uTransitionSec) {
            float p = clamp(tLocal / uTransitionSec, 0.0, 1.0);
            float ease = p * p * (3.0 - 2.0 * p);
            if (uTransitionType == 1) {
                alpha *= ease;
            } else if (uTransitionType == 2) {
                float edge = smoothstep(ease - 0.03, ease + 0.03, uv.x);
                alpha *= (1.0 - edge);
            } else if (uTransitionType == 3) {
                float edge = smoothstep(1.0 - ease - 0.03, 1.0 - ease + 0.03, uv.x);
                alpha *= edge;
            } else if (uTransitionType == 4) {
                float edge = smoothstep(ease - 0.03, ease + 0.03, uv.y);
                alpha *= (1.0 - edge);
            } else if (uTransitionType == 5) {
                float edge = smoothstep(1.0 - ease - 0.03, 1.0 - ease + 0.03, uv.y);
                alpha *= edge;
            } else if (uTransitionType == 6) {
                float sx = uv.x - (1.0 - ease);
                if (sx < 0.0) { alpha = 0.0; } else { uv.x = sx; }
            } else if (uTransitionType == 7) {
                float sx = uv.x + (1.0 - ease);
                if (sx > 1.0) { alpha = 0.0; } else { uv.x = sx; }
            } else if (uTransitionType == 8) {
                float sy = uv.y + (1.0 - ease);
                if (sy > 1.0) { alpha = 0.0; } else { uv.y = sy; }
            } else if (uTransitionType == 9) {
                float sy = uv.y - (1.0 - ease);
                if (sy < 0.0) { alpha = 0.0; } else { uv.y = sy; }
            } else if (uTransitionType == 10) {
                float scale = mix(1.35, 1.0, ease);
                uv = (uv - 0.5) * scale + 0.5;
                alpha *= ease;
            } else if (uTransitionType == 11) {
                float scale = mix(0.70, 1.0, ease);
                uv = (uv - 0.5) * scale + 0.5;
                alpha *= ease;
            } else if (uTransitionType == 12) {
                float dist = length(uv - 0.5);
                float rad = ease * 0.78;
                alpha *= (1.0 - smoothstep(rad - 0.03, rad + 0.03, dist));
            } else if (uTransitionType == 13) {
                float dist = length(uv - 0.5);
                float rad = (1.0 - ease) * 0.78;
                alpha *= smoothstep(rad - 0.03, rad + 0.03, dist);
            } else if (uTransitionType == 14) {
                blurRadius = (1.0 - ease) * 0.018;
                alpha *= ease;
            } else if (uTransitionType == 15) {
                float cells = mix(14.0, 220.0, ease * ease);
                uv = (floor(uv * cells) + 0.5) / cells;
                alpha *= ease;
            } else if (uTransitionType == 16) {
                lumaFadeEase = ease;
            } else if (uTransitionType == 17) {
                inDipMix = 1.0 - ease;
                inDipColor = vec3(0.0);
            } else if (uTransitionType == 18) {
                inDipMix = 1.0 - ease;
                inDipColor = vec3(1.0);
            }
        }
    }

    if (uFadeInSec > 0.001 && uTime < uFadeInSec) {
        alpha *= clamp(uTime / uFadeInSec, 0.0, 1.0);
    }
    if (uFadeOutSec > 0.001 && uDurationSec > 0.001 && uTime > (uDurationSec - uFadeOutSec)) {
        alpha *= clamp((uDurationSec - uTime) / uFadeOutSec, 0.0, 1.0);
    }

    vec2 clampedUv = clamp(uv, 0.0, 1.0);
    vec4 tex = texture2D(uTexSampler, clampedUv);
    vec3 col = tex.rgb;
    if (blurRadius > 0.0005) {
        vec3 acc = col * 0.36;
        acc += texture2D(uTexSampler, clamp(clampedUv + vec2(blurRadius, 0.0), 0.0, 1.0)).rgb * 0.16;
        acc += texture2D(uTexSampler, clamp(clampedUv - vec2(blurRadius, 0.0), 0.0, 1.0)).rgb * 0.16;
        acc += texture2D(uTexSampler, clamp(clampedUv + vec2(0.0, blurRadius), 0.0, 1.0)).rgb * 0.16;
        acc += texture2D(uTexSampler, clamp(clampedUv - vec2(0.0, blurRadius), 0.0, 1.0)).rgb * 0.16;
        col = acc;
    }

    if (lumaFadeEase >= 0.0) {
        float l = dot(col, vec3(0.2126, 0.7152, 0.0722));
        alpha *= smoothstep(0.0, 0.25, lumaFadeEase * 1.25 - (1.0 - l));
    }

    if (abs(uExposure) > 0.001) {
        col *= exp2(uExposure);
    }
    if (abs(uContrast - 1.0) > 0.001) {
        col = (col - 0.5) * uContrast + 0.5;
    }
    if (abs(uWarmth) > 0.001) {
        col.r += uWarmth * 0.09;
        col.g += uWarmth * 0.02;
        col.b -= uWarmth * 0.09;
    }
    if (abs(uSaturation - 1.0) > 0.001) {
        float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = mix(vec3(luma), col, uSaturation);
    }
    if (uVignette > 0.001) {
        vec2 centered = (uv - 0.5) * 2.0;
        float distSq = dot(centered, centered);
        float vig = clamp(1.0 - distSq * uVignette * 0.45, 0.0, 1.0);
        col *= vig;
    }
    if (inDipMix > 0.001) {
        col = mix(col, inDipColor, clamp(inDipMix, 0.0, 1.0));
    }
    if (uOutDipType > 0 && uOutDipEndSec > uOutDipStartSec && uTime >= uOutDipStartSec) {
        float dp = clamp((uTime - uOutDipStartSec) / (uOutDipEndSec - uOutDipStartSec), 0.0, 1.0);
        float dease = dp * dp * (3.0 - 2.0 * dp);
        vec3 dipCol = (uOutDipType == 2) ? vec3(1.0) : vec3(0.0);
        col = mix(col, dipCol, dease);
    }
    if (uCornerRadiusPx > 0.5) {
        vec2 px = (uv - 0.5) * uResolution;
        float sdf = roundedBoxSdf(px, uResolution * 0.5, uCornerRadiusPx);
        float mask = 1.0 - smoothstep(-1.0, 1.0, sdf);
        alpha *= mask;
    }

    float finalAlpha = clamp(alpha, 0.0, 1.0);
    vec3 finalRgb = clamp(col, 0.0, 1.0);
    if (uPremultiplyAlpha == 1) {
        finalRgb *= finalAlpha;
    }
    gl_FragColor = vec4(finalRgb, tex.a * finalAlpha);
}
"""

    internal fun transitionCodeFor(type: String?): Int = when (type?.trim()?.lowercase()) {
        "fade", "crossfade", "dissolve" -> 1
        "wipe_left", "wipe" -> 2
        "wipe_right" -> 3
        "wipe_up" -> 4
        "wipe_down" -> 5
        "slide_left", "slide", "push_left" -> 6
        "slide_right", "push_right" -> 7
        "slide_up", "push_up" -> 8
        "slide_down", "push_down" -> 9
        "zoom", "zoom_in" -> 10
        "zoom_out" -> 11
        "circle_open" -> 12
        "circle_close" -> 13
        "blur" -> 14
        "pixelize" -> 15
        "luma_fade" -> 16
        "fade_black", "dip_to_black", "fade_to_black" -> 17
        "fade_white", "dip_to_white", "fade_to_white", "flash" -> 18
        else -> 0
    }

    class PiUnifiedGlEffect(
        private val grade: StudioTimelineIr.ColorGradeIr = StudioTimelineIr.ColorGradeIr(),
        private val opacity: Float = 1f,
        private val cornerRadiusPx: Float = 0f,
        private val fadeInMs: Long = 0L,
        private val fadeOutMs: Long = 0L,
        private val durationMs: Long = 0L,
        private val transition: StudioTimelineIr.TransitionIr? = null,
        private val transitionDelayMs: Long = 0L,
        private val outDipType: Int = 0,
        private val outDipStartMs: Long = 0L,
        private val outDipEndMs: Long = 0L,
        private val premultiplyAlpha: Boolean = true,
    ) : GlEffect {

        fun isNoOp(): Boolean =
            grade.isIdentity() &&
                abs(opacity - 1f) < 0.001f &&
                cornerRadiusPx <= 0.5f &&
                fadeInMs <= 0L &&
                fadeOutMs <= 0L &&
                transitionCodeFor(transition?.type) == 0 &&
                outDipType == 0

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val transCode = transitionCodeFor(transition?.type)
            val transSec = ((transition?.durationMs ?: 0L).coerceAtLeast(0L)) / 1000f
            val transDelaySec = transitionDelayMs.coerceAtLeast(0L) / 1000f
            val dipStartSec = outDipStartMs.coerceAtLeast(0L) / 1000f
            val dipEndSec = outDipEndMs.coerceAtLeast(0L) / 1000f
            val premulInt = if (premultiplyAlpha) 1 else 0
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val program = GlProgram(VERTEX_SHADER, UNIFIED_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private var w = 1
                private var h = 1
                private var firstFrameUs: Long = Long.MIN_VALUE

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    w = inputWidth.coerceAtLeast(1)
                    h = inputHeight.coerceAtLeast(1)
                    return Size(w, h)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    if (firstFrameUs == Long.MIN_VALUE) {
                        firstFrameUs = presentationTimeUs
                    }
                    val localSec = ((presentationTimeUs - firstFrameUs).coerceAtLeast(0L)) / 1_000_000f
                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.setFloatsUniform("uResolution", floatArrayOf(w.toFloat(), h.toFloat()))
                        program.setFloatUniform("uTime", localSec)
                        program.setFloatUniform("uExposure", grade.exposure)
                        program.setFloatUniform("uContrast", grade.contrast)
                        program.setFloatUniform("uSaturation", grade.saturation)
                        program.setFloatUniform("uWarmth", grade.warmth)
                        program.setFloatUniform("uVignette", grade.vignette)
                        program.setFloatUniform("uOpacity", opacity)
                        program.setFloatUniform("uCornerRadiusPx", cornerRadiusPx)
                        program.setFloatUniform("uFadeInSec", fadeInMs / 1000f)
                        program.setFloatUniform("uFadeOutSec", fadeOutMs / 1000f)
                        program.setFloatUniform("uDurationSec", durationMs / 1000f)
                        program.setIntUniform("uTransitionType", transCode)
                        program.setFloatUniform("uTransitionDelaySec", transDelaySec)
                        program.setFloatUniform("uTransitionSec", transSec)
                        program.setIntUniform("uOutDipType", outDipType)
                        program.setFloatUniform("uOutDipStartSec", dipStartSec)
                        program.setFloatUniform("uOutDipEndSec", dipEndSec)
                        program.setIntUniform("uPremultiplyAlpha", premulInt)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("PiUnifiedGlEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    runCatching { program.delete() }
                }
            }
        }
    }

    private const val OES_COMPOSITE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform sampler2D uTexSampler;
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
varying vec2 vTexSamplingCoord;

void main() {
    vec4 base = texture2D(uTexSampler, vTexSamplingCoord);
    vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
    vec4 ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = ov.rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + base.rgb * (1.0 - a);
    gl_FragColor = vec4(outRgb, max(base.a, a));
}
"""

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

    // ----------------------------------------- Tier 2: VSYNC-Free RenderNode Subtitles ----

    class RenderNodeSubtitleEffect(
        private val tracks: List<StudioTimelineIr.SubtitleTrackIr>,
    ) : GlEffect {

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val program = GlProgram(VERTEX_SHADER, OES_COMPOSITE_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private val oesTexId = createOesTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private var hwRenderer: HardwareRenderer? = null
                private var renderNode: RenderNode? = null
                private var width = 1080
                private var height = 1920
                private var lastRenderKey: String? = null
                private var hasDrawnOnce = false

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    width = inputWidth.coerceAtLeast(64)
                    height = inputHeight.coerceAtLeast(64)
                    surfaceTexture.setDefaultBufferSize(width, height)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hwRenderer == null) {
                        val node = RenderNode("PiStudioSubtitles").apply {
                            setPosition(0, 0, width, height)
                            setHasOverlappingRendering(true)
                        }
                        val renderer = HardwareRenderer().apply {
                            setSurface(surface)
                            setContentRoot(node)
                            setOpaque(false)
                        }
                        renderNode = node
                        hwRenderer = renderer
                    }
                    lastRenderKey = null
                    return Size(width, height)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val timeMs = presentationTimeUs / 1000L
                    val activeKey = computeSubtitleKey(tracks, timeMs)
                    if (activeKey != lastRenderKey || !hasDrawnOnce) {
                        renderSubtitlesToSurface(timeMs)
                        runCatching {
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                        }
                        lastRenderKey = activeKey
                        hasDrawnOnce = true
                    }
                    val overlayAlpha = if (activeKey.isEmpty()) 0f else 1f
                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
                        program.setFloatsUniform("uOverlayMatrix", stMatrix)
                        program.setFloatUniform("uOverlayAlpha", overlayAlpha)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("RenderNodeSubtitleEffect draw failed: ${err.message}", err)
                    }
                }

                private fun renderSubtitlesToSurface(timeMs: Long) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val node = renderNode
                        val renderer = hwRenderer
                        if (node != null && renderer != null) {
                            node.setPosition(0, 0, width, height)
                            val canvas = node.beginRecording(width, height)
                            try {
                                drawSubtitlesOnCanvas(canvas, width, height, tracks, timeMs)
                            } finally {
                                node.endRecording()
                            }
                            renderer.createRenderRequest()
                                .setWaitForPresent(true)
                                .syncAndDraw()
                            return
                        }
                    }
                    val canvas = surface.lockHardwareCanvas()
                    try {
                        drawSubtitlesOnCanvas(canvas, width, height, tracks, timeMs)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                }

                override fun release() {
                    super.release()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { hwRenderer?.destroy() }
                        runCatching { renderNode?.discardDisplayList() }
                    }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { program.delete() }
                }
            }
        }
    }

    private fun computeSubtitleKey(tracks: List<StudioTimelineIr.SubtitleTrackIr>, timeMs: Long): String {
        val sb = StringBuilder()
        for ((idx, track) in tracks.withIndex()) {
            val cue = track.cues.firstOrNull { timeMs in it.startMs..it.endMs } ?: continue
            sb.append(idx).append(':').append(cue.startMs).append(':')
            if (track.karaoke && cue.words.isNotEmpty()) {
                val activeWordIdx = cue.words.indexOfLast { timeMs >= it.startMs }
                sb.append('w').append(activeWordIdx)
            }
            sb.append('|')
        }
        return sb.toString()
    }

    private fun drawSubtitlesOnCanvas(
        canvas: Canvas,
        width: Int,
        height: Int,
        tracks: List<StudioTimelineIr.SubtitleTrackIr>,
        timeMs: Long,
    ) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val scale = (width / 1080f).coerceIn(0.45f, 3.0f)
        for (track in tracks) {
            val cue = track.cues.firstOrNull { timeMs in it.startMs..it.endMs } ?: continue
            if (cue.text.isBlank()) continue
            val fontSize = (track.fontSizePx * scale).coerceIn(18f, 180f)
            val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                textSize = fontSize
                color = track.colorArgb
                typeface = if (track.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            val strokePaint = TextPaint(fillPaint).apply {
                style = Paint.Style.STROKE
                strokeWidth = (track.strokeWidthPx * scale).coerceIn(0f, 24f)
                strokeJoin = Paint.Join.ROUND
                color = track.strokeColorArgb
            }
            val maxTextWidth = (width * 0.88f).roundToInt().coerceAtLeast(64)
            val layout = StaticLayout.Builder.obtain(cue.text, 0, cue.text.length, fillPaint, maxTextWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.15f)
                .setIncludePad(false)
                .build()

            val textBlockH = layout.height.toFloat()
            var maxLineW = 0f
            for (line in 0 until layout.lineCount) {
                maxLineW = max(maxLineW, layout.getLineWidth(line))
            }
            val centerX = width * 0.5f
            val centerY = (height * track.yFraction).coerceIn(textBlockH * 0.5f + 24f, height - textBlockH * 0.5f - 24f)
            val topY = centerY - textBlockH * 0.5f

            if (Color.alpha(track.bgColorArgb) > 0) {
                val padX = fontSize * 0.48f
                val padY = fontSize * 0.24f
                val bgRect = RectF(
                    centerX - maxLineW * 0.5f - padX,
                    topY - padY,
                    centerX + maxLineW * 0.5f + padX,
                    topY + textBlockH + padY,
                )
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = track.bgColorArgb
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(bgRect, fontSize * 0.28f, fontSize * 0.28f, bgPaint)
            }

            canvas.save()
            canvas.translate((width - maxTextWidth) * 0.5f, topY)
            if (track.strokeWidthPx > 0.1f) {
                val strokeLayout = StaticLayout.Builder.obtain(cue.text, 0, cue.text.length, strokePaint, maxTextWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.15f)
                    .setIncludePad(false)
                    .build()
                strokeLayout.draw(canvas)
            }
            if (track.karaoke && cue.words.isNotEmpty()) {
                val activeWord = cue.words.firstOrNull { timeMs in it.startMs..it.endMs }
                val styled = android.text.SpannableString(cue.text)
                if (activeWord != null) {
                    val s = activeWord.charStart.coerceIn(0, cue.text.length)
                    val e = activeWord.charEnd.coerceIn(s, cue.text.length)
                    if (e > s) {
                        styled.setSpan(
                            android.text.style.ForegroundColorSpan(track.highlightColorArgb),
                            s,
                            e,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
                val karaokeLayout = StaticLayout.Builder.obtain(styled, 0, styled.length, fillPaint, maxTextWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.15f)
                    .setIncludePad(false)
                    .build()
                karaokeLayout.draw(canvas)
            } else {
                layout.draw(canvas)
            }
            canvas.restore()
        }
    }

    // ----------------------------------------- Tier 3 / Tier 1 Static: Zero-Copy WebView OES ----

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
    ) : GlEffect {

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = MediaPathResolver.currentRequestCwd()
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val program = GlProgram(VERTEX_SHADER, OES_COMPOSITE_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private val oesTexId = createOesTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val frameAvailable = AtomicBoolean(false)
                private val frameLock = Object()
                private val webViewRef = AtomicReference<WebView?>(null)
                private val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
                private val presentationRef = AtomicReference<android.app.Presentation?>(null)
                private var useSoftwareCanvasFallback = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Long.MIN_VALUE
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)

                init {
                    surfaceTexture.setOnFrameAvailableListener {
                        synchronized(frameLock) {
                            frameAvailable.set(true)
                            frameLock.notifyAll()
                        }
                    }
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    renderW = inputWidth.coerceIn(64, 4096)
                    renderH = inputHeight.coerceIn(64, 4096)
                    surfaceTexture.setDefaultBufferSize(renderW, renderH)
                    if (!initialized) {
                        initialized = true
                        initOffscreenWebView(appContext, renderW, renderH)
                    }
                    return Size(renderW, renderH)
                }

                private fun initOffscreenWebView(ctx: Context, w: Int, h: Int) {
                    PiWebViewBootstrap.ensureWholeDocumentDraw()
                    val readyLatch = CountDownLatch(1)
                    val loadError = AtomicReference<Throwable?>(null)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    val preparedHtml = injectDeterministicClockShim(html, authoredWidth, authoredHeight, w, h, transparentBackground)

                    mainHandler.post {
                        try {
                            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            val vd = dm?.createVirtualDisplay(
                                "PiStudioOes_${System.nanoTime()}",
                                w,
                                h,
                                160,
                                surface,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                            )
                            val activity = PiActivityTracker.currentActivity()
                            val presContext: Context? = when {
                                vd == null -> null
                                activity != null && !activity.isFinishing && !activity.isDestroyed -> activity
                                else -> null
                            }
                            val hostContext: Context = if (vd != null && presContext != null) {
                                virtualDisplayRef.set(vd)
                                presContext.createDisplayContext(vd.display)
                            } else {
                                vd?.release()
                                useSoftwareCanvasFallback = true
                                ctx
                            }

                            val wv = WebView(hostContext).apply {
                                setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else Color.BLACK)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = false
                                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                                settings.textZoom = 100
                                settings.offscreenPreRaster = true
                                setLayerType(
                                    if (useSoftwareCanvasFallback) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_HARDWARE,
                                    null,
                                )
                                webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val req = request ?: return null
                                        return WebViewLocalMediaResponder.intercept(ctx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        view?.postDelayed({ readyLatch.countDown() }, 40L)
                                    }
                                }
                            }
                            webViewRef.set(wv)

                            if (vd != null && presContext != null && !useSoftwareCanvasFallback) {
                                val pres = object : android.app.Presentation(presContext, vd.display) {
                                    override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                        super.onCreate(savedInstanceState)
                                        window?.setBackgroundDrawableResource(android.R.color.transparent)
                                        setContentView(wv, android.view.ViewGroup.LayoutParams(w, h))
                                    }
                                }
                                presentationRef.set(pres)
                                try {
                                    pres.show()
                                } catch (_: Throwable) {
                                    useSoftwareCanvasFallback = true
                                    runCatching { pres.dismiss() }
                                    presentationRef.set(null)
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                    layoutSoftwareWebView(wv, w, h)
                                }
                            } else {
                                layoutSoftwareWebView(wv, w, h)
                            }

                            wv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                        } catch (t: Throwable) {
                            loadError.set(t)
                            readyLatch.countDown()
                        }
                    }

                    val loaded = readyLatch.await(12, TimeUnit.SECONDS)
                    if (!loaded) {
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init timed out (12s)")
                    }
                    loadError.get()?.let { err ->
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init failed: ${err.message}", err)
                    }
                    waitJsFrame(0L)
                }

                private fun releaseWebViewOnMain() {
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
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(1500, TimeUnit.MILLISECONDS)
                }

                private fun layoutSoftwareWebView(wv: WebView, w: Int, h: Int) {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    wv.measure(wSpec, hSpec)
                    wv.layout(0, 0, w, h)
                }

                private fun waitJsFrame(targetMs: Long) {
                    val wv = webViewRef.get() ?: return
                    val jsLatch = CountDownLatch(1)
                    synchronized(frameLock) {
                        frameAvailable.set(false)
                    }
                    mainHandler.post {
                        val js = "window.__piStudioSeek && window.__piStudioSeek($targetMs);"
                        wv.evaluateJavascript(js) {
                            wv.invalidate()
                            if (useSoftwareCanvasFallback) {
                                // Yield via postDelayed(4ms) so Compose/UI input events are never starved.
                                wv.postDelayed({
                                    drawWebViewToSurfaceFallback(wv)
                                    jsLatch.countDown()
                                }, 4L)
                            } else {
                                wv.postOnAnimation { jsLatch.countDown() }
                            }
                        }
                    }
                    jsLatch.await(300, TimeUnit.MILLISECONDS)
                    if (!useSoftwareCanvasFallback) {
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                frameLock.wait(28)
                            }
                        }
                    }
                    runCatching {
                        surfaceTexture.updateTexImage()
                        surfaceTexture.getTransformMatrix(stMatrix)
                    }
                }

                private fun drawWebViewToSurfaceFallback(wv: WebView) {
                    runCatching {
                        val canvas = surface.lockCanvas(null)
                        try {
                            canvas.drawColor(if (transparentBackground) Color.TRANSPARENT else Color.BLACK, PorterDuff.Mode.CLEAR)
                            wv.draw(canvas)
                        } finally {
                            surface.unlockCanvasAndPost(canvas)
                        }
                    }
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs

                    if (staticSinglePaint) {
                        if (!staticPainted) {
                            waitJsFrame(globalMs)
                            staticPainted = true
                        }
                    } else if (globalMs != lastSeekMs) {
                        waitJsFrame(globalMs)
                        lastSeekMs = globalMs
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
                        program.setFloatsUniform("uOverlayMatrix", stMatrix)
                        program.setFloatUniform("uOverlayAlpha", alpha)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    releaseWebViewOnMain()
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { program.delete() }
                }
            }
        }
    }

    internal fun injectDeterministicClockShim(
        html: String,
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        transparentBg: Boolean,
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        val bgCss = if (transparentBg) "background:transparent!important;" else ""
        val scaleCss = if (abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002) {
            "transform-origin:0 0;transform:scale($sx,$sy);"
        } else {
            ""
        }
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0;padding:0;width:${renderW}px;height:${renderH}px;overflow:hidden;$bgCss}
body{margin:0;padding:0;width:${authoredW}px;height:${authoredH}px;overflow:hidden;$bgCss$scaleCss}
.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
<script data-pi-studio-shim="1">
(function(){
  window.__piStudioTimeMs = 0;
  window.__hf = window.__hf || { buildReady: {} };
  if (!window.__hf.buildReady) window.__hf.buildReady = {};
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
    try {
      var nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration]');
      if (!nodes || nodes.length === 0) return;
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
        if (item.active) {
          item.el.classList.remove('pi-hf-clip-hidden');
        } else {
          item.el.classList.add('pi-hf-clip-hidden');
        }
      }
    } catch(e){}
  }
  window.__piStudioSeek = function(ms){
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    syncTimedClips(sec);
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
              var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start]');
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
      if (Array.isArray(window.__hfLottie)) {
        for (var li = 0; li < window.__hfLottie.length; li++) {
          var lp = window.__hfLottie[li];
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
      }
    } catch(e){}
    try {
      if (Array.isArray(window.__hfAnime)) {
        for (var ai = 0; ai < window.__hfAnime.length; ai++) {
          var an = window.__hfAnime[ai];
          if (an && typeof an.seek === 'function') an.seek(ms);
        }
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
        detail: { time: sec, ms: ms, waitUntil: function(_p) {} }
      }));
    } catch(e){}
    try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
    try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
    try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
    try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
    try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
    try {
      var vids = document.querySelectorAll('video');
      for (var v = 0; v < vids.length; v++) {
        vids[v].style.visibility = 'hidden';
      }
    } catch(e){}
    return 1;
  };
  document.addEventListener('DOMContentLoaded', function(){ syncTimedClips(window.__piStudioTimeMs / 1000.0); });
})();
</script>
""".trimIndent()
        val headClose = html.indexOf("</head>", ignoreCase = true)
        return if (headClose >= 0) {
            html.substring(0, headClose) + shim + html.substring(headClose)
        } else {
            "<!doctype html><html><head>$shim</head><body>$html</body></html>"
        }
    }

    // ----------------------------------------- In-Pipeline Zero-Redundant-Pass Frame Tap ----

    private const val PASSTHROUGH_FRAG_SHADER = """
#version 100
precision mediump float;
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
        private val capturedFlags = AtomicBooleanArray(sortedTargets.size)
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

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    w = inputWidth.coerceAtLeast(1)
                    h = inputHeight.coerceAtLeast(1)
                    return Size(w, h)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()

                        val nowMs = presentationTimeUs / 1000L
                        // Share capturedFlags across GL reconfigures so each requested timestamp is captured AT MOST once!
                        for (i in sortedTargets.indices) {
                            if (nowMs < sortedTargets[i]) break
                            if (!capturedFlags.get(i) && capturedFlags.compareAndSet(i, false, true)) {
                                captureCurrentFramebufferAsync(i, sortedTargets[i], nowMs, w, h)
                            }
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("InPipelineFrameTapEffect draw failed: ${err.message}", err)
                    }
                }

                private fun captureCurrentFramebufferAsync(targetIdx: Int, reqMs: Long, actualMs: Long, width: Int, height: Int) {
                    val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
                    GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                    buf.rewind()
                    runCatching {
                        encodeExecutor.submit {
                            runCatching {
                                outputDir.mkdirs()
                                val rawBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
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
                                val scaled = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                Canvas(scaled).drawBitmap(rawBmp, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                                rawBmp.recycle()

                                val outFile = if (explicitOutputFile != null && sortedTargets.size == 1) {
                                    explicitOutputFile.also { it.parentFile?.mkdirs() }
                                } else {
                                    File(outputDir, "verify_${targetIdx}_${actualMs}ms.jpg")
                                }
                                FileOutputStream(outFile).use { fos ->
                                    scaled.compress(compressFormat, compressQuality, fos)
                                }
                                scaled.recycle()
                                capturedFrames.add(CapturedFrame(reqMs, actualMs, outFile, targetW, targetH))
                            }
                        }
                    }
                }

                override fun release() {
                    super.release()
                    runCatching { program.delete() }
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
        private val duckWindowsMs: List<LongRange> = emptyList(),
        private val duckGainLinear: Float = 0.2f,
    ) : BaseAudioProcessor() {

        private var sampleRate = 48_000
        private var channels = 2
        private var isFloat = false
        private var processedFrames = 0L

        fun isNoOp(): Boolean =
            abs(volume - 1f) < 0.001f &&
                fadeInMs <= 0L &&
                fadeOutMs <= 0L &&
                duckWindowsMs.isEmpty()

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
            ) {
                throw UnhandledAudioFormatException(inputAudioFormat)
            }
            sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
            channels = inputAudioFormat.channelCount.coerceAtLeast(1)
            isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            return inputAudioFormat
        }

        override fun onFlush(streamMetadata: StreamMetadata) {
            val offsetUs = streamMetadata.positionOffsetUs
            processedFrames = if (offsetUs != C.TIME_UNSET && offsetUs >= 0L) {
                (offsetUs * sampleRate.toLong()) / 1_000_000L
            } else {
                0L
            }
        }

        override fun onReset() {
            processedFrames = 0L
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

            for (f in 0 until frameCount) {
                val curFrame = processedFrames + f
                var gain = volume
                if (fadeInFrames > 0L && curFrame < fadeInFrames) {
                    gain *= (curFrame.toFloat() / fadeInFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (fadeOutFrames > 0L && totalFrames > 0L && curFrame > (totalFrames - fadeOutFrames)) {
                    gain *= ((totalFrames - curFrame).toFloat() / fadeOutFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (duckWindowsMs.isNotEmpty()) {
                    val curMs = (curFrame * 1000L) / sampleRate
                    if (duckWindowsMs.any { curMs in it }) {
                        gain *= duckGainLinear
                    }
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
            processedFrames += frameCount
            out.flip()
        }
    }
}
