package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.OverlaySettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.DefaultGainProvider
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.Size as Media3Size
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.AlphaScale
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GaussianBlur
import androidx.media3.effect.GaussianBlurWithFrameOverlaid
import androidx.media3.effect.GlEffect
import androidx.media3.effect.LanczosResample
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.TimestampWrapper
import androidx.media3.exoplayer.audio.ChannelMappingAudioProcessor
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import com.google.common.primitives.ImmutableIntArray
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure 1:1 passthrough to official Jetpack Media3 1.11.1 GPU effects (`androidx.media3.effect.*`),
 * audio processors (`androidx.media3.common.audio.*` / `exoplayer.audio.*`), and [SpeedProvider] /
 * [SpeedProviderUtil] — zero custom GLSL shaders, zero custom drawing, zero custom audio DSP.
 */
@OptIn(UnstableApi::class)
object StudioMedia3Effects {

    /** Media3 `OverlayShaderProgram.MAX_OVERLAY_SAMPLERS` hard limit per `OverlayEffect` instance. */
    internal const val MAX_SDR_OVERLAYS_PER_EFFECT = 15

    /** Sentinel timestamp meaning "end of clip/timeline duration" for `from`/`to` shorthand keyframes. */
    internal const val IMPLICIT_END_TIME_MS = -1L

    val SUPPORTED_VIDEO_EFFECT_TYPES = setOf(
        "crop", "scale_rotate", "fit", "lanczos", "brightness", "contrast", "hsl", "rgb",
        "filter", "lut", "blur", "blur_bg", "alpha", "fps", "text", "image",
    )

    val SUPPORTED_AUDIO_EFFECT_TYPES = setOf(
        "skip_silence", "pitch", "channel_mix", "channel_map", "gain_curve",
    )

    val SUPPORTED_EASINGS = setOf(
        "linear",
        "ease_in", "ease_out", "ease_in_out",
        "quad_in", "quad_out", "quad_in_out",
        "cubic_in", "cubic_out", "cubic_in_out",
        "sine_in", "sine_out", "sine_in_out",
        "hold", "step",
    )

    // Effects that drop frames or change frame size break TimestampWrapperShaderProgram's
    // FrameCache copy path / pending-frame counters (verified from Media3 1.11.1 source).
    // Note: `scale_rotate` supports timed/keyframed intervals natively via MatrixTransformation
    // with constant output dimensions (no TimestampWrapper needed).
    private val UNWRAPPABLE_BY_TIMESTAMP = setOf("crop", "fit", "lanczos", "fps", "blur_bg")

    // Effects whose Media3 1.11.1 shader programs reject HDR (useHdr=true) or assume SDR range.
    // `hsl` uses HDR-safe BT.709/BT.2020 multiplicative RgbMatrix; static/dynamic TextOverlay
    // natively supports HDR (OverlayShaderProgram.HDR_TYPE_TEXT); SDR BitmapOverlay does not.
    private val SDR_ONLY_VIDEO_EFFECT_TYPES = setOf("brightness", "contrast", "lut", "image")

    private val IDENTITY_4X4 = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    private val HIDDEN_OVERLAY_SETTINGS: StaticOverlaySettings = StaticOverlaySettings.Builder()
        .setAlphaScale(0f)
        .build()

    data class TransformKeyframe(
        val timeMs: Long,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotationDegrees: Float = 0f,
        val translateX: Float = 0f,
        val translateY: Float = 0f,
        val pivotX: Float = 0f,
        val pivotY: Float = 0f,
        val easing: String = "linear",
    )

    data class ColorKeyframe(
        val timeMs: Long,
        val value: Float = 0f,
        val hue: Float = 0f,
        val saturation: Float = 0f,
        val lightness: Float = 0f,
        val red: Float = 1f,
        val green: Float = 1f,
        val blue: Float = 1f,
        val easing: String = "linear",
    )

    data class OverlayKeyframe(
        val timeMs: Long,
        val x: Float = 0f,
        val y: Float = 0f,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotationDegrees: Float = 0f,
        val alpha: Float = 1f,
        val easing: String = "linear",
    )

    data class PipKeyframe(
        val timeMs: Long,
        val x: Float = 0f,
        val y: Float = 0f,
        val w: Float = 1f,
        val h: Float = 1f,
        val alpha: Float = 1f,
        val rotationDegrees: Float = 0f,
        val easing: String = "linear",
    )

    data class VideoEffectSpec(
        val type: String,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val left: Float = -1f, val right: Float = 1f, val bottom: Float = -1f, val top: Float = 1f,
        val scaleX: Float = 1f, val scaleY: Float = 1f, val rotationDegrees: Float = 0f,
        val translateX: Float = 0f, val translateY: Float = 0f,
        val pivotX: Float = 0f, val pivotY: Float = 0f,
        val flipX: Boolean = false, val flipY: Boolean = false,
        val keepSize: Boolean = false,
        val width: Int = 0, val height: Int = 0, val flexibleOrientation: Boolean = false,
        val value: Float = 0f,
        val hue: Float = 0f, val saturation: Float = 0f, val lightness: Float = 0f,
        val red: Float = 1f, val green: Float = 1f, val blue: Float = 1f,
        val mode: String = "",
        val path: String = "",
        val sigma: Float = 8f, val numStdDev: Float = 2f,
        val targetFps: Float = 24f,
        val inputFps: Float = 0f,
        val text: String = "", val color: String = "#FFFFFF", val backgroundColor: String = "",
        val sizePx: Int = 48, val bold: Boolean = false,
        val x: Float = 0f, val y: Float = 0f, val alpha: Float = 1f,
        val overlayAnchorX: Float = 0f, val overlayAnchorY: Float = 0f,
        val fadeInMs: Long = 0L, val fadeOutMs: Long = 0L,
        val easing: String = "linear",
        val transformKeyframes: List<TransformKeyframe> = emptyList(),
        val colorKeyframes: List<ColorKeyframe> = emptyList(),
        val overlayKeyframes: List<OverlayKeyframe> = emptyList(),
    ) {
        fun requiresSdrToneMap(): Boolean =
            type in SDR_ONLY_VIDEO_EFFECT_TYPES || (type == "filter" && mode == "inverted")

        fun isOverlay(): Boolean = type == "text" || type == "image"

        fun usesDynamicMatrixTransform(): Boolean =
            type == "scale_rotate" && (
                transformKeyframes.isNotEmpty() ||
                    keepSize ||
                    flipX ||
                    flipY ||
                    abs(translateX) > 1e-4f ||
                    abs(translateY) > 1e-4f ||
                    abs(pivotX) > 1e-4f ||
                    abs(pivotY) > 1e-4f ||
                    startMs != null ||
                    endMs != null
                )

        fun isTimeVarying(): Boolean =
            transformKeyframes.isNotEmpty() ||
                colorKeyframes.isNotEmpty() ||
                overlayKeyframes.isNotEmpty() ||
                fadeInMs > 0L ||
                fadeOutMs > 0L ||
                startMs != null ||
                endMs != null

        fun isActiveAt(timeMs: Long): Boolean {
            if (startMs == null && endMs == null) return true
            val s = startMs ?: 0L
            val e = endMs ?: Long.MAX_VALUE
            return timeMs in s..e
        }

        fun fingerprint(): String = toString()
    }

    data class FadeSpanSpec(val startMs: Long, val durationMs: Long, val mode: String)

    data class AudioEffectSpec(
        val type: String,
        val minSilenceMs: Long = 150L,
        val silenceRetentionRatio: Float = 0.2f,
        val maxSilenceToKeepMs: Long = 2_000L,
        val minVolumePct: Int = 10,
        val silenceThreshold: Int = 1024,
        val pitch: Float = 1f,
        val outputSampleRateHz: Int = SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE,
        val mode: String = "",
        val inputChannels: Int = 2,
        val outputChannels: Int = 2,
        val matrix: List<Float> = emptyList(),
        val pan: Float = 0f,
        val channels: List<Int> = emptyList(),
        val gain: Float = 1f,
        val fades: List<FadeSpanSpec> = emptyList(),
    ) {
        fun fingerprint(): String = toString()
    }

    data class SpeedSegmentSpec(val startMs: Long, val endMs: Long? = null, val speed: Float) {
        fun fingerprint(): String = toString()
    }

    data class VolumeAutomationPoint(
        val timeMs: Long,
        val value: Float,
        val curve: Float = 0f,
    ) {
        fun fingerprint(): String = "$timeMs:$value:$curve"
    }

    // --------------------------------------------------- Helpers ----

    private const val LUT_CUBE_CACHE_MAX = 8

    private data class FileStamp(val path: String, val size: Long, val lastModified: Long)

    private const val OVERLAY_IMAGE_CACHE_MAX = 8
    private const val OVERLAY_IMAGE_CACHE_MAX_BYTES = 48L * 1024L * 1024L

    private val lutCubeCacheLock = Any()
    private val lutCubeCache = object : LinkedHashMap<FileStamp, Array<Array<IntArray>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FileStamp, Array<Array<IntArray>>>?): Boolean =
            size > LUT_CUBE_CACHE_MAX
    }
    private val overlayImageCache = object : LinkedHashMap<FileStamp, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FileStamp, Bitmap>?): Boolean =
            size > OVERLAY_IMAGE_CACHE_MAX
    }

    private fun trimOverlayImageCacheLocked() {
        var totalBytes = 0L
        for (b in overlayImageCache.values) {
            if (!b.isRecycled) totalBytes += b.allocationByteCount.toLong()
        }
        val it = overlayImageCache.entries.iterator()
        while (totalBytes > OVERLAY_IMAGE_CACHE_MAX_BYTES && it.hasNext()) {
            val e = it.next()
            val b = e.value
            if (!b.isRecycled) totalBytes -= b.allocationByteCount.toLong()
            it.remove()
        }
    }

    /** Clears parsed immutable LUT cubes and decoded overlay bitmaps (never recycles in-flight bitmaps). */
    internal fun clearCaches() {
        synchronized(lutCubeCacheLock) {
            lutCubeCache.clear()
            overlayImageCache.clear()
        }
    }

    private fun MutableList<StudioTimelineIr.LintIssue>.err(rule: String, message: String) {
        add(StudioTimelineIr.LintIssue(severity = "error", rule = rule, message = message))
    }

    private fun JSONObject.optFloat(key: String, def: Float, minV: Float = -Float.MAX_VALUE, maxV: Float = Float.MAX_VALUE): Float {
        val raw = optDouble(key, def.toDouble())
        return (if (raw.isFinite()) raw.toFloat() else def).coerceIn(minV, maxV)
    }

    private fun JSONObject.optNonNegLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key, -1L).takeIf { it >= 0L } else null

    /** Maps declarative `fit` mode (`contain` / `cover` / `stretch`) to official Media3 `Presentation.LAYOUT_*`. */
    internal fun resolvePresentationLayout(mode: String?): Int = when (mode?.trim()?.lowercase(Locale.US)) {
        "cover", "crop", "fill_crop" -> Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
        "stretch", "fill" -> Presentation.LAYOUT_STRETCH_TO_FIT
        else -> Presentation.LAYOUT_SCALE_TO_FIT
    }

    /**
     * Returns true when `inputFps / targetFps` is an integer >= 2 so Media3's official
     * `FrameDropEffect.createSimpleFrameDropEffect(inputFps, targetFps)` can be used.
     */
    internal fun shouldUseSimpleFrameDrop(inputFps: Float, targetFps: Float): Boolean {
        if (!inputFps.isFinite() || !targetFps.isFinite() || inputFps <= 0f || targetFps <= 0f) return false
        val ratio = inputFps / targetFps
        if (ratio < 1.98f) return false
        val nearest = ratio.roundToInt()
        return nearest >= 2 && abs(ratio - nearest.toFloat()) <= 0.02f
    }

    /** Returns true if any constant or segmented speed exceeds 1.01x (Media3 `EditedMediaItem.setFrameRate` cap). */
    internal fun hasSpeedUp(baseSpeed: Float, segments: List<SpeedSegmentSpec>): Boolean =
        baseSpeed > 1.01f || segments.any { it.speed > 1.01f }

    // --------------------------------------------------- Pure-JVM Easing & Keyframe Math ----

    internal fun applyEasing(u: Float, easing: String): Float {
        val t = u.coerceIn(0f, 1f)
        return when (easing.lowercase(Locale.US)) {
            "hold", "step" -> if (t >= 1f) 1f else 0f
            "quad_in" -> t * t
            "quad_out" -> 1f - (1f - t) * (1f - t)
            "quad_in_out" -> if (t < 0.5f) 2f * t * t else 1f - ((-2f * t + 2f).let { it * it } * 0.5f)
            "ease_in", "cubic_in" -> t * t * t
            "ease_out", "cubic_out" -> 1f - (1f - t).let { it * it * it }
            "ease_in_out", "cubic_in_out" -> if (t < 0.5f) 4f * t * t * t else 1f - ((-2f * t + 2f).let { it * it * it } * 0.5f)
            "sine_in" -> (1.0 - cos((t * PI) * 0.5)).toFloat()
            "sine_out" -> sin((t * PI) * 0.5).toFloat()
            "sine_in_out" -> (-(cos(PI * t) - 1.0) * 0.5).toFloat()
            else -> t
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun resolveKeyframeTimeMs(rawTimeMs: Long, totalDurationMs: Long): Long =
        if (rawTimeMs == IMPLICIT_END_TIME_MS) totalDurationMs.coerceAtLeast(1L) else rawTimeMs.coerceAtLeast(0L)

    /**
     * Pure-JVM multiplicative Rec.709 / Rec.2020 `RgbMatrix` replacing Media3's additive `HslAdjustment`.
     *
     * Fixes gray/white wall 8-bit chroma noise blowup: for any neutral gray `(v, v, v)`, both
     * multiplicative saturation and Rodrigues hue rotation around `(1, 1, 1)/sqrt(3)` leave `(v, v, v)`
     * strictly invariant. Supports 10-bit HDR natively using BT.2020 luminance weights when `useHdr=true`.
     *
     * Matrix layout is OpenGL column-major (`m[col * 4 + row]`), matching Media3 `RgbFilter` & `Contrast`.
     */
    internal fun buildHslRgbMatrix(
        hueDegrees: Float,
        saturation: Float,
        lightness: Float,
        useHdr: Boolean,
    ): FloatArray {
        val sat = (1f + (saturation.coerceIn(-100f, 100f) / 100f)).coerceIn(0f, 3f)
        val lightScale = (1f + (lightness.coerceIn(-100f, 100f) / 100f)).coerceIn(0f, 2f)
        val normHue = ((hueDegrees % 360f) + 360f) % 360f
        if (abs(sat - 1f) < 1e-5f && abs(lightScale - 1f) < 1e-5f && (normHue < 1e-4f || abs(normHue - 360f) < 1e-4f)) {
            return IDENTITY_4X4.copyOf()
        }

        // Standard luminance weights matching Media3 RgbFilter.java (BT.709 for SDR, BT.2020 for HDR)
        val lr = if (useHdr) 0.2627f else 0.2126f
        val lg = if (useHdr) 0.6780f else 0.7152f
        val lb = if (useHdr) 0.0593f else 0.0722f

        // 1. Multiplicative saturation matrix S (row-major 3x3): S[r][c] = (1 - sat) * lum[c] + (r == c ? sat : 0)
        val invS = 1f - sat
        val s00 = invS * lr + sat; val s01 = invS * lg;       val s02 = invS * lb
        val s10 = invS * lr;       val s11 = invS * lg + sat; val s12 = invS * lb
        val s20 = invS * lr;       val s21 = invS * lg;       val s22 = invS * lb + sat

        // 2. Rodrigues orthogonal rotation H around gray axis (1, 1, 1) / sqrt(3) (det = 1, gray invariant)
        val rad = normHue * (PI / 180.0)
        val cosH = cos(rad).toFloat()
        val sinH = sin(rad).toFloat()
        val oneMinusCosOver3 = (1f - cosH) / 3f
        val sinOverSqrt3 = sinH / sqrt(3f)
        val ha = cosH + oneMinusCosOver3
        val hb = oneMinusCosOver3 - sinOverSqrt3
        val hc = oneMinusCosOver3 + sinOverSqrt3
        // Row-major H: [[ha, hb, hc], [hc, ha, hb], [hb, hc, ha]]

        // 3. Combined M = lightScale * (H * S) in row-major 3x3
        val m00 = lightScale * (ha * s00 + hb * s10 + hc * s20)
        val m01 = lightScale * (ha * s01 + hb * s11 + hc * s21)
        val m02 = lightScale * (ha * s02 + hb * s12 + hc * s22)

        val m10 = lightScale * (hc * s00 + ha * s10 + hb * s20)
        val m11 = lightScale * (hc * s01 + ha * s11 + hb * s21)
        val m12 = lightScale * (hc * s02 + ha * s12 + hb * s22)

        val m20 = lightScale * (hb * s00 + hc * s10 + ha * s20)
        val m21 = lightScale * (hb * s01 + hc * s11 + ha * s21)
        val m22 = lightScale * (hb * s02 + hc * s12 + ha * s22)

        // Emit OpenGL column-major 4x4: col 0 = (m00, m10, m20, 0), col 1 = (m01, m11, m21, 0), ...
        return floatArrayOf(
            m00, m10, m20, 0f,
            m01, m11, m21, 0f,
            m02, m12, m22, 0f,
            0f,  0f,  0f,  1f,
        )
    }

    internal fun buildBrightnessRgbMatrix(value: Float): FloatArray {
        val b = value.coerceIn(-1f, 1f)
        return floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            b,  b,  b,  1f,
        )
    }

    internal fun buildContrastRgbMatrix(value: Float): FloatArray {
        val c = value.coerceIn(-1f, 1f)
        val factor = (1f + c) / (1.0001f - c)
        val offset = (1f - factor) * 0.5f
        return floatArrayOf(
            factor, 0f,     0f,     0f,
            0f,     factor, 0f,     0f,
            0f,     0f,     factor, 0f,
            offset, offset, offset, 1f,
        )
    }

    internal fun buildRgbScaleMatrix(red: Float, green: Float, blue: Float): FloatArray = floatArrayOf(
        red.coerceIn(0f, 4f), 0f, 0f, 0f,
        0f, green.coerceIn(0f, 4f), 0f, 0f,
        0f, 0f, blue.coerceIn(0f, 4f), 0f,
        0f, 0f, 0f, 1f,
    )

    internal fun evaluateColorAt(spec: VideoEffectSpec, timeMs: Long, totalDurationMs: Long = 0L): ColorKeyframe {
        val kfs = spec.colorKeyframes
        if (kfs.isEmpty()) {
            return ColorKeyframe(
                timeMs = timeMs,
                value = spec.value,
                hue = spec.hue,
                saturation = spec.saturation,
                lightness = spec.lightness,
                red = spec.red,
                green = spec.green,
                blue = spec.blue,
            )
        }
        val firstT = resolveKeyframeTimeMs(kfs.first().timeMs, totalDurationMs)
        if (kfs.size == 1 || timeMs <= firstT) return kfs.first()
        val lastT = resolveKeyframeTimeMs(kfs.last().timeMs, totalDurationMs)
        if (timeMs >= lastT) return kfs.last()
        for (i in 0 until kfs.lastIndex) {
            val k0 = kfs[i]
            val k1 = kfs[i + 1]
            val t0 = resolveKeyframeTimeMs(k0.timeMs, totalDurationMs)
            val t1 = resolveKeyframeTimeMs(k1.timeMs, totalDurationMs)
            if (timeMs <= t1) {
                val span = (t1 - t0).coerceAtLeast(1L).toFloat()
                val eased = applyEasing((timeMs - t0).toFloat() / span, k0.easing)
                return ColorKeyframe(
                    timeMs = timeMs,
                    value = lerp(k0.value, k1.value, eased),
                    hue = lerp(k0.hue, k1.hue, eased),
                    saturation = lerp(k0.saturation, k1.saturation, eased),
                    lightness = lerp(k0.lightness, k1.lightness, eased),
                    red = lerp(k0.red, k1.red, eased),
                    green = lerp(k0.green, k1.green, eased),
                    blue = lerp(k0.blue, k1.blue, eased),
                )
            }
        }
        return kfs.last()
    }

    internal fun evaluateTransformAt(spec: VideoEffectSpec, timeMs: Long, totalDurationMs: Long = 0L): TransformKeyframe {
        val kfs = spec.transformKeyframes
        if (kfs.isEmpty()) {
            return TransformKeyframe(
                timeMs = timeMs,
                scaleX = spec.scaleX,
                scaleY = spec.scaleY,
                rotationDegrees = spec.rotationDegrees,
                translateX = spec.translateX,
                translateY = spec.translateY,
                pivotX = spec.pivotX,
                pivotY = spec.pivotY,
            )
        }
        val firstT = resolveKeyframeTimeMs(kfs.first().timeMs, totalDurationMs)
        if (kfs.size == 1 || timeMs <= firstT) return kfs.first()
        val lastT = resolveKeyframeTimeMs(kfs.last().timeMs, totalDurationMs)
        if (timeMs >= lastT) return kfs.last()
        for (i in 0 until kfs.lastIndex) {
            val k0 = kfs[i]
            val k1 = kfs[i + 1]
            val t0 = resolveKeyframeTimeMs(k0.timeMs, totalDurationMs)
            val t1 = resolveKeyframeTimeMs(k1.timeMs, totalDurationMs)
            if (timeMs <= t1) {
                val span = (t1 - t0).coerceAtLeast(1L).toFloat()
                val eased = applyEasing((timeMs - t0).toFloat() / span, k0.easing)
                return TransformKeyframe(
                    timeMs = timeMs,
                    scaleX = lerp(k0.scaleX, k1.scaleX, eased),
                    scaleY = lerp(k0.scaleY, k1.scaleY, eased),
                    rotationDegrees = lerp(k0.rotationDegrees, k1.rotationDegrees, eased),
                    translateX = lerp(k0.translateX, k1.translateX, eased),
                    translateY = lerp(k0.translateY, k1.translateY, eased),
                    pivotX = lerp(k0.pivotX, k1.pivotX, eased),
                    pivotY = lerp(k0.pivotY, k1.pivotY, eased),
                )
            }
        }
        return kfs.last()
    }

    /**
     * Pure-JVM 3x3 row-major affine matrix for Android `Matrix.setValues` / Media3 `MatrixTransformation`.
     * Operates in aspect-corrected isotropic coordinates so rotation on non-square frames (e.g. 16:9 / 9:16)
     * never shears or distorts rectangles, matching Media3 `ScaleAndRotateTransformation`.
     */
    internal fun computeDynamicTransformMatrix3x3(
        scaleX: Float,
        scaleY: Float,
        rotationDegrees: Float,
        translateX: Float,
        translateY: Float,
        pivotX: Float,
        pivotY: Float,
        flipX: Boolean,
        flipY: Boolean,
        aspectRatio: Float,
    ): FloatArray {
        val ar = if (aspectRatio.isFinite() && aspectRatio > 1e-4f) aspectRatio else 1f
        val sx = (if (flipX) -scaleX else scaleX)
        val sy = (if (flipY) -scaleY else scaleY)
        val rad = rotationDegrees * (PI / 180.0)
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        // Forward transform on NDC point (x, y):
        //   u = (x - px) * ar,  v = (y - py)
        //   u1 = u * sx,        v1 = v * sy
        //   u2 = c * u1 - s * v1,  v2 = s * u1 + c * v1
        //   x' = u2 / ar + px + tx,  y' = v2 + py + ty
        // Note: Media3 MatrixUtils converts android.graphics.Matrix directly to OpenGL NDC where +Y is up,
        // so [c, -s; s, c] is standard counter-clockwise rotation (matching ScaleAndRotateTransformation).
        val a00 = c * sx
        val a01 = -(s * sy) / ar
        val a02 = -a00 * pivotX - a01 * pivotY + pivotX + translateX

        val a10 = (s * sx) * ar
        val a11 = c * sy
        val a12 = -a10 * pivotX - a11 * pivotY + pivotY + translateY

        return floatArrayOf(
            a00, a01, a02,
            a10, a11, a12,
            0f,  0f,  1f,
        )
    }

    /**
     * Evaluates dynamic overlay properties at [timeMs], returning `null` outside `[startMs, endMs]`
     * so batched `OverlayEffect` slots can hide cleanly via `alphaScale = 0f` without `TimestampWrapper`.
     */
    internal fun evaluateOverlayAt(
        spec: VideoEffectSpec,
        timeMs: Long,
        totalDurationMs: Long = 0L,
    ): OverlayKeyframe? {
        if (!spec.isActiveAt(timeMs)) return null
        val kfs = spec.overlayKeyframes
        val base = if (kfs.isEmpty()) {
            OverlayKeyframe(
                timeMs = timeMs,
                x = spec.x,
                y = spec.y,
                scaleX = spec.scaleX,
                scaleY = spec.scaleY,
                rotationDegrees = spec.rotationDegrees,
                alpha = spec.alpha,
            )
        } else {
            val firstT = resolveKeyframeTimeMs(kfs.first().timeMs, totalDurationMs)
            val lastT = resolveKeyframeTimeMs(kfs.last().timeMs, totalDurationMs)
            when {
                kfs.size == 1 || timeMs <= firstT -> kfs.first()
                timeMs >= lastT -> kfs.last()
                else -> {
                    var res = kfs.last()
                    for (i in 0 until kfs.lastIndex) {
                        val k0 = kfs[i]
                        val k1 = kfs[i + 1]
                        val t0 = resolveKeyframeTimeMs(k0.timeMs, totalDurationMs)
                        val t1 = resolveKeyframeTimeMs(k1.timeMs, totalDurationMs)
                        if (timeMs <= t1) {
                            val span = (t1 - t0).coerceAtLeast(1L).toFloat()
                            val eased = applyEasing((timeMs - t0).toFloat() / span, k0.easing)
                            res = OverlayKeyframe(
                                timeMs = timeMs,
                                x = lerp(k0.x, k1.x, eased),
                                y = lerp(k0.y, k1.y, eased),
                                scaleX = lerp(k0.scaleX, k1.scaleX, eased),
                                scaleY = lerp(k0.scaleY, k1.scaleY, eased),
                                rotationDegrees = lerp(k0.rotationDegrees, k1.rotationDegrees, eased),
                                alpha = lerp(k0.alpha, k1.alpha, eased),
                            )
                            break
                        }
                    }
                    res
                }
            }
        }
        var fadeMul = 1f
        val winStart = spec.startMs ?: 0L
        val winEnd = spec.endMs ?: totalDurationMs
        if (spec.fadeInMs > 0L) {
            val elapsed = (timeMs - winStart).coerceAtLeast(0L)
            if (elapsed < spec.fadeInMs) {
                fadeMul = min(fadeMul, (elapsed.toFloat() / spec.fadeInMs.toFloat()).coerceIn(0f, 1f))
            }
        }
        if (spec.fadeOutMs > 0L && winEnd > winStart) {
            val remaining = (winEnd - timeMs).coerceAtLeast(0L)
            if (remaining < spec.fadeOutMs) {
                fadeMul = min(fadeMul, (remaining.toFloat() / spec.fadeOutMs.toFloat()).coerceIn(0f, 1f))
            }
        }
        return base.copy(
            x = base.x.coerceIn(-2f, 2f),
            y = base.y.coerceIn(-2f, 2f),
            scaleX = base.scaleX.coerceIn(0.01f, 8f),
            scaleY = base.scaleY.coerceIn(0.01f, 8f),
            alpha = (base.alpha * fadeMul).coerceIn(0f, 1f),
        )
    }

    /** Evaluates dynamic multi-track PiP clip geometry/alpha/rotation at clip-local [localTimeMs]. */
    internal fun evaluatePipAt(
        clip: StudioTimelineIr.VideoClipIr,
        localTimeMs: Long,
        clipDurationMs: Long,
    ): PipKeyframe {
        val baseRect = clip.rect ?: StudioTimelineIr.NormalizedRect()
        val kfs = clip.rectKeyframes
        val evaluated = if (kfs.isEmpty()) {
            PipKeyframe(
                timeMs = localTimeMs,
                x = baseRect.x,
                y = baseRect.y,
                w = baseRect.w,
                h = baseRect.h,
                alpha = clip.alpha,
                rotationDegrees = clip.rotationDegrees,
            )
        } else {
            val firstT = resolveKeyframeTimeMs(kfs.first().timeMs, clipDurationMs)
            val lastT = resolveKeyframeTimeMs(kfs.last().timeMs, clipDurationMs)
            when {
                kfs.size == 1 || localTimeMs <= firstT -> kfs.first()
                localTimeMs >= lastT -> kfs.last()
                else -> {
                    var res = kfs.last()
                    for (i in 0 until kfs.lastIndex) {
                        val k0 = kfs[i]
                        val k1 = kfs[i + 1]
                        val t0 = resolveKeyframeTimeMs(k0.timeMs, clipDurationMs)
                        val t1 = resolveKeyframeTimeMs(k1.timeMs, clipDurationMs)
                        if (localTimeMs <= t1) {
                            val span = (t1 - t0).coerceAtLeast(1L).toFloat()
                            val eased = applyEasing((localTimeMs - t0).toFloat() / span, k0.easing)
                            res = PipKeyframe(
                                timeMs = localTimeMs,
                                x = lerp(k0.x, k1.x, eased),
                                y = lerp(k0.y, k1.y, eased),
                                w = lerp(k0.w, k1.w, eased),
                                h = lerp(k0.h, k1.h, eased),
                                alpha = lerp(k0.alpha, k1.alpha, eased),
                                rotationDegrees = lerp(k0.rotationDegrees, k1.rotationDegrees, eased),
                            )
                            break
                        }
                    }
                    res
                }
            }
        }
        var fadeMul = 1f
        if (clip.videoFadeInMs > 0L && localTimeMs < clip.videoFadeInMs) {
            fadeMul = min(fadeMul, (localTimeMs.coerceAtLeast(0L).toFloat() / clip.videoFadeInMs.toFloat()).coerceIn(0f, 1f))
        }
        if (clip.videoFadeOutMs > 0L && clipDurationMs > 0L && localTimeMs > clipDurationMs - clip.videoFadeOutMs) {
            fadeMul = min(fadeMul, ((clipDurationMs - localTimeMs).coerceAtLeast(0L).toFloat() / clip.videoFadeOutMs.toFloat()).coerceIn(0f, 1f))
        }
        return evaluated.copy(
            w = evaluated.w.coerceIn(0.01f, 4f),
            h = evaluated.h.coerceIn(0.01f, 4f),
            alpha = (evaluated.alpha * fadeMul).coerceIn(0f, 1f),
        )
    }

    /**
     * Strictly Z-order-preserving interval slot packer for consecutive `text`/`image` overlays.
     *
     * Guarantees:
     * 1. Non-overlapping timed overlays of the same type (`text` with `text`, `image` with `image`)
     *    share a single GPU sampler slot ONLY when no higher-Z slot overlaps in time with the
     *    incoming overlay, so relative draw order is mathematically 100% invariant at every timestamp.
     * 2. Keeping `text` slots strictly `TextOverlay` preserves Media3 `OverlayShaderProgram.HDR_TYPE_TEXT`
     *    native HDR text rendering.
     */
    internal fun packOverlaySlotsPreservingZOrder(specs: List<VideoEffectSpec>): List<List<VideoEffectSpec>> {
        if (specs.isEmpty()) return emptyList()
        fun intervalOf(s: VideoEffectSpec): Pair<Long, Long> = (s.startMs ?: 0L) to (s.endMs ?: Long.MAX_VALUE)
        fun overlaps(a: VideoEffectSpec, b: VideoEffectSpec): Boolean {
            val (sa, ea) = intervalOf(a)
            val (sb, eb) = intervalOf(b)
            return sa <= eb && sb <= ea
        }

        val slots = ArrayList<MutableList<VideoEffectSpec>>()
        for (spec in specs) {
            val canShareSlot = spec.startMs != null || spec.endMs != null
            var targetSlot = -1
            if (canShareSlot) {
                // Scan top-down from highest Z slot: stop immediately if ANY slot overlaps in time,
                // because `spec` has higher Z-index and must stay strictly ABOVE anything it overlaps!
                for (i in slots.lastIndex downTo 0) {
                    val slot = slots[i]
                    if (slot.any { overlaps(it, spec) }) break
                    if (slot.first().type == spec.type && slot.all { it.startMs != null || it.endMs != null }) {
                        targetSlot = i
                    }
                }
            }
            if (targetSlot >= 0) {
                slots[targetSlot].add(spec)
            } else {
                slots.add(mutableListOf(spec))
            }
        }
        return slots
    }

    // --------------------------------------------------- JSON Parsers ----

    private fun parseEasing(obj: JSONObject?, def: String, scope: String, issues: MutableList<StudioTimelineIr.LintIssue>): String {
        if (obj == null || !obj.has("easing") || obj.isNull("easing")) return def
        val raw = obj.optString("easing", "").trim().lowercase(Locale.US)
        if (raw.isEmpty()) return def
        if (raw !in SUPPORTED_EASINGS) {
            issues.err("invalid-effect-easing", "$scope 不支持的缓动函数：'$raw'。")
            return def
        }
        return raw
    }

    private fun parseTransformKeyframes(
        o: JSONObject,
        startMs: Long?,
        endMs: Long?,
        baseSx: Float,
        baseSy: Float,
        baseRot: Float,
        baseTx: Float,
        baseTy: Float,
        basePx: Float,
        basePy: Float,
        baseEasing: String,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<TransformKeyframe> {
        fun readFrame(kfObj: JSONObject, tMs: Long, fallbackEasing: String, kfScope: String): TransformKeyframe =
            TransformKeyframe(
                timeMs = tMs,
                scaleX = kfObj.optFloat("scaleX", kfObj.optFloat("scale", baseSx, 0.05f, 8f), 0.05f, 8f),
                scaleY = kfObj.optFloat("scaleY", kfObj.optFloat("scale", baseSy, 0.05f, 8f), 0.05f, 8f),
                rotationDegrees = kfObj.optFloat("rotationDegrees", baseRot),
                translateX = kfObj.optFloat("translateX", baseTx, -4f, 4f),
                translateY = kfObj.optFloat("translateY", baseTy, -4f, 4f),
                pivotX = kfObj.optFloat("pivotX", basePx, -1f, 1f),
                pivotY = kfObj.optFloat("pivotY", basePy, -1f, 1f),
                easing = parseEasing(kfObj, fallbackEasing, kfScope, issues),
            )

        val arr = o.optJSONArray("keyframes")
        if (arr != null && arr.length() > 0) {
            val out = ArrayList<TransformKeyframe>(arr.length())
            for (k in 0 until arr.length()) {
                val kf = arr.optJSONObject(k) ?: continue
                val t = kf.optLong("timeMs", -1L)
                if (t < 0L) {
                    issues.err("invalid-keyframes", "$scope.keyframes[$k] 需要非负整数 timeMs。")
                    continue
                }
                out.add(readFrame(kf, t, baseEasing, "$scope.keyframes[$k]"))
            }
            return out.sortedBy { it.timeMs }
        }
        val fromObj = o.optJSONObject("from")
        val toObj = o.optJSONObject("to")
        if (fromObj != null || toObj != null) {
            val tStart = startMs ?: 0L
            val tEnd = endMs ?: o.optNonNegLong("durationMs")?.takeIf { it > 0L }?.let { tStart + it } ?: IMPLICIT_END_TIME_MS
            val f0 = readFrame(fromObj ?: JSONObject(), tStart, baseEasing, "$scope.from")
            val f1 = readFrame(toObj ?: JSONObject(), tEnd, baseEasing, "$scope.to")
            return listOf(f0, f1)
        }
        return emptyList()
    }

    private fun parseColorKeyframes(
        o: JSONObject,
        type: String,
        startMs: Long?,
        endMs: Long?,
        baseVal: Float,
        baseHue: Float,
        baseSat: Float,
        baseLight: Float,
        baseR: Float,
        baseG: Float,
        baseB: Float,
        baseEasing: String,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<ColorKeyframe> {
        fun readFrame(kfObj: JSONObject, tMs: Long, fallbackEasing: String, kfScope: String): ColorKeyframe {
            val v = when (type) {
                "brightness", "contrast" -> kfObj.optFloat("value", baseVal, -1f, 1f)
                else -> kfObj.optFloat("value", baseVal)
            }
            return ColorKeyframe(
                timeMs = tMs,
                value = v,
                hue = kfObj.optFloat("hue", baseHue),
                saturation = kfObj.optFloat("saturation", baseSat, -100f, 100f),
                lightness = kfObj.optFloat("lightness", baseLight, -100f, 100f),
                red = kfObj.optFloat("red", baseR, 0f, 4f),
                green = kfObj.optFloat("green", baseG, 0f, 4f),
                blue = kfObj.optFloat("blue", baseB, 0f, 4f),
                easing = parseEasing(kfObj, fallbackEasing, kfScope, issues),
            )
        }

        val arr = o.optJSONArray("keyframes")
        if (arr != null && arr.length() > 0) {
            val out = ArrayList<ColorKeyframe>(arr.length())
            for (k in 0 until arr.length()) {
                val kf = arr.optJSONObject(k) ?: continue
                val t = kf.optLong("timeMs", -1L)
                if (t < 0L) {
                    issues.err("invalid-keyframes", "$scope.keyframes[$k] 需要非负整数 timeMs。")
                    continue
                }
                out.add(readFrame(kf, t, baseEasing, "$scope.keyframes[$k]"))
            }
            return out.sortedBy { it.timeMs }
        }
        val fromObj = o.optJSONObject("from")
        val toObj = o.optJSONObject("to")
        if (fromObj != null || toObj != null) {
            val tStart = startMs ?: 0L
            val tEnd = endMs ?: o.optNonNegLong("durationMs")?.takeIf { it > 0L }?.let { tStart + it } ?: IMPLICIT_END_TIME_MS
            val f0 = readFrame(fromObj ?: JSONObject(), tStart, baseEasing, "$scope.from")
            val f1 = readFrame(toObj ?: JSONObject(), tEnd, baseEasing, "$scope.to")
            return listOf(f0, f1)
        }
        return emptyList()
    }

    private fun parseOverlayKeyframes(
        o: JSONObject,
        startMs: Long?,
        endMs: Long?,
        baseX: Float,
        baseY: Float,
        baseSx: Float,
        baseSy: Float,
        baseRot: Float,
        baseAlpha: Float,
        baseEasing: String,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<OverlayKeyframe> {
        fun readFrame(kfObj: JSONObject, tMs: Long, fallbackEasing: String, kfScope: String): OverlayKeyframe =
            OverlayKeyframe(
                timeMs = tMs,
                x = kfObj.optFloat("x", baseX, -2f, 2f),
                y = kfObj.optFloat("y", baseY, -2f, 2f),
                scaleX = kfObj.optFloat("scaleX", kfObj.optFloat("scale", baseSx, 0.01f, 8f), 0.01f, 8f),
                scaleY = kfObj.optFloat("scaleY", kfObj.optFloat("scale", baseSy, 0.01f, 8f), 0.01f, 8f),
                rotationDegrees = kfObj.optFloat("rotationDegrees", baseRot),
                alpha = kfObj.optFloat("alpha", baseAlpha, 0f, 1f),
                easing = parseEasing(kfObj, fallbackEasing, kfScope, issues),
            )

        val arr = o.optJSONArray("keyframes")
        if (arr != null && arr.length() > 0) {
            val out = ArrayList<OverlayKeyframe>(arr.length())
            for (k in 0 until arr.length()) {
                val kf = arr.optJSONObject(k) ?: continue
                val t = kf.optLong("timeMs", -1L)
                if (t < 0L) {
                    issues.err("invalid-keyframes", "$scope.keyframes[$k] 需要非负整数 timeMs。")
                    continue
                }
                out.add(readFrame(kf, t, baseEasing, "$scope.keyframes[$k]"))
            }
            return out.sortedBy { it.timeMs }
        }
        val fromObj = o.optJSONObject("from")
        val toObj = o.optJSONObject("to")
        if (fromObj != null || toObj != null) {
            val tStart = startMs ?: 0L
            val tEnd = endMs ?: o.optNonNegLong("durationMs")?.takeIf { it > 0L }?.let { tStart + it } ?: IMPLICIT_END_TIME_MS
            val f0 = readFrame(fromObj ?: JSONObject(), tStart, baseEasing, "$scope.from")
            val f1 = readFrame(toObj ?: JSONObject(), tEnd, baseEasing, "$scope.to")
            return listOf(f0, f1)
        }
        return emptyList()
    }

    internal fun parsePipKeyframes(
        arr: JSONArray?,
        baseRect: StudioTimelineIr.NormalizedRect?,
        baseAlpha: Float,
        baseRot: Float,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<PipKeyframe> {
        if (arr == null || arr.length() == 0) return emptyList()
        val r = baseRect ?: StudioTimelineIr.NormalizedRect()
        val out = ArrayList<PipKeyframe>(arr.length())
        for (i in 0 until arr.length()) {
            val kf = arr.optJSONObject(i) ?: continue
            val t = kf.optLong("timeMs", -1L)
            if (t < 0L) {
                issues.err("invalid-keyframes", "$scope[$i] 需要非负整数 timeMs。")
                continue
            }
            out.add(
                PipKeyframe(
                    timeMs = t,
                    x = kf.optFloat("x", r.x, -1f, 2f),
                    y = kf.optFloat("y", r.y, -1f, 2f),
                    w = kf.optFloat("w", kf.optFloat("width", r.w, 0.01f, 4f), 0.01f, 4f),
                    h = kf.optFloat("h", kf.optFloat("height", r.h, 0.01f, 4f), 0.01f, 4f),
                    alpha = kf.optFloat("alpha", baseAlpha, 0f, 1f),
                    rotationDegrees = kf.optFloat("rotationDegrees", baseRot),
                    easing = parseEasing(kf, "linear", "$scope[$i]", issues),
                ),
            )
        }
        return out.sortedBy { it.timeMs }
    }

    fun parseVideoEffects(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<VideoEffectSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val type = o.optString("type", "").trim().lowercase(Locale.US)
                if (type !in SUPPORTED_VIDEO_EFFECT_TYPES) {
                    issues.err("unsupported-video-effect", "$scope[$i] 不支持的 Media3 视频特效：'$type'。")
                    continue
                }
                val startMs = o.optNonNegLong("startMs")
                val endMs = o.optNonNegLong("endMs")
                if (startMs != null && endMs != null && endMs <= startMs) {
                    issues.err("invalid-effect-range", "$scope[$i]($type) 区间无效：startMs($startMs) >= endMs($endMs)。")
                    continue
                }
                if ((startMs != null || endMs != null) && type in UNWRAPPABLE_BY_TIMESTAMP) {
                    issues.err("invalid-timestamp-wrapper", "$scope[$i]($type) 改变尺寸或抽帧，不支持 startMs/endMs 区间包装。")
                    continue
                }
                val left = o.optFloat("left", -1f, -1f, 1f)
                val right = o.optFloat("right", 1f, -1f, 1f)
                val bottom = o.optFloat("bottom", -1f, -1f, 1f)
                val top = o.optFloat("top", 1f, -1f, 1f)
                if (type == "crop" && (right <= left || top <= bottom)) {
                    issues.err("invalid-crop-bounds", "$scope[$i](crop) 需要 -1 <= left < right <= 1 且 -1 <= bottom < top <= 1。")
                    continue
                }
                val path = o.optString("path", "").trim()
                if ((type == "lut" || type == "image") && path.isEmpty()) {
                    issues.err("missing-effect-path", "$scope[$i]($type) 缺少 path 文件路径。")
                    continue
                }
                val text = o.optString("text", "")
                if (type == "text" && text.isBlank()) {
                    issues.err("missing-effect-text", "$scope[$i](text) 缺少 text 文本内容。")
                    continue
                }
                val mode = o.optString("mode", if (type == "fit") "contain" else "").trim().lowercase(Locale.US)
                if (type == "filter" && mode != "grayscale" && mode != "inverted") {
                    issues.err("invalid-filter-mode", "$scope[$i](filter) 的 mode 无效：'$mode'（支持 grayscale / inverted）。")
                    continue
                }
                if (type == "fit" && mode != "contain" && mode != "cover" && mode != "stretch") {
                    issues.err("invalid-fit-mode", "$scope[$i](fit) 的 mode 无效：'$mode'（支持 contain / cover / stretch）。")
                    continue
                }
                val w = o.optInt("width", 0)
                val h = o.optInt("height", 0)
                if (type == "lanczos" && (w <= 0 || h <= 0)) {
                    issues.err("invalid-lanczos-size", "$scope[$i](lanczos) 需要正整数 width 与 height。")
                    continue
                }
                val scaleMin = 0.05f
                val scaleMax = if (type == "blur_bg") 1.0f else 8.0f
                val scaleDef = if (type == "blur_bg") 0.75f else 1.0f
                val uniformScale = o.optFloat("scale", scaleDef, scaleMin, scaleMax)
                val scaleX = o.optFloat("scaleX", uniformScale, scaleMin, scaleMax)
                val scaleY = o.optFloat("scaleY", uniformScale, scaleMin, scaleMax)
                val rotDeg = o.optFloat("rotationDegrees", 0f)
                val translateX = o.optFloat("translateX", 0f, -4f, 4f)
                val translateY = o.optFloat("translateY", 0f, -4f, 4f)
                val pivotX = o.optFloat("pivotX", 0f, -1f, 1f)
                val pivotY = o.optFloat("pivotY", 0f, -1f, 1f)
                val flipX = o.optBoolean("flipX", false)
                val flipY = o.optBoolean("flipY", false)
                val keepSize = o.optBoolean("keepSize", false)

                val valDef = if (type == "alpha") 1f else 0f
                val value = when (type) {
                    "brightness", "contrast" -> o.optFloat("value", valDef, -1f, 1f)
                    "alpha" -> o.optFloat("value", valDef, 0f, 1f)
                    else -> o.optFloat("value", valDef)
                }
                val hue = o.optFloat("hue", 0f)
                val saturation = o.optFloat("saturation", 0f, -100f, 100f)
                val lightness = o.optFloat("lightness", 0f, -100f, 100f)
                val red = o.optFloat("red", 1f, 0f, 4f)
                val green = o.optFloat("green", 1f, 0f, 4f)
                val blue = o.optFloat("blue", 1f, 0f, 4f)
                val x = o.optFloat("x", 0f, -2f, 2f)
                val y = o.optFloat("y", 0f, -2f, 2f)
                val alpha = o.optFloat("alpha", 1f, 0f, 1f)
                val overlayAnchorX = o.optFloat("overlayAnchorX", 0f, -1f, 1f)
                val overlayAnchorY = o.optFloat("overlayAnchorY", 0f, -1f, 1f)
                val fadeInMs = o.optLong("fadeInMs", 0L).coerceAtLeast(0L)
                val fadeOutMs = o.optLong("fadeOutMs", 0L).coerceAtLeast(0L)
                val easing = parseEasing(o, "linear", "$scope[$i]($type)", issues)

                val transformKeyframes = if (type == "scale_rotate") {
                    parseTransformKeyframes(
                        o, startMs, endMs, scaleX, scaleY, rotDeg, translateX, translateY, pivotX, pivotY, easing, "$scope[$i]($type)", issues,
                    )
                } else {
                    emptyList()
                }
                val colorKeyframes = if (type in setOf("hsl", "brightness", "contrast", "rgb")) {
                    parseColorKeyframes(
                        o, type, startMs, endMs, value, hue, saturation, lightness, red, green, blue, easing, "$scope[$i]($type)", issues,
                    )
                } else {
                    emptyList()
                }
                val overlayKeyframes = if (type == "text" || type == "image") {
                    parseOverlayKeyframes(
                        o, startMs, endMs, x, y, scaleX, scaleY, rotDeg, alpha, easing, "$scope[$i]($type)", issues,
                    )
                } else {
                    emptyList()
                }

                add(
                    VideoEffectSpec(
                        type = type, startMs = startMs, endMs = endMs,
                        left = left, right = right, bottom = bottom, top = top,
                        scaleX = scaleX, scaleY = scaleY, rotationDegrees = rotDeg,
                        translateX = translateX, translateY = translateY,
                        pivotX = pivotX, pivotY = pivotY,
                        flipX = flipX, flipY = flipY,
                        keepSize = keepSize,
                        width = w.coerceIn(0, 4096), height = h.coerceIn(0, 4096),
                        flexibleOrientation = o.optBoolean("flexibleOrientation", false),
                        value = value,
                        hue = hue, saturation = saturation, lightness = lightness,
                        red = red, green = green, blue = blue,
                        mode = mode, path = path,
                        sigma = o.optFloat("sigma", if (type == "blur_bg") 20f else 8f, 0.1f, 64f),
                        numStdDev = o.optFloat("numStdDev", 2f, 0.5f, 4f),
                        targetFps = o.optFloat("targetFps", 24f, 0.5f, 120f),
                        inputFps = o.optFloat("inputFps", 0f, 0f, 240f),
                        text = text,
                        color = o.optString("color", "#FFFFFF").trim().ifEmpty { "#FFFFFF" },
                        backgroundColor = o.optString("backgroundColor", "").trim(),
                        sizePx = o.optInt("sizePx", 48).coerceIn(10, 256),
                        bold = o.optBoolean("bold", false),
                        x = x, y = y, alpha = alpha,
                        overlayAnchorX = overlayAnchorX, overlayAnchorY = overlayAnchorY,
                        fadeInMs = fadeInMs, fadeOutMs = fadeOutMs,
                        easing = easing,
                        transformKeyframes = transformKeyframes,
                        colorKeyframes = colorKeyframes,
                        overlayKeyframes = overlayKeyframes,
                    ),
                )
            }
        }
    }

    fun parseAudioEffects(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<AudioEffectSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val type = o.optString("type", "").trim().lowercase(Locale.US)
                if (type !in SUPPORTED_AUDIO_EFFECT_TYPES) {
                    issues.err("unsupported-audio-effect", "$scope[$i] 不支持的 Media3 音频处理器：'$type'。")
                    continue
                }
                val matrix = o.optJSONArray("matrix")?.let { m ->
                    (0 until m.length()).mapNotNull { m.optDouble(it, Double.NaN).takeIf(Double::isFinite)?.toFloat() }
                }.orEmpty()
                val channels = o.optJSONArray("channels")?.let { c ->
                    (0 until c.length()).map { c.optInt(it, 0).coerceAtLeast(0) }
                }.orEmpty()
                if (type == "channel_map" && channels.isEmpty()) {
                    issues.err("missing-channel-map", "$scope[$i](channel_map) 缺少非空 channels 索引数组。")
                    continue
                }
                val mode = o.optString("mode", "stereo").trim().lowercase(Locale.US).ifEmpty { "stereo" }
                val inCh = o.optInt("inputChannels", 2).coerceIn(1, 8)
                val outCh = o.optInt("outputChannels", 2).coerceIn(1, 8)
                val pan = o.optFloat("pan", 0f, -1f, 1f)
                if (type == "channel_mix") {
                    if (mode != "mono" && mode != "stereo" && mode != "matrix" && mode != "pan") {
                        issues.err("invalid-channel-mix-mode", "$scope[$i](channel_mix) 的 mode 无效：'$mode'（支持 mono / stereo / pan / matrix）。")
                        continue
                    }
                    if (mode == "matrix" && (matrix.size != inCh * outCh || matrix.any { it < 0f })) {
                        issues.err("invalid-channel-matrix", "$scope[$i](channel_mix) 需要长度为 ${inCh * outCh} 的非负增益矩阵。")
                        continue
                    }
                }
                if (type == "gain_curve") {
                    val rawGain = o.optDouble("gain", 1.0)
                    if (!rawGain.isFinite() || rawGain < 0.0 || rawGain > 1.0) {
                        issues.err(
                            "invalid-gain-curve",
                            "$scope[$i](gain_curve) 的 gain 必须在 0..1.0 范围内（Media3 GainProcessor 对 16-bit PCM 不做超 1.0 限幅）；如需放大音量请使用片段或音轨的 gain（0..4.0）。",
                        )
                        continue
                    }
                }
                val fades = o.optJSONArray("fades")?.let { fArr ->
                    (0 until fArr.length()).mapNotNull { k ->
                        val f = fArr.optJSONObject(k) ?: return@mapNotNull null
                        val dur = f.optLong("durationMs", 0L)
                        if (dur <= 0L) null else FadeSpanSpec(
                            startMs = f.optLong("startMs", 0L).coerceAtLeast(0L),
                            durationMs = dur,
                            mode = f.optString("mode", "in_equal_power").trim().lowercase(Locale.US),
                        )
                    }
                }.orEmpty()
                val resampleHz = if (o.has("outputSampleRateHz") && !o.isNull("outputSampleRateHz")) {
                    o.optInt("outputSampleRateHz", SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE).coerceIn(8_000, 192_000)
                } else {
                    SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE
                }
                add(
                    AudioEffectSpec(
                        type = type,
                        minSilenceMs = o.optLong("minSilenceMs", 150L).coerceIn(20L, 10_000L),
                        silenceRetentionRatio = o.optFloat("silenceRetentionRatio", 0.2f, 0f, 1f),
                        maxSilenceToKeepMs = o.optLong("maxSilenceToKeepMs", 2_000L).coerceIn(0L, 30_000L),
                        minVolumePct = o.optInt("minVolumePct", 10).coerceIn(0, 100),
                        silenceThreshold = o.optInt("silenceThreshold", 1024).coerceIn(1, 32767),
                        pitch = o.optFloat("pitch", 1f, 0.25f, 4f),
                        outputSampleRateHz = resampleHz,
                        mode = mode,
                        inputChannels = inCh, outputChannels = outCh,
                        matrix = matrix, pan = pan, channels = channels,
                        gain = o.optFloat("gain", 1f, 0f, 1f),
                        fades = fades,
                    ),
                )
            }
        }
    }

    fun parseSpeedSegments(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<SpeedSegmentSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val startMs = o.optLong("startMs", -1L)
                val endMs = if (o.has("endMs") && !o.isNull("endMs")) o.optLong("endMs", -1L) else null
                val speed = o.optDouble("speed", Double.NaN)
                if (startMs < 0L || !speed.isFinite() || speed < 0.25 || speed > 8.0 || (endMs != null && endMs <= startMs)) {
                    issues.err("invalid-speed-segment", "$scope[$i] 变速段无效（需要 0 <= startMs < endMs 且 speed 在 0.25..8.0）。")
                    continue
                }
                add(SpeedSegmentSpec(startMs = startMs, endMs = endMs, speed = speed.toFloat()))
            }
        }.sortedBy { it.startMs }
    }

    // --------------------------------------------------- Official SpeedProvider ----

    /** Builds a strictly-monotonic Media3 [SpeedProvider]; returns `null` when speed is uniformly 1.0x. */
    fun buildSpeedProvider(baseSpeed: Float, segments: List<SpeedSegmentSpec>): SpeedProvider? {
        val base = baseSpeed.coerceIn(0.25f, 8f)
        if (segments.isEmpty()) {
            if (abs(base - 1f) <= 0.01f) return null
            return object : SpeedProvider {
                override fun getSpeed(timeUs: Long): Float = base
                override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
            }
        }
        val sorted = segments.sortedBy { it.startMs }
        val pts = sortedSetOf(0L).apply {
            for (seg in sorted) {
                add(seg.startMs.coerceAtLeast(0L) * 1000L)
                seg.endMs?.takeIf { it > seg.startMs }?.let { add(it * 1000L) }
            }
        }.toList()
        val changeTimes = ArrayList<Long>(pts.size)
        val changeSpeeds = ArrayList<Float>(pts.size)
        for (tUs in pts) {
            var s = base
            for (seg in sorted) {
                val endUs = seg.endMs?.let { it * 1000L } ?: Long.MAX_VALUE
                if (tUs in (seg.startMs * 1000L) until endUs) s = seg.speed.coerceIn(0.25f, 8f)
            }
            if (changeSpeeds.isEmpty() || abs(changeSpeeds.last() - s) > 1e-4f) {
                changeTimes.add(tUs)
                changeSpeeds.add(s)
            }
        }
        if (changeSpeeds.size == 1 && abs(changeSpeeds[0] - 1f) <= 0.01f) return null
        val timesArr = changeTimes.toLongArray()
        val speedsArr = changeSpeeds.toFloatArray()
        return object : SpeedProvider {
            override fun getSpeed(timeUs: Long): Float {
                val t = timeUs.coerceAtLeast(0L)
                var idx = timesArr.binarySearch(t)
                if (idx < 0) idx = (-idx - 2).coerceAtLeast(0)
                return speedsArr[idx]
            }

            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
                val t = timeUs.coerceAtLeast(0L)
                val idx = timesArr.binarySearch(t)
                val nextIdx = if (idx >= 0) idx + 1 else -idx - 1
                return if (nextIdx < timesArr.size) timesArr[nextIdx] else C.TIME_UNSET
            }
        }
    }

    /** Delegates exact duration mapping directly to Media3's official [SpeedProviderUtil]. */
    fun computeSpeedMappedDurationMs(
        rawDurationMs: Long,
        baseSpeed: Float,
        segments: List<SpeedSegmentSpec>,
    ): Long {
        if (rawDurationMs <= 0L) return 0L
        val provider = buildSpeedProvider(baseSpeed, segments) ?: return rawDurationMs
        val mappedUs = SpeedProviderUtil.getDurationAfterSpeedProviderApplied(provider, rawDurationMs * 1000L)
        return ((mappedUs + 500L) / 1000L).coerceAtLeast(1L)
    }

    /** Maps a clip-local output timestamp back to source media ms via official [SpeedProviderUtil.SpeedProviderMapper]. */
    fun mapOutputTimeToSourceMs(
        outputLocalMs: Long,
        baseSpeed: Float,
        segments: List<SpeedSegmentSpec>,
    ): Long {
        val safeMs = outputLocalMs.coerceAtLeast(0L)
        val provider = buildSpeedProvider(baseSpeed, segments) ?: return safeMs
        return SpeedProviderUtil.SpeedProviderMapper(provider).getOriginalTimeUs(safeMs * 1000L) / 1000L
    }

    // --------------------------------------------------- Official Media3 GPU Effects ----

    /**
     * Converts [VideoEffectSpec] list directly into official Media3 1.11.1 [Effect] instances.
     *
     * @param sourceFps Probed source frame rate so exact integer divisors use `FrameDropEffect.createSimpleFrameDropEffect`.
     * @param activeAtMs When non-null (single-frame `FrameExtractor` still), evaluates time-varying
     *   effects and `startMs`/`endMs` windows directly at that exact timeline timestamp.
     * @param totalDurationMs Clip or timeline duration used to resolve implicit `from`/`to` endpoints and `fadeOutMs`.
     * @param canvasWidth Optional fallback canvas width for `{type: "fit"}` when `width` is omitted.
     * @param canvasHeight Optional fallback canvas height for `{type: "fit"}` when `height` is omitted.
     */
    fun buildVideoEffects(
        context: Context,
        specs: List<VideoEffectSpec>,
        baseDir: File?,
        sourceFps: Float = 0f,
        activeAtMs: Long? = null,
        totalDurationMs: Long = 0L,
        canvasWidth: Int = 0,
        canvasHeight: Int = 0,
    ): List<Effect> {
        if (specs.isEmpty()) return emptyList()
        val effects = ArrayList<Effect>(specs.size)
        val pendingOverlays = ArrayList<VideoEffectSpec>()

        fun flushOverlays() {
            if (pendingOverlays.isEmpty()) return
            val slots = packOverlaySlotsPreservingZOrder(pendingOverlays)
            val builtOverlays = ArrayList<TextureOverlay>(slots.size)
            for (slotSpecs in slots) {
                builtOverlays.add(buildOverlaySlot(context, slotSpecs, baseDir, activeAtMs, totalDurationMs))
            }
            var idx = 0
            while (idx < builtOverlays.size) {
                val end = min(idx + MAX_SDR_OVERLAYS_PER_EFFECT, builtOverlays.size)
                effects.add(OverlayEffect(ArrayList(builtOverlays.subList(idx, end))))
                idx = end
            }
            pendingOverlays.clear()
        }

        for (spec in specs) {
            if (activeAtMs != null && !spec.isActiveAt(activeAtMs)) continue
            val isTimed = activeAtMs == null && (spec.startMs != null || spec.endMs != null)
            val startUs = (spec.startMs ?: 0L).coerceAtLeast(0L) * 1000L
            val endUs = spec.endMs?.let { it * 1000L } ?: Long.MAX_VALUE
            if (isTimed && endUs <= startUs) continue

            if (spec.isOverlay()) {
                pendingOverlays.add(spec)
                continue
            }
            flushOverlays()

            // Effects that natively handle [startMs, endMs] and/or keyframes inside getMatrix()
            // bypass TimestampWrapper completely (zero FrameCache extra GPU copy pass!).
            when (spec.type) {
                "crop" -> effects.add(Crop(spec.left, spec.right, spec.bottom, spec.top))
                "fit" -> {
                    val tw = if (spec.width > 0) spec.width else canvasWidth
                    val th = if (spec.height > 0) spec.height else canvasHeight
                    if (tw > 0 && th > 0) {
                        effects.add(Presentation.createForWidthAndHeight(tw, th, resolvePresentationLayout(spec.mode)))
                    }
                }
                "scale_rotate" -> {
                    if (spec.usesDynamicMatrixTransform()) {
                        effects.add(buildDynamicMatrixTransformation(spec, activeAtMs, totalDurationMs))
                    } else {
                        effects.add(
                            ScaleAndRotateTransformation.Builder()
                                .setScale(spec.scaleX, spec.scaleY)
                                .setRotationDegrees(spec.rotationDegrees)
                                .build(),
                        )
                    }
                }
                "lanczos" -> effects.add(
                    if (spec.flexibleOrientation) {
                        LanczosResample.scaleToFitWithFlexibleOrientation(spec.width, spec.height)
                    } else {
                        LanczosResample.scaleToFit(spec.width, spec.height)
                    },
                )
                "hsl" -> effects.add(buildHslRgbMatrixEffect(spec, activeAtMs, totalDurationMs))
                "brightness" -> {
                    if (spec.colorKeyframes.isNotEmpty() || isTimed) {
                        effects.add(buildDynamicColorRgbMatrixEffect(spec, activeAtMs, totalDurationMs))
                    } else {
                        effects.add(Brightness(spec.value))
                    }
                }
                "contrast" -> {
                    if (spec.colorKeyframes.isNotEmpty() || isTimed) {
                        effects.add(buildDynamicColorRgbMatrixEffect(spec, activeAtMs, totalDurationMs))
                    } else {
                        effects.add(Contrast(spec.value))
                    }
                }
                "rgb" -> {
                    if (spec.colorKeyframes.isNotEmpty() || isTimed) {
                        effects.add(buildDynamicColorRgbMatrixEffect(spec, activeAtMs, totalDurationMs))
                    } else {
                        effects.add(
                            RgbAdjustment.Builder()
                                .setRedScale(spec.red)
                                .setGreenScale(spec.green)
                                .setBlueScale(spec.blue)
                                .build(),
                        )
                    }
                }
                "filter" -> {
                    val fx: GlEffect = if (spec.mode == "inverted") RgbFilter.createInvertedFilter() else RgbFilter.createGrayscaleFilter()
                    effects.add(if (isTimed) TimestampWrapper(fx, startUs, endUs) else fx)
                }
                "lut" -> {
                    val fx = buildSingleColorLut(context, spec.path, baseDir)
                    effects.add(if (isTimed) TimestampWrapper(fx, startUs, endUs) else fx)
                }
                "blur" -> {
                    val fx = GaussianBlur(spec.sigma, spec.numStdDev)
                    effects.add(if (isTimed) TimestampWrapper(fx, startUs, endUs) else fx)
                }
                "blur_bg" -> effects.add(GaussianBlurWithFrameOverlaid(spec.sigma, spec.numStdDev, spec.scaleX, spec.scaleY))
                "alpha" -> {
                    val fx = AlphaScale(spec.value)
                    effects.add(if (isTimed) TimestampWrapper(fx, startUs, endUs) else fx)
                }
                "fps" -> {
                    val effInFps = if (spec.inputFps > 0f) spec.inputFps else sourceFps
                    effects.add(
                        if (shouldUseSimpleFrameDrop(effInFps, spec.targetFps)) {
                            FrameDropEffect.createSimpleFrameDropEffect(effInFps, spec.targetFps)
                        } else {
                            FrameDropEffect.createDefaultFrameDropEffect(spec.targetFps)
                        },
                    )
                }
            }
        }
        flushOverlays()
        return effects
    }

    private fun buildHslRgbMatrixEffect(
        spec: VideoEffectSpec,
        activeAtMs: Long?,
        totalDurationMs: Long,
    ): RgbMatrix {
        val isDynamic = activeAtMs == null && (spec.colorKeyframes.isNotEmpty() || spec.startMs != null || spec.endMs != null)
        if (!isDynamic) {
            val evaluated = evaluateColorAt(spec, activeAtMs ?: 0L, totalDurationMs)
            val sdrMat = buildHslRgbMatrix(evaluated.hue, evaluated.saturation, evaluated.lightness, useHdr = false)
            val hdrMat = buildHslRgbMatrix(evaluated.hue, evaluated.saturation, evaluated.lightness, useHdr = true)
            return RgbMatrix { _, useHdr -> if (useHdr) hdrMat else sdrMat }
        }
        return RgbMatrix { presentationTimeUs, useHdr ->
            val timeMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
            if (!spec.isActiveAt(timeMs)) {
                IDENTITY_4X4
            } else {
                val c = evaluateColorAt(spec, timeMs, totalDurationMs)
                buildHslRgbMatrix(c.hue, c.saturation, c.lightness, useHdr)
            }
        }
    }

    private fun buildDynamicColorRgbMatrixEffect(
        spec: VideoEffectSpec,
        activeAtMs: Long?,
        totalDurationMs: Long,
    ): RgbMatrix {
        if (activeAtMs != null) {
            val c = evaluateColorAt(spec, activeAtMs, totalDurationMs)
            val fixed = when (spec.type) {
                "brightness" -> buildBrightnessRgbMatrix(c.value)
                "contrast" -> buildContrastRgbMatrix(c.value)
                else -> buildRgbScaleMatrix(c.red, c.green, c.blue)
            }
            return RgbMatrix { _, _ -> fixed }
        }
        return RgbMatrix { presentationTimeUs, _ ->
            val timeMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
            if (!spec.isActiveAt(timeMs)) {
                IDENTITY_4X4
            } else {
                val c = evaluateColorAt(spec, timeMs, totalDurationMs)
                when (spec.type) {
                    "brightness" -> buildBrightnessRgbMatrix(c.value)
                    "contrast" -> buildContrastRgbMatrix(c.value)
                    else -> buildRgbScaleMatrix(c.red, c.green, c.blue)
                }
            }
        }
    }

    private fun buildDynamicMatrixTransformation(
        spec: VideoEffectSpec,
        activeAtMs: Long?,
        totalDurationMs: Long,
    ): MatrixTransformation {
        return object : MatrixTransformation {
            @Volatile
            private var aspectRatio: Float = 1f
            private val matrix = Matrix()

            override fun configure(inputWidth: Int, inputHeight: Int): Media3Size {
                val w = inputWidth.coerceAtLeast(1)
                val h = inputHeight.coerceAtLeast(1)
                aspectRatio = w.toFloat() / h.toFloat()
                return Media3Size(w, h)
            }

            override fun getMatrix(presentationTimeUs: Long): Matrix {
                val timeMs = activeAtMs ?: (presentationTimeUs / 1000L).coerceAtLeast(0L)
                if (!spec.isActiveAt(timeMs)) {
                    matrix.reset()
                    return matrix
                }
                val tf = evaluateTransformAt(spec, timeMs, totalDurationMs)
                val values = computeDynamicTransformMatrix3x3(
                    scaleX = tf.scaleX,
                    scaleY = tf.scaleY,
                    rotationDegrees = tf.rotationDegrees,
                    translateX = tf.translateX,
                    translateY = tf.translateY,
                    pivotX = tf.pivotX,
                    pivotY = tf.pivotY,
                    flipX = spec.flipX,
                    flipY = spec.flipY,
                    aspectRatio = aspectRatio,
                )
                matrix.setValues(values)
                return matrix
            }
        }
    }

    private fun buildOverlaySettingsFromSpec(
        spec: VideoEffectSpec,
        evaluated: OverlayKeyframe?,
    ): StaticOverlaySettings {
        if (evaluated == null || evaluated.alpha <= 1e-4f) return HIDDEN_OVERLAY_SETTINGS
        return StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(evaluated.x.coerceIn(-2f, 2f), evaluated.y.coerceIn(-2f, 2f))
            .setOverlayFrameAnchor(spec.overlayAnchorX.coerceIn(-1f, 1f), spec.overlayAnchorY.coerceIn(-1f, 1f))
            .setScale(evaluated.scaleX, evaluated.scaleY)
            .setRotationDegrees(evaluated.rotationDegrees)
            .setAlphaScale(evaluated.alpha.coerceIn(0f, 1f))
            .build()
    }

    private fun decodeOverlayBitmap(context: Context, spec: VideoEffectSpec, baseDir: File?): Bitmap {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, spec.path)
        val sourceSpec = uri.path?.takeIf { uri.scheme == "file" && !uri.path.isNullOrBlank() } ?: uri.toString()
        val stamp = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            val f = File(requireNotNull(uri.path))
            if (f.isFile) FileStamp(f.absolutePath, f.length(), f.lastModified()) else null
        } else {
            null
        }
        return if (stamp != null) {
            val cached = synchronized(lutCubeCacheLock) { overlayImageCache[stamp] }
            if (cached != null && !cached.isRecycled) {
                cached
            } else {
                val decoded = runCatching {
                    MediaPathResolver.decodeBitmap(
                        context = context,
                        rawSource = sourceSpec,
                        maxSide = 4096,
                        allowHardware = false,
                    )
                }.getOrNull() ?: throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码叠加图片：${spec.path}"),
                )
                synchronized(lutCubeCacheLock) {
                    if (decoded.allocationByteCount.toLong() <= OVERLAY_IMAGE_CACHE_MAX_BYTES) {
                        overlayImageCache[stamp] = decoded
                        trimOverlayImageCacheLocked()
                    }
                }
                decoded
            }
        } else {
            runCatching {
                MediaPathResolver.decodeBitmap(
                    context = context,
                    rawSource = sourceSpec,
                    maxSide = 4096,
                    allowHardware = false,
                )
            }.getOrNull() ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码叠加图片：${spec.path}"),
            )
        }
    }

    private fun buildTextSpannable(spec: VideoEffectSpec): SpannableString {
        val span = SpannableString(spec.text)
        span.setSpan(ForegroundColorSpan(StudioTimelineParsingHelpers.parseColorArgb(spec.color, 0xFFFFFFFF.toInt())), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(AbsoluteSizeSpan(spec.sizePx, false), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (spec.bold) span.setSpan(StyleSpan(Typeface.BOLD), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (spec.backgroundColor.isNotBlank()) {
            val bg = StudioTimelineParsingHelpers.parseColorArgb(spec.backgroundColor, 0)
            if (bg != 0) span.setSpan(BackgroundColorSpan(bg), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return span
    }

    private fun buildOverlaySlot(
        context: Context,
        slotSpecs: List<VideoEffectSpec>,
        baseDir: File?,
        activeAtMs: Long?,
        totalDurationMs: Long,
    ): TextureOverlay {
        if (slotSpecs.size == 1) {
            val spec = slotSpecs[0]
            val isStatic = activeAtMs != null || !spec.isTimeVarying()
            if (spec.type == "image") {
                val bmp = decodeOverlayBitmap(context, spec, baseDir)
                if (isStatic) {
                    val settings = buildOverlaySettingsFromSpec(spec, evaluateOverlayAt(spec, activeAtMs ?: 0L, totalDurationMs))
                    return BitmapOverlay.createStaticBitmapOverlay(bmp, settings)
                }
                return object : BitmapOverlay() {
                    override fun getBitmap(presentationTimeUs: Long): Bitmap = bmp
                    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                        val tMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                        return buildOverlaySettingsFromSpec(spec, evaluateOverlayAt(spec, tMs, totalDurationMs))
                    }
                }
            } else {
                val span = buildTextSpannable(spec)
                if (isStatic) {
                    val settings = buildOverlaySettingsFromSpec(spec, evaluateOverlayAt(spec, activeAtMs ?: 0L, totalDurationMs))
                    return TextOverlay.createStaticTextOverlay(span, settings)
                }
                return object : TextOverlay() {
                    override fun getText(presentationTimeUs: Long): SpannableString = span
                    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                        val tMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                        return buildOverlaySettingsFromSpec(spec, evaluateOverlayAt(spec, tMs, totalDurationMs))
                    }
                }
            }
        }

        // Multiple non-overlapping timed overlays sharing 1 GPU sampler slot (same type guaranteed by packer).
        val firstType = slotSpecs.first().type
        if (firstType == "image") {
            val bitmaps = slotSpecs.map { decodeOverlayBitmap(context, it, baseDir) }
            return object : BitmapOverlay() {
                private fun pickIndex(timeMs: Long): Int {
                    for (i in slotSpecs.indices) {
                        if (slotSpecs[i].isActiveAt(timeMs)) return i
                    }
                    return -1
                }

                override fun getBitmap(presentationTimeUs: Long): Bitmap {
                    val tMs = activeAtMs ?: (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val idx = pickIndex(tMs)
                    return bitmaps[if (idx >= 0) idx else 0]
                }

                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                    val tMs = activeAtMs ?: (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val idx = pickIndex(tMs)
                    if (idx < 0) return HIDDEN_OVERLAY_SETTINGS
                    val s = slotSpecs[idx]
                    return buildOverlaySettingsFromSpec(s, evaluateOverlayAt(s, tMs, totalDurationMs))
                }
            }
        } else {
            val spans = slotSpecs.map { buildTextSpannable(it) }
            return object : TextOverlay() {
                private fun pickIndex(timeMs: Long): Int {
                    for (i in slotSpecs.indices) {
                        if (slotSpecs[i].isActiveAt(timeMs)) return i
                    }
                    return -1
                }

                override fun getText(presentationTimeUs: Long): SpannableString {
                    val tMs = activeAtMs ?: (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val idx = pickIndex(tMs)
                    return spans[if (idx >= 0) idx else 0]
                }

                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                    val tMs = activeAtMs ?: (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val idx = pickIndex(tMs)
                    if (idx < 0) return HIDDEN_OVERLAY_SETTINGS
                    val s = slotSpecs[idx]
                    return buildOverlaySettingsFromSpec(s, evaluateOverlayAt(s, tMs, totalDurationMs))
                }
            }
        }
    }

    private fun buildSingleColorLut(context: Context, path: String, baseDir: File?): GlEffect {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, path)
        if (path.lowercase(Locale.US).endsWith(".cube")) {
            val cube = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                val file = File(requireNotNull(uri.path))
                val stamp = FileStamp(file.absolutePath, file.length(), file.lastModified())
                val cached = synchronized(lutCubeCacheLock) { lutCubeCache[stamp] }
                if (cached != null) {
                    cached
                } else {
                    val parsed = parseAdobeCubeLut(file.readText(Charsets.UTF_8))
                    synchronized(lutCubeCacheLock) { lutCubeCache[stamp] = parsed }
                    parsed
                }
            } else {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法读取 3D LUT 文件：$path"))
                parseAdobeCubeLut(text)
            }
            return SingleColorLut.createFromCube(cube)
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            BitmapFactory.decodeFile(MediaPathResolver.resolveExistingFile(context, requireNotNull(uri.path)).absolutePath, opts)
        } else {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码 LUT 图片：$path"))
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        if (argb.width !in 2..65 || argb.width * argb.width != argb.height) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "Media3 SingleColorLut 图片必须为 N × N²（实测 ${argb.width}×${argb.height}），或直接传入 .cube 3D LUT。",
                ),
            )
        }
        return SingleColorLut.createFromBitmap(argb)
    }

    /**
     * Parses a standard Adobe `.cube` 3D LUT (`LUT_3D_SIZE N`, R-fastest -> G -> B-slowest) directly
     * into Media3 `SingleColorLut.createFromCube(cube[r][g][b])` layout. When non-unit `DOMAIN_MIN`
     * / `DOMAIN_MAX` is declared, trilinearly resamples onto Media3's uniform `[0, 1]³` lattice.
     */
    internal fun parseAdobeCubeLut(content: String): Array<Array<IntArray>> {
        var size = -1
        var saw1D = false
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)
        val ws = Regex("""\s+""")
        val rawR = ArrayList<Float>(4096)
        val rawG = ArrayList<Float>(4096)
        val rawB = ArrayList<Float>(4096)
        for (raw in content.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(ws)
            when (parts[0].uppercase(Locale.US)) {
                "LUT_3D_SIZE" -> { size = parts.getOrNull(1)?.toIntOrNull() ?: -1; continue }
                "LUT_1D_SIZE" -> { saw1D = true; continue }
                "TITLE" -> continue
                "DOMAIN_MIN" -> {
                    if (parts.size >= 4) {
                        parts[1].toFloatOrNull()?.let { domainMin[0] = it }
                        parts[2].toFloatOrNull()?.let { domainMin[1] = it }
                        parts[3].toFloatOrNull()?.let { domainMin[2] = it }
                    }
                    continue
                }
                "DOMAIN_MAX" -> {
                    if (parts.size >= 4) {
                        parts[1].toFloatOrNull()?.let { domainMax[0] = it }
                        parts[2].toFloatOrNull()?.let { domainMax[1] = it }
                        parts[3].toFloatOrNull()?.let { domainMax[2] = it }
                    }
                    continue
                }
            }
            if (parts.size < 3) continue
            val r = parts[0].toFloatOrNull() ?: continue
            val g = parts[1].toFloatOrNull() ?: continue
            val b = parts[2].toFloatOrNull() ?: continue
            rawR.add(r.coerceIn(0f, 1f))
            rawG.add(g.coerceIn(0f, 1f))
            rawB.add(b.coerceIn(0f, 1f))
        }
        if (size == -1 && saw1D) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "仅支持 3D LUT（LUT_3D_SIZE），不支持 1D LUT。"))
        }
        if (size !in 2..65) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, ".cube 缺少有效 LUT_3D_SIZE（支持 2..65，实测 $size）。"))
        }
        val expected = size * size * size
        if (rawR.size != expected) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, ".cube LUT 数据行数不匹配：期望 $expected，实际 ${rawR.size}。"))
        }
        for (ch in 0..2) {
            if (domainMax[ch] <= domainMin[ch] + 1e-6f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, ".cube LUT 的 DOMAIN_MIN/DOMAIN_MAX 区间无效。"))
            }
        }
        val isUnitDomain =
            abs(domainMin[0]) < 1e-4f && abs(domainMin[1]) < 1e-4f && abs(domainMin[2]) < 1e-4f &&
                abs(domainMax[0] - 1f) < 1e-4f && abs(domainMax[1] - 1f) < 1e-4f && abs(domainMax[2] - 1f) < 1e-4f

        if (isUnitDomain) {
            val cube = Array(size) { Array(size) { IntArray(size) } }
            var idx = 0
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        val ri = (rawR[idx] * 255f).roundToInt().coerceIn(0, 255)
                        val gi = (rawG[idx] * 255f).roundToInt().coerceIn(0, 255)
                        val bi = (rawB[idx] * 255f).roundToInt().coerceIn(0, 255)
                        cube[r][g][b] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                        idx++
                    }
                }
            }
            return cube
        }

        // Non-unit DOMAIN_MIN / DOMAIN_MAX: trilinearly resample onto uniform [0, 1]^3 lattice
        // (at least 17^3 so small source cubes don't lose their domain clamp boundaries).
        val outSize = maxOf(size, 17).coerceAtMost(65)
        val outMaxIdx = (outSize - 1).toFloat()
        val srcMaxIdx = (size - 1).toFloat()
        val cube = Array(outSize) { Array(outSize) { IntArray(outSize) } }
        fun flatIndex(r: Int, g: Int, b: Int): Int = (b * size + g) * size + r
        fun sampleChannel(arr: ArrayList<Float>, ur: Float, ug: Float, ub: Float): Float {
            val rx = (ur.coerceIn(0f, 1f) * srcMaxIdx)
            val gy = (ug.coerceIn(0f, 1f) * srcMaxIdx)
            val bz = (ub.coerceIn(0f, 1f) * srcMaxIdx)
            val r0 = floor(rx).toInt().coerceIn(0, size - 1); val r1 = min(r0 + 1, size - 1); val fr = rx - r0
            val g0 = floor(gy).toInt().coerceIn(0, size - 1); val g1 = min(g0 + 1, size - 1); val fg = gy - g0
            val b0 = floor(bz).toInt().coerceIn(0, size - 1); val b1 = min(b0 + 1, size - 1); val fb = bz - b0

            val c000 = arr[flatIndex(r0, g0, b0)]; val c100 = arr[flatIndex(r1, g0, b0)]
            val c010 = arr[flatIndex(r0, g1, b0)]; val c110 = arr[flatIndex(r1, g1, b0)]
            val c001 = arr[flatIndex(r0, g0, b1)]; val c101 = arr[flatIndex(r1, g0, b1)]
            val c011 = arr[flatIndex(r0, g1, b1)]; val c111 = arr[flatIndex(r1, g1, b1)]

            val c00 = c000 + (c100 - c000) * fr
            val c10 = c010 + (c110 - c010) * fr
            val c01 = c001 + (c101 - c001) * fr
            val c11 = c011 + (c111 - c011) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            return (c0 + (c1 - c0) * fb).coerceIn(0f, 1f)
        }

        val spanR = domainMax[0] - domainMin[0]
        val spanG = domainMax[1] - domainMin[1]
        val spanB = domainMax[2] - domainMin[2]
        for (b in 0 until outSize) {
            val ub = ((b / outMaxIdx) - domainMin[2]) / spanB
            for (g in 0 until outSize) {
                val ug = ((g / outMaxIdx) - domainMin[1]) / spanG
                for (r in 0 until outSize) {
                    val ur = ((r / outMaxIdx) - domainMin[0]) / spanR
                    val ri = (sampleChannel(rawR, ur, ug, ub) * 255f).roundToInt().coerceIn(0, 255)
                    val gi = (sampleChannel(rawG, ur, ug, ub) * 255f).roundToInt().coerceIn(0, 255)
                    val bi = (sampleChannel(rawB, ur, ug, ub) * 255f).roundToInt().coerceIn(0, 255)
                    cube[r][g][b] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
        }
        return cube
    }

    // --------------------------------------------------- Official Media3 Audio Processors ----

    /** Directly instantiates official Media3 1.11.1 audio processors (zero custom DSP or matrices). */
    fun buildAudioProcessors(specs: List<AudioEffectSpec>): List<AudioProcessor> {
        if (specs.isEmpty()) return emptyList()
        return buildList(specs.size) {
            for (spec in specs) {
                when (spec.type) {
                    "skip_silence" -> add(
                        SilenceSkippingAudioProcessor(
                            spec.minSilenceMs * 1000L,
                            spec.silenceRetentionRatio,
                            spec.maxSilenceToKeepMs * 1000L,
                            spec.minVolumePct,
                            spec.silenceThreshold.coerceIn(1, 32767).toShort(),
                        ).apply { setEnabled(true) },
                    )
                    "pitch" -> add(
                        SonicAudioProcessor().apply {
                            setPitch(spec.pitch)
                            if (spec.outputSampleRateHz != SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE) {
                                setOutputSampleRateHz(spec.outputSampleRateHz)
                            }
                        },
                    )
                    "channel_mix" -> add(buildChannelMixingProcessor(spec))
                    "channel_map" -> if (spec.channels.isNotEmpty()) {
                        add(ChannelMappingAudioProcessor().apply { setChannelMap(ImmutableIntArray.copyOf(spec.channels)) })
                    }
                    "gain_curve" -> addAll(buildGainCurveProcessors(spec))
                }
            }
        }
    }

    /**
     * Pure-JVM constant-power stereo pan mixing matrix coefficients (`inputChannels x 2`, row-major
     * `inCh * 2 + outCh`) for Media3's official [ChannelMixingMatrix].
     * - Mono (`inCh == 1`): true constant-power `gL = cos((pan + 1) * PI/4)`, `gR = sin((pan + 1) * PI/4)` (`gL^2 + gR^2 == 1`).
     * - Stereo (`inCh == 2`): constant-power balance preserving unity center (`pan=0 -> [1,0,0,1]`).
     * - Surround (`3..6 -> 2`): scales Media3's official constant-power downmix columns by stereo balance gains.
     */
    internal fun computeConstantPowerPanCoeffs(inputChannels: Int, pan: Float): FloatArray {
        val p = pan.coerceIn(-1f, 1f)
        if (inputChannels == 1) {
            val angle = (p + 1f) * (PI / 4.0)
            return floatArrayOf(cos(angle).toFloat().coerceAtLeast(0f), sin(angle).toFloat().coerceAtLeast(0f))
        }
        val gL = cos((p.coerceAtLeast(0f) * PI) * 0.5).toFloat().coerceAtLeast(0f)
        val gR = cos(((-p).coerceAtLeast(0f) * PI) * 0.5).toFloat().coerceAtLeast(0f)
        if (inputChannels == 2) {
            return floatArrayOf(gL, 0f, 0f, gR)
        }
        val safeIn = inputChannels.coerceIn(1, 6)
        val base = ChannelMixingMatrix.createForConstantPower(safeIn, 2)
        val coeffs = FloatArray(safeIn * 2)
        for (row in 0 until safeIn) {
            coeffs[row * 2] = (base.getMixingCoefficient(row, 0) * gL).coerceAtLeast(0f)
            coeffs[row * 2 + 1] = (base.getMixingCoefficient(row, 1) * gR).coerceAtLeast(0f)
        }
        return coeffs
    }

    private fun buildChannelMixingProcessor(spec: AudioEffectSpec): ChannelMixingAudioProcessor {
        val mixer = ChannelMixingAudioProcessor()
        when (spec.mode) {
            "mono" -> for (inCh in 1..6) mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(inCh, 1))
            "pan" -> for (inCh in 1..6) {
                mixer.putChannelMixingMatrix(ChannelMixingMatrix(inCh, 2, computeConstantPowerPanCoeffs(inCh, spec.pan)))
            }
            "matrix" -> if (spec.matrix.size == spec.inputChannels * spec.outputChannels) {
                val coeffs = FloatArray(spec.matrix.size) { spec.matrix[it].coerceAtLeast(0f) }
                mixer.putChannelMixingMatrix(ChannelMixingMatrix(spec.inputChannels, spec.outputChannels, coeffs))
            }
            else -> for (inCh in 1..6) mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(inCh, 2))
        }
        return mixer
    }

    /**
     * Media3's official DefaultGainProvider.FADE_* constants ramp across [0, 1].
     * When baseGain is in (0, 1) with fades, chain a unity-gain fade processor followed by a
     * constant baseGain processor so fade endpoints match baseGain with zero volume jump and
     * zero custom FadeProvider math.
     */
    private fun buildGainCurveProcessors(spec: AudioEffectSpec): List<GainProcessor> {
        val baseGain = spec.gain.coerceIn(0f, 1f)
        val validFades = spec.fades.filter { it.durationMs * 1000L > 1L }
        if (validFades.isEmpty() || baseGain == 0f) {
            return listOf(GainProcessor(DefaultGainProvider.Builder(baseGain).build()))
        }
        val fadeBuilder = DefaultGainProvider.Builder(1f)
        for (fade in validFades) {
            val provider = when (fade.mode) {
                "in_linear" -> DefaultGainProvider.FADE_IN_LINEAR
                "out_linear" -> DefaultGainProvider.FADE_OUT_LINEAR
                "out_equal_power" -> DefaultGainProvider.FADE_OUT_EQUAL_POWER
                else -> DefaultGainProvider.FADE_IN_EQUAL_POWER
            }
            fadeBuilder.addFadeAt(fade.startMs.coerceAtLeast(0L) * 1000L, fade.durationMs * 1000L, provider)
        }
        val fadeProcessor = GainProcessor(fadeBuilder.build())
        return if (baseGain < 1f) {
            listOf(fadeProcessor, GainProcessor(DefaultGainProvider.Builder(baseGain).build()))
        } else {
            listOf(fadeProcessor)
        }
    }

    data class RateAutomationPoint(
        val timeMs: Long,
        val rate: Float,
        val curve: Float = 0f,
    )

    private fun bendAutomationCurve(u: Double, curve: Float): Double {
        val clampedU = u.coerceIn(0.0, 1.0)
        val c = curve.coerceIn(-1f, 1f)
        if (abs(c) < 1e-4f) return clampedU
        val exp = 2.0.pow((-c * 2.0).toDouble())
        return clampedU.pow(exp).coerceIn(0.0, 1.0)
    }

    /**
     * Converts `data-automation` `rate` lane points into piecewise-constant [SpeedSegmentSpec]s
     * fed directly to official Media3 [SpeedProvider] (ratio-eased per HyperFrames spec).
     */
    fun buildSpeedSegmentsFromRatePoints(points: List<RateAutomationPoint>): List<SpeedSegmentSpec> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.map {
            RateAutomationPoint(
                timeMs = it.timeMs.coerceAtLeast(0L),
                rate = it.rate.coerceIn(0.25f, 8f),
                curve = it.curve.coerceIn(-1f, 1f),
            )
        }.sortedBy { it.timeMs }
        val out = ArrayList<SpeedSegmentSpec>(sorted.size * 2)
        val first = sorted.first()
        if (first.timeMs > 0L) {
            out.add(SpeedSegmentSpec(startMs = 0L, endMs = first.timeMs, speed = first.rate))
        }
        for (i in 0 until sorted.lastIndex) {
            val p0 = sorted[i]
            val p1 = sorted[i + 1]
            val dt = p1.timeMs - p0.timeMs
            if (dt <= 0L) continue
            if (abs(p1.rate - p0.rate) < 0.01f || dt < 150L) {
                out.add(SpeedSegmentSpec(startMs = p0.timeMs, endMs = p1.timeMs, speed = p0.rate))
            } else {
                val steps = (dt / 150L).toInt().coerceIn(2, 24)
                val ratio = p1.rate.toDouble() / p0.rate.toDouble()
                for (s in 0 until steps) {
                    val segStart = p0.timeMs + (dt * s) / steps
                    val segEnd = if (s == steps - 1) p1.timeMs else p0.timeMs + (dt * (s + 1)) / steps
                    if (segEnd <= segStart) continue
                    val uMid = (s + 0.5) / steps.toDouble()
                    val eased = bendAutomationCurve(uMid, p0.curve)
                    val speed = (p0.rate.toDouble() * ratio.pow(eased)).toFloat().coerceIn(0.25f, 8f)
                    out.add(SpeedSegmentSpec(startMs = segStart, endMs = segEnd, speed = speed))
                }
            }
        }
        val last = sorted.last()
        out.add(SpeedSegmentSpec(startMs = last.timeMs, endMs = null, speed = last.rate))
        return out
    }

    /**
     * Builds an official Media3 [GainProcessor.GainProvider] for a `[0f, 1f]` volume automation
     * envelope (holds first value before first point and last value after last point).
     * Returns `null` when the curve is uniformly unity (`1.0`).
     */
    fun buildVolumeAutomationGainProvider(
        points: List<VolumeAutomationPoint>,
        itemOffsetMs: Long = 0L,
    ): GainProcessor.GainProvider? {
        if (points.isEmpty()) return null
        val sorted = points.map {
            VolumeAutomationPoint(
                timeMs = it.timeMs.coerceAtLeast(0L),
                value = it.value.coerceIn(0f, 1f),
                curve = it.curve.coerceIn(-1f, 1f),
            )
        }.sortedBy { it.timeMs }
        if (sorted.all { it.value >= 0.9999f }) return null

        val lastIdx = sorted.lastIndex
        val first = sorted[0]
        val last = sorted[lastIdx]

        fun upperBoundSegment(tMs: Double): Int {
            var lo = 0
            var hi = lastIdx
            while (lo + 1 < hi) {
                val mid = (lo + hi) ushr 1
                if (sorted[mid].timeMs.toDouble() <= tMs) lo = mid else hi = mid
            }
            return lo
        }

        return object : GainProcessor.GainProvider {
            override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float {
                val sr = sampleRate.coerceAtLeast(1)
                val tMs = itemOffsetMs.toDouble() + (samplePosition.coerceAtLeast(0L).toDouble() * 1000.0) / sr.toDouble()
                if (tMs < first.timeMs.toDouble()) return first.value
                if (tMs >= last.timeMs.toDouble()) return last.value
                val lo = upperBoundSegment(tMs)
                val p0 = sorted[lo]
                val p1 = sorted[lo + 1]
                val span = (p1.timeMs - p0.timeMs).toDouble()
                if (span <= 0.0) return p1.value
                val u = ((tMs - p0.timeMs.toDouble()) / span).coerceIn(0.0, 1.0)
                val eased = bendAutomationCurve(u, p0.curve)
                return (p0.value.toDouble() + (p1.value - p0.value).toDouble() * eased).toFloat().coerceIn(0f, 1f)
            }

            override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long {
                val pos = samplePosition.coerceAtLeast(0L)
                val sr = sampleRate.coerceAtLeast(1)
                val g = getGainFactorAtSamplePosition(pos, sr)
                if (g != 1f) return C.TIME_UNSET
                val tMs = itemOffsetMs.toDouble() + (pos.toDouble() * 1000.0) / sr.toDouble()
                if (tMs >= last.timeMs.toDouble() && last.value >= 1f) {
                    return C.TIME_END_OF_SOURCE
                }
                val maxFiniteEnd = pos + sr.toLong() * 60L
                if (tMs < first.timeMs.toDouble() && first.value >= 1f) {
                    val endSample = floor(((first.timeMs - itemOffsetMs).toDouble() * sr.toDouble()) / 1000.0).toLong()
                    return endSample.coerceIn(pos + 1L, maxFiniteEnd)
                }
                val lo = upperBoundSegment(tMs)
                val p0 = sorted[lo]
                val p1 = sorted[lo + 1]
                if (p0.value >= 1f && p1.value >= 1f) {
                    val endSample = floor(((p1.timeMs - itemOffsetMs).toDouble() * sr.toDouble()) / 1000.0).toLong()
                    return endSample.coerceIn(pos + 1L, maxFiniteEnd)
                }
                return pos + 1L
            }
        }
    }

    /** Wraps [buildVolumeAutomationGainProvider] in Media3's official [GainProcessor]. */
    fun buildVolumeAutomationGainProcessor(
        points: List<VolumeAutomationPoint>,
        itemOffsetMs: Long = 0L,
    ): GainProcessor? = buildVolumeAutomationGainProvider(points, itemOffsetMs)?.let { GainProcessor(it) }

    /**
     * Converts timeline-global duck windows (`[startMs, endMs]`) into smooth attack/release
     * [VolumeAutomationPoint]s (merging windows separated by `<= attackMs + releaseMs` to avoid
     * pumping) so auto-ducking runs directly on Media3's official [GainProcessor].
     */
    fun buildDuckingAutomationPoints(
        duckWindowsMs: List<LongRange>,
        duckGainLinear: Float,
        attackMs: Long = 40L,
        releaseMs: Long = 120L,
    ): List<VolumeAutomationPoint> {
        val gain = duckGainLinear.coerceIn(0f, 1f)
        if (duckWindowsMs.isEmpty() || gain >= 0.9999f) return emptyList()
        val safeAttack = attackMs.coerceAtLeast(0L)
        val safeRelease = releaseMs.coerceAtLeast(0L)
        val valid = duckWindowsMs
            .map { LongRange(it.first.coerceAtLeast(0L), it.last) }
            .filter { it.last > it.first }
            .sortedBy { it.first }
        if (valid.isEmpty()) return emptyList()

        val mergeGap = safeAttack + safeRelease
        val merged = ArrayList<LongRange>(valid.size)
        var cur = valid[0]
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.first <= cur.last + mergeGap) {
                cur = LongRange(cur.first, maxOf(cur.last, next.last))
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)

        val points = ArrayList<VolumeAutomationPoint>(merged.size * 4)
        for (win in merged) {
            val rampInStart = (win.first - safeAttack).coerceAtLeast(0L)
            val rampInEnd = win.first
            if (rampInEnd > rampInStart) {
                points.add(VolumeAutomationPoint(rampInStart, 1f))
                points.add(VolumeAutomationPoint(rampInEnd, gain))
            } else {
                points.add(VolumeAutomationPoint(0L, gain))
            }
            points.add(VolumeAutomationPoint(win.last, gain))
            points.add(VolumeAutomationPoint(win.last + safeRelease, 1f))
        }
        return points
    }

    /** Runs timeline-global ducking through Media3's official [GainProcessor] with zero custom PCM loops. */
    fun buildDuckingGainProcessor(
        duckWindowsMs: List<LongRange>,
        duckGainLinear: Float,
        itemTimelineStartMs: Long = 0L,
        attackMs: Long = 40L,
        releaseMs: Long = 120L,
    ): GainProcessor? {
        val points = buildDuckingAutomationPoints(
            duckWindowsMs = duckWindowsMs,
            duckGainLinear = duckGainLinear,
            attackMs = attackMs,
            releaseMs = releaseMs,
        )
        return buildVolumeAutomationGainProcessor(points, itemOffsetMs = itemTimelineStartMs)
    }
}
