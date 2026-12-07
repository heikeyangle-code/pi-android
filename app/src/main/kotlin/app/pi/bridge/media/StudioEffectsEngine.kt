package app.pi.bridge.media

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.ConvolutionFunction1D
import androidx.media3.effect.GaussianFunction
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.SeparableConvolution
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/**
 * Official Media3 1.11.1 studio visual effects built directly on Media3 primitives:
 *  - [RampedRgbMatrixEffect]: implements `androidx.media3.effect.RgbMatrix` so time-varying clip
 *    parameter ramps (`brightness`, `contrast`, `saturation`, `exposure`, `alpha`) and dip-fades
 *    to any custom hex color (`clip.fade: { in, out, color, curve }`) fuse into Media3's single
 *    `DefaultShaderProgram` draw call with ZERO extra FBOs (works for both SDR and HDR!).
 *  - [RampedBlurEffect]: extends `androidx.media3.effect.SeparableConvolution` returning official
 *    `GaussianFunction(sigma(t), 2.5f)` per frame for smooth focus-pull / blur ramps.
 *  - [AspectFitWidthGlEffect]: explicit `fit: "fit_width"` scaling matching canvas width edge-to-edge.
 *  - [BlendPresetGlEffect] + [ShaderPresetLibrary]: 8 cinema GPU presets (`grain`, `light_leak`,
 *    `vignette`, `bokeh`, `film_halation`, `bloom`, `chromatic_aberration`, `duotone`) with 8
 *    standard Photoshop/Porter-Duff blend modes (`normal`, `screen`, `multiply`, `overlay`, `add`,
 *    `soft_light`, `lighten`, `darken`) and `opacity`, runnable zero-copy inside Media3 Transformer
 *    OR standalone in `shader_render` AGSL.
 */
@OptIn(UnstableApi::class)
object StudioEffectsEngine {

    // ----------------------------------------- Ramped RgbMatrix & Fades ----

    data class ScalarRamp(
        val from: Float,
        val to: Float,
        val startMs: Long = 0L,
        val endMs: Long = -1L, // -1 => clip duration
        val curve: String = "ease_in_out",
    ) {
        fun evaluate(localMs: Double, clipDurationMs: Long): Float {
            val resolvedEnd = if (endMs > startMs) endMs.toDouble() else clipDurationMs.coerceAtLeast(1L).toDouble()
            val span = (resolvedEnd - startMs.toDouble()).coerceAtLeast(1.0)
            val raw = ((localMs - startMs.toDouble()) / span).coerceIn(0.0, 1.0)
            val eased = AudioDspMath.evaluateEasing(raw, curve).toFloat()
            return from + (to - from) * eased
        }
    }

    data class ClipFadeSpec(
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val colorR: Float = 0f,
        val colorG: Float = 0f,
        val colorB: Float = 0f,
        val curve: String = "ease_in_out",
    ) {
        val isNoOp: Boolean get() = fadeInMs <= 0L && fadeOutMs <= 0L

        /**
         * Returns visibility `p in [0..1]` (`0` = solid fade color, `1` = full original frame).
         */
        fun evaluateVisibility(localMs: Double, clipDurationMs: Long): Float {
            var vis = 1f
            if (fadeInMs > 0L && localMs < fadeInMs.toDouble()) {
                val raw = (localMs / fadeInMs.toDouble()).coerceIn(0.0, 1.0)
                vis = minOf(vis, AudioDspMath.evaluateEasing(raw, curve).toFloat().coerceIn(0f, 1f))
            }
            if (fadeOutMs > 0L && clipDurationMs > 0L) {
                val fadeOutStart = (clipDurationMs - fadeOutMs).coerceAtLeast(0L).toDouble()
                if (localMs > fadeOutStart) {
                    val raw = ((clipDurationMs.toDouble() - localMs) / fadeOutMs.toDouble()).coerceIn(0.0, 1.0)
                    vis = minOf(vis, AudioDspMath.evaluateEasing(raw, curve).toFloat().coerceIn(0f, 1f))
                }
            }
            return vis
        }
    }

    data class ClipColorRampConfig(
        val brightness: ScalarRamp? = null,
        val contrast: ScalarRamp? = null,
        val saturation: ScalarRamp? = null,
        val exposure: ScalarRamp? = null,
        val alpha: ScalarRamp? = null,
        val fade: ClipFadeSpec? = null,
    ) {
        val isEmpty: Boolean
            get() = brightness == null &&
                contrast == null &&
                saturation == null &&
                exposure == null &&
                alpha == null &&
                (fade == null || fade.isNoOp)
    }

    fun parseScalarRamp(raw: Any?, label: String, minVal: Float, maxVal: Float): ScalarRamp? {
        if (raw == null || raw === JSONObject.NULL) return null
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 必须是对象 {from, to, startMs?, endMs?|over?, curve?}。",
                    stage = "validation",
                ),
            )
        val from = obj.optDouble("from", 0.0).toFloat()
        val to = obj.optDouble("to", from.toDouble()).toFloat()
        if (from.isNaN() || to.isNaN() || from.isInfinite() || to.isInfinite()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.from/to 必须是有效数值。", stage = "validation"))
        }
        val startMs = obj.optLong("startMs", 0L).coerceAtLeast(0L)
        val overMs = if (obj.has("over") && !obj.isNull("over")) obj.optLong("over", -1L) else -1L
        val rawEndMs = if (obj.has("endMs") && !obj.isNull("endMs")) obj.optLong("endMs", -1L) else -1L
        val endMs = when {
            rawEndMs > startMs -> rawEndMs
            overMs > 0L -> startMs + overMs
            else -> -1L
        }
        val curve = obj.optString("curve").trim()
            .ifEmpty { obj.optString("easing").trim() }
            .ifEmpty { "ease_in_out" }
        if (!AudioDspMath.isValidEasingSpec(curve)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.curve 不支持：'$curve'。", stage = "validation"))
        }
        return ScalarRamp(
            from = from.coerceIn(minVal, maxVal),
            to = to.coerceIn(minVal, maxVal),
            startMs = startMs,
            endMs = endMs,
            curve = curve,
        )
    }

    fun parseClipFade(raw: Any?, label: String): ClipFadeSpec? {
        if (raw == null || raw === JSONObject.NULL) return null
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是对象 {in?, out?, color?, curve?}。", stage = "validation"),
            )
        val fadeIn = when {
            obj.has("in") && !obj.isNull("in") -> obj.optLong("in", 0L)
            obj.has("inMs") && !obj.isNull("inMs") -> obj.optLong("inMs", 0L)
            obj.has("fadeInMs") && !obj.isNull("fadeInMs") -> obj.optLong("fadeInMs", 0L)
            else -> 0L
        }.coerceAtLeast(0L)
        val fadeOut = when {
            obj.has("out") && !obj.isNull("out") -> obj.optLong("out", 0L)
            obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", 0L)
            obj.has("fadeOutMs") && !obj.isNull("fadeOutMs") -> obj.optLong("fadeOutMs", 0L)
            else -> 0L
        }.coerceAtLeast(0L)
        if (fadeIn == 0L && fadeOut == 0L) return null
        val colorHex = obj.optString("color", "#000000").trim().ifEmpty { "#000000" }
        val rgb = PiGlEffects.parseRgbHex(colorHex, "$label.color")
        val curve = obj.optString("curve").trim()
            .ifEmpty { obj.optString("easing").trim() }
            .ifEmpty { "ease_in_out" }
        if (!AudioDspMath.isValidEasingSpec(curve)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.curve 不支持：'$curve'。", stage = "validation"))
        }
        return ClipFadeSpec(
            fadeInMs = fadeIn,
            fadeOutMs = fadeOut,
            colorR = rgb[0],
            colorG = rgb[1],
            colorB = rgb[2],
            curve = curve,
        )
    }

    data class ParsedClipRamps(
        val colorConfig: ClipColorRampConfig?,
        val blurRamp: ScalarRamp?,
    )

    fun parseClipRampsAndFade(clip: JSONObject, label: String): ParsedClipRamps {
        val rampObj = clip.optJSONObject("ramp")
        val brightness = rampObj?.let { parseScalarRamp(it.opt("brightness"), "$label.ramp.brightness", -1f, 1f) }
        val contrast = rampObj?.let { parseScalarRamp(it.opt("contrast"), "$label.ramp.contrast", -1f, 1f) }
        val saturation = rampObj?.let { parseScalarRamp(it.opt("saturation"), "$label.ramp.saturation", 0f, 4f) }
        val exposure = rampObj?.let { parseScalarRamp(it.opt("exposure"), "$label.ramp.exposure", -4f, 4f) }
        val alpha = rampObj?.let { parseScalarRamp(it.opt("alpha"), "$label.ramp.alpha", 0f, 1f) }
        val blur = rampObj?.let { parseScalarRamp(it.opt("blur"), "$label.ramp.blur", 0f, 50f) }
        val fade = parseClipFade(clip.opt("fade"), "$label.fade")
        val cfg = ClipColorRampConfig(
            brightness = brightness,
            contrast = contrast,
            saturation = saturation,
            exposure = exposure,
            alpha = alpha,
            fade = fade,
        )
        return ParsedClipRamps(
            colorConfig = if (cfg.isEmpty) null else cfg,
            blurRamp = blur,
        )
    }

    /**
     * Pure-JVM-testable OpenGL column-major 4×4 matrix multiplication (`out = a * b`).
     * Does not depend on Android's stubbed `android.opengl.Matrix`.
     */
    internal fun multiply4x4(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (col in 0 until 4) {
            val c4 = col * 4
            for (row in 0 until 4) {
                out[c4 + row] =
                    a[row] * b[c4] +
                    a[4 + row] * b[c4 + 1] +
                    a[8 + row] * b[c4 + 2] +
                    a[12 + row] * b[c4 + 3]
            }
        }
        return out
    }

    internal fun identity4x4(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    /**
     * Computes the fused column-major 4×4 color matrix for [cfg] at [localMs] within [clipDurationMs].
     * Matches Media3's `DefaultShaderProgram` convention: `out.rgb = (uRgbMatrix * vec4(in.rgb, 1.0)).rgb`.
     */
    internal fun computeColorRampMatrix(
        cfg: ClipColorRampConfig,
        localMs: Double,
        clipDurationMs: Long,
        useHdr: Boolean = false,
    ): FloatArray {
        var m = identity4x4()

        // 1. Exposure: RGB *= 2^ev
        cfg.exposure?.let { ramp ->
            val ev = ramp.evaluate(localMs, clipDurationMs)
            if (abs(ev) > 1e-4f) {
                val s = 2.0.pow(ev.toDouble()).toFloat()
                val em = floatArrayOf(
                    s, 0f, 0f, 0f,
                    0f, s, 0f, 0f,
                    0f, 0f, s, 0f,
                    0f, 0f, 0f, 1f,
                )
                m = multiply4x4(em, m)
            }
        }

        // 2. Saturation (Rec.709 luminance weights: 0.2126, 0.7152, 0.0722)
        cfg.saturation?.let { ramp ->
            val s = ramp.evaluate(localMs, clipDurationMs).coerceIn(0f, 4f)
            if (abs(s - 1f) > 1e-4f) {
                val inv = 1f - s
                val rW = (if (useHdr) 0.2627f else 0.2126f) * inv
                val gW = (if (useHdr) 0.6780f else 0.7152f) * inv
                val bW = (if (useHdr) 0.0593f else 0.0722f) * inv
                val sm = floatArrayOf(
                    rW + s, rW, rW, 0f,
                    gW, gW + s, gW, 0f,
                    bW, bW, bW + s, 0f,
                    0f, 0f, 0f, 1f,
                )
                m = multiply4x4(sm, m)
            }
        }

        // 3. Contrast (matches Media3 Contrast.java formula exactly: f = (1+c)/(1.0001-c))
        cfg.contrast?.let { ramp ->
            val c = ramp.evaluate(localMs, clipDurationMs).coerceIn(-1f, 1f)
            if (abs(c) > 1e-4f) {
                val f = (1f + c) / (1.0001f - c)
                val t = 0.5f * (1f - f)
                val cm = floatArrayOf(
                    f, 0f, 0f, 0f,
                    0f, f, 0f, 0f,
                    0f, 0f, f, 0f,
                    t, t, t, 1f,
                )
                m = multiply4x4(cm, m)
            }
        }

        // 4. Brightness (matches Media3 Brightness.java: translate RGB by +b)
        cfg.brightness?.let { ramp ->
            val b = ramp.evaluate(localMs, clipDurationMs).coerceIn(-1f, 1f)
            if (abs(b) > 1e-4f) {
                val bm = floatArrayOf(
                    1f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f,
                    0f, 0f, 1f, 0f,
                    b, b, b, 1f,
                )
                m = multiply4x4(bm, m)
            }
        }

        // 5. Alpha ramp (RGB fade-to-black multiplier on opaque YUV surface)
        cfg.alpha?.let { ramp ->
            val a = ramp.evaluate(localMs, clipDurationMs).coerceIn(0f, 1f)
            if (a < 0.9999f) {
                val am = floatArrayOf(
                    a, 0f, 0f, 0f,
                    0f, a, 0f, 0f,
                    0f, 0f, a, 0f,
                    0f, 0f, 0f, 1f,
                )
                m = multiply4x4(am, m)
            }
        }

        // 6. Custom-color dip fade: out = p * in + (1 - p) * fadeColor
        cfg.fade?.takeIf { !it.isNoOp }?.let { fade ->
            val p = fade.evaluateVisibility(localMs, clipDurationMs)
            if (p < 0.9999f) {
                val inv = 1f - p
                val fm = floatArrayOf(
                    p, 0f, 0f, 0f,
                    0f, p, 0f, 0f,
                    0f, 0f, p, 0f,
                    fade.colorR * inv, fade.colorG * inv, fade.colorB * inv, 1f,
                )
                m = multiply4x4(fm, m)
            }
        }

        return m
    }

    /**
     * Fused zero-extra-FBO Media3 [RgbMatrix] for clip-level color ramps and dip-fades.
     */
    class RampedRgbMatrixEffect(
        private val config: ClipColorRampConfig,
        private val clipTimelineStartUs: Long,
        private val clipDurationMs: Long,
    ) : RgbMatrix {

        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = config.isEmpty

        override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
            val localMs = ((presentationTimeUs - clipTimelineStartUs).coerceAtLeast(0L)) / 1000.0
            return computeColorRampMatrix(config, localMs, clipDurationMs, useHdr = useHdr)
        }
    }

    /**
     * Official Media3 [SeparableConvolution] effect evaluating a time-varying [GaussianFunction]
     * sigma per frame for smooth focus-pull / blur ramps (`clip.ramp.blur`).
     */
    class RampedBlurEffect(
        private val ramp: ScalarRamp,
        private val clipTimelineStartUs: Long,
        private val clipDurationMs: Long,
        private val numStdDev: Float = 2.5f,
    ) : SeparableConvolution() {

        override fun getConvolution(presentationTimeUs: Long): ConvolutionFunction1D {
            val localMs = ((presentationTimeUs - clipTimelineStartUs).coerceAtLeast(0L)) / 1000.0
            val sigma = ramp.evaluate(localMs, clipDurationMs).coerceIn(0f, 50f)
            // Media3 GaussianFunction requires strictly positive sigma & numStdDev;
            // sigma = 0.01f with numStdDev = 0.5f has domain [-0.005, 0.005] -> crisp 1-tap identity!
            return if (sigma <= 0.05f) {
                GaussianFunction(0.01f, 0.5f)
            } else {
                GaussianFunction(sigma, numStdDev)
            }
        }
    }

    // ------------------------------------------- Fit-Width Aspect Effect ----

    /**
     * Explicit `fit: "fit_width"` effect: scales input proportionally so its width fills `targetWidth`
     * edge-to-edge (letterboxing top/bottom cleanly when shorter, or vertically centering & cropping
     * when taller).
     */
    class AspectFitWidthGlEffect(
        private val targetWidth: Int,
        private val targetHeight: Int,
    ) : GlEffect {

        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
            inputWidth == targetWidth && inputHeight == targetHeight

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : BaseGlShaderProgram(useHdr, 2) {
                private val glProgram = GlProgram(VERTEX_SHADER_ES100, FRAGMENT)
                private var inW = 1
                private var inH = 1
                private var outW = targetWidth.coerceAtLeast(2)
                private var outH = targetHeight.coerceAtLeast(2)

                init {
                    glProgram.setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    inW = inputWidth.coerceAtLeast(1)
                    inH = inputHeight.coerceAtLeast(1)
                    outW = if (targetWidth > 0) targetWidth else inW
                    outH = if (targetHeight > 0) targetHeight else inH
                    return Size(outW, outH)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val inAspect = inW.toFloat() / inH.toFloat()
                    val outAspect = outW.toFloat() / outH.toFloat()
                    // Scaled foreground height relative to output height when width == outW:
                    // scaledH = outW / inAspect => fracH = scaledH / outH = outAspect / inAspect
                    val fracH = (outAspect / inAspect).coerceIn(0.05f, 20f)
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatUniform("uFracH", fracH)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                }

                override fun release() {
                    super.release()
                    runCatching { glProgram.delete() }
                }
            }

        companion object {
            private const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform float uFracH;
varying vec2 vTexSamplingCoord;

void main() {
    float srcY = (vTexSamplingCoord.y - 0.5) / max(uFracH, 0.001) + 0.5;
    if (srcY < 0.0 || srcY > 1.0) {
        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    gl_FragColor = texture2D(uTexSampler, vec2(vTexSamplingCoord.x, srcY));
}
"""
        }
    }

    // ----------------------------------------- Built-in GPU Presets & Blend ----

    enum class ShaderPreset(val wire: String, val id: Int) {
        GRAIN("grain", 0),
        LIGHT_LEAK("light_leak", 1),
        VIGNETTE("vignette", 2),
        BOKEH("bokeh", 3),
        FILM_HALATION("film_halation", 4),
        BLOOM("bloom", 5),
        CHROMATIC_ABERRATION("chromatic_aberration", 6),
        DUOTONE("duotone", 7),
    }

    enum class BlendModeType(val wire: String, val id: Int) {
        NORMAL("normal", 0),
        SCREEN("screen", 1),
        MULTIPLY("multiply", 2),
        OVERLAY("overlay", 3),
        ADD("add", 4),
        SOFT_LIGHT("soft_light", 5),
        LIGHTEN("lighten", 6),
        DARKEN("darken", 7),
    }

    data class ShaderPresetConfig(
        val preset: ShaderPreset,
        val blendMode: BlendModeType = defaultBlendMode(preset),
        val opacity: Float = 1.0f,
        val intensity: Float = 0.55f,
        val speed: Float = 1.0f,
        val size: Float = 1.0f,
        val threshold: Float = 0.65f,
        val colorA: FloatArray = defaultColorA(preset),
        val colorB: FloatArray = defaultColorB(preset),
    )

    fun defaultBlendMode(preset: ShaderPreset): BlendModeType = when (preset) {
        ShaderPreset.LIGHT_LEAK, ShaderPreset.BOKEH, ShaderPreset.FILM_HALATION, ShaderPreset.BLOOM -> BlendModeType.SCREEN
        ShaderPreset.VIGNETTE -> BlendModeType.MULTIPLY
        else -> BlendModeType.NORMAL
    }

    fun defaultColorA(preset: ShaderPreset): FloatArray = when (preset) {
        ShaderPreset.DUOTONE -> floatArrayOf(0.08f, 0.12f, 0.24f)
        ShaderPreset.VIGNETTE -> floatArrayOf(0f, 0f, 0f)
        else -> floatArrayOf(1.0f, 0.58f, 0.24f)
    }

    fun defaultColorB(preset: ShaderPreset): FloatArray = when (preset) {
        ShaderPreset.DUOTONE -> floatArrayOf(0.98f, 0.84f, 0.56f)
        else -> floatArrayOf(0.95f, 0.22f, 0.42f)
    }

    fun parsePresetName(raw: String, label: String): ShaderPreset =
        when (raw.trim().lowercase(Locale.US)) {
            "grain", "film_grain" -> ShaderPreset.GRAIN
            "light_leak", "lightleak", "leak" -> ShaderPreset.LIGHT_LEAK
            "vignette" -> ShaderPreset.VIGNETTE
            "bokeh", "orbs" -> ShaderPreset.BOKEH
            "film_halation", "halation" -> ShaderPreset.FILM_HALATION
            "bloom", "glow" -> ShaderPreset.BLOOM
            "chromatic_aberration", "ca", "rgb_split" -> ShaderPreset.CHROMATIC_ABERRATION
            "duotone" -> ShaderPreset.DUOTONE
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 不支持的预设：'$raw'（支持 grain / light_leak / vignette / bokeh / film_halation / bloom / chromatic_aberration / duotone）。",
                    stage = "validation",
                ),
            )
        }

    fun parseBlendMode(raw: String?, defaultMode: BlendModeType = BlendModeType.NORMAL, label: String = "blendMode"): BlendModeType {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty()) return defaultMode
        return when (clean) {
            "normal", "alpha", "src_over" -> BlendModeType.NORMAL
            "screen" -> BlendModeType.SCREEN
            "multiply" -> BlendModeType.MULTIPLY
            "overlay" -> BlendModeType.OVERLAY
            "add", "plus", "linear_dodge" -> BlendModeType.ADD
            "soft_light", "softlight" -> BlendModeType.SOFT_LIGHT
            "lighten" -> BlendModeType.LIGHTEN
            "darken" -> BlendModeType.DARKEN
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 不支持的混合模式：'$raw'（支持 normal / screen / multiply / overlay / add / soft_light / lighten / darken）。",
                    stage = "validation",
                ),
            )
        }
    }

    fun parsePresetConfig(raw: Any?, label: String): ShaderPresetConfig? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals("none", true)) return null
            val preset = parsePresetName(trimmed, label)
            return ShaderPresetConfig(preset = preset)
        }
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是预设名称或配置对象 {preset, blendMode?, opacity?, intensity?, ...}。", stage = "validation"),
            )
        val pName = obj.optString("preset").trim().ifEmpty { obj.optString("name").trim() }
        if (pName.isEmpty() || pName.equals("none", true)) return null
        val preset = parsePresetName(pName, "$label.preset")
        val params = obj.optJSONObject("params") ?: obj.optJSONObject("presetParams") ?: obj
        val blend = parseBlendMode(
            obj.optString("blendMode").takeIf { it.isNotBlank() } ?: params.optString("blendMode").takeIf { it.isNotBlank() },
            defaultBlendMode(preset),
            "$label.blendMode",
        )
        val opacity = obj.optDouble("opacity", params.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
        val intensity = params.optDouble("intensity", params.optDouble("strength", 0.55)).toFloat().coerceIn(0f, 2f)
        val speed = params.optDouble("speed", 1.0).toFloat().coerceIn(0f, 10f)
        val size = params.optDouble("size", params.optDouble("radius", 1.0)).toFloat().coerceIn(0.1f, 5f)
        val threshold = params.optDouble("threshold", 0.65).toFloat().coerceIn(0.05f, 0.98f)
        val defaultA = defaultColorA(preset)
        val defaultB = defaultColorB(preset)
        val colorAHex = params.optString("colorA").trim()
            .ifEmpty { params.optString("shadowColor").trim() }
            .ifEmpty { params.optString("color").trim() }
        val colorBHex = params.optString("colorB").trim()
            .ifEmpty { params.optString("highlightColor").trim() }
        val colorA = if (colorAHex.isNotEmpty()) PiGlEffects.parseRgbHex(colorAHex, "$label.colorA") else defaultA
        val colorB = if (colorBHex.isNotEmpty()) PiGlEffects.parseRgbHex(colorBHex, "$label.colorB") else defaultB
        return ShaderPresetConfig(
            preset = preset,
            blendMode = blend,
            opacity = opacity,
            intensity = intensity,
            speed = speed,
            size = size,
            threshold = threshold,
            colorA = colorA,
            colorB = colorB,
        )
    }

    /**
     * Zero-copy Media3 [GlEffect] running any of the 8 built-in GPU presets blended directly over
     * video frames using any of the 8 Photoshop/Porter-Duff blend modes (works on ALL API 28+ devices!).
     */
    class BlendPresetGlEffect(
        val config: ShaderPresetConfig,
    ) : GlEffect {

        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
            config.opacity <= 0.0005f || config.intensity <= 0.0005f

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : BaseGlShaderProgram(useHdr, 2) {
                private val glProgram = GlProgram(VERTEX_SHADER_ES100, BLEND_PRESET_FRAGMENT)
                private var w = 1
                private var h = 1

                init {
                    glProgram.setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    w = inputWidth.coerceAtLeast(1)
                    h = inputHeight.coerceAtLeast(1)
                    return Size(w, h)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatsUniform("uResolution", floatArrayOf(w.toFloat(), h.toFloat()))
                    glProgram.setFloatUniform("uTime", presentationTimeUs / 1_000_000f)
                    glProgram.setFloatUniform("uPreset", config.preset.id.toFloat())
                    glProgram.setFloatUniform("uBlendMode", config.blendMode.id.toFloat())
                    glProgram.setFloatUniform("uOpacity", config.opacity)
                    glProgram.setFloatUniform("uIntensity", config.intensity)
                    glProgram.setFloatUniform("uSpeed", config.speed)
                    glProgram.setFloatUniform("uSize", config.size)
                    glProgram.setFloatUniform("uThreshold", config.threshold)
                    glProgram.setFloatsUniform("uColorA", config.colorA)
                    glProgram.setFloatsUniform("uColorB", config.colorB)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                }

                override fun release() {
                    super.release()
                    runCatching { glProgram.delete() }
                }
            }
    }

    /**
     * Generates a clean standalone Android 13+ AGSL shader for any [ShaderPresetConfig] so
     * `shader_render(preset="light_leak"|"bokeh"|"grain"|...)` works out of the box without manual AGSL.
     */
    fun buildStandaloneAgslForPreset(cfg: ShaderPresetConfig, hasInputImage: Boolean): String {
        val ca = "${cfg.colorA[0]}, ${cfg.colorA[1]}, ${cfg.colorA[2]}"
        val cb = "${cfg.colorB[0]}, ${cfg.colorB[1]}, ${cfg.colorB[2]}"
        val baseSample = if (hasInputImage) {
            // GpuRenderEngine binds `uInput` with `fitMode="cover"` localMatrix mapping canvas coords [0..uResolution]
            // onto the fitted image, so sample using canvas coordinates (`uv * uResolution`), never raw `uInputSize`!
            """
            uniform shader uInput;
            uniform float2 uInputSize;
            float3 sampleBase(float2 uv) {
                return uInput.eval(clamp(uv, float2(0.0), float2(1.0)) * uResolution).rgb;
            }
            """.trimIndent()
        } else {
            """
            float3 sampleBase(float2 uv) {
                return float3(0.0);
            }
            """.trimIndent()
        }
        val blendFn = """
            float3 applyBlend(float3 base, float3 top, int mode) {
                if (mode == 1) return 1.0 - (1.0 - base) * (1.0 - top);
                if (mode == 2) return base * top;
                if (mode == 3) {
                    float3 lo = 2.0 * base * top;
                    float3 hi = 1.0 - 2.0 * (1.0 - base) * (1.0 - top);
                    return float3(base.r < 0.5 ? lo.r : hi.r, base.g < 0.5 ? lo.g : hi.g, base.b < 0.5 ? lo.b : hi.b);
                }
                if (mode == 4) return min(base + top, float3(1.0));
                if (mode == 5) return (1.0 - 2.0 * top) * base * base + 2.0 * top * base;
                if (mode == 6) return max(base, top);
                if (mode == 7) return min(base, top);
                return top;
            }
        """.trimIndent()
        val effectBody = when (cfg.preset) {
            ShaderPreset.GRAIN -> """
                float2 gc = floor(fragCoord / max(${cfg.size}, 0.5));
                float n = fract(sin(dot(gc + fract(uTime * 17.31) * 900.0, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
                float3 top = clamp(base + float3(n) * ${cfg.intensity} * 0.35, 0.0, 1.0);
            """.trimIndent()
            ShaderPreset.LIGHT_LEAK -> """
                float t = uTime * ${cfg.speed};
                float2 p1 = float2(0.18 + 0.14 * sin(t * 0.7), 0.25 + 0.20 * cos(t * 0.5));
                float2 p2 = float2(0.84 + 0.12 * cos(t * 0.6), 0.72 + 0.18 * sin(t * 0.8));
                float g1 = exp(-dot(uv - p1, uv - p1) * (3.2 / max(${cfg.size}, 0.2)));
                float g2 = exp(-dot(uv - p2, uv - p2) * (2.6 / max(${cfg.size}, 0.2)));
                float streak = exp(-abs(uv.x - (0.5 + 0.35 * sin(t * 0.45))) * 5.0) * 0.45;
                float3 top = (float3($ca) * (g1 + streak) + float3($cb) * g2) * ${cfg.intensity};
            """.trimIndent()
            ShaderPreset.VIGNETTE -> """
                float aspect = uResolution.x / max(uResolution.y, 1.0);
                float d = length((uv - 0.5) * float2(aspect, 1.0));
                float v = 1.0 - smoothstep(0.32 * ${cfg.size}, 0.78 * ${cfg.size}, d);
                float3 top = mix(float3($ca), float3(1.0), mix(1.0 - clamp(${cfg.intensity}, 0.0, 1.0), 1.0, v));
            """.trimIndent()
            ShaderPreset.BOKEH -> """
                float aspect = uResolution.x / max(uResolution.y, 1.0);
                float t = uTime * ${cfg.speed};
                float3 acc = float3(0.0);
                for (int i = 0; i < 12; i++) {
                    float fi = float(i);
                    float seed = fi * 1.73 + 0.37;
                    float2 center = float2(
                        fract(sin(seed * 12.9898) * 43758.5453 + t * (0.018 + 0.008 * mod(fi, 3.0))),
                        fract(cos(seed * 78.233) * 23421.631 - t * (0.025 + 0.010 * mod(fi, 4.0)))
                    );
                    float rad = (0.045 + 0.055 * fract(sin(seed * 91.7) * 9182.3)) * ${cfg.size};
                    float dist = length((uv - center) * float2(aspect, 1.0));
                    float disc = 1.0 - smoothstep(rad * 0.58, rad, dist);
                    float ring = (1.0 - smoothstep(rad * 0.72, rad * 0.96, dist)) * smoothstep(rad * 0.48, rad * 0.72, dist);
                    float3 orbCol = mix(float3($ca), float3($cb), fract(fi * 0.37));
                    acc += orbCol * (disc * 0.45 + ring * 0.55) * 0.55;
                }
                float3 top = clamp(acc * ${cfg.intensity}, 0.0, 1.0);
            """.trimIndent()
            ShaderPreset.FILM_HALATION, ShaderPreset.BLOOM -> {
                val radiusMul = if (cfg.preset == ShaderPreset.FILM_HALATION) "5.0" else "6.0"
                val tintExpr = if (cfg.preset == ShaderPreset.FILM_HALATION) "float3(1.0, 0.30, 0.12)" else "float3(1.0, 0.97, 0.92)"
                val gainMul = if (cfg.preset == ShaderPreset.FILM_HALATION) "1.8" else "1.6"
                """
                float2 px = ($radiusMul * ${cfg.size}) / max(uResolution, float2(1.0));
                float3 halo = float3(0.0);
                for (int i = 0; i < 8; i++) {
                    float ang = float(i) * 0.785398;
                    float2 off = float2(cos(ang), sin(ang)) * px;
                    float3 s1 = sampleBase(uv + off);
                    float3 s2 = sampleBase(uv + off * 2.2);
                    float l1 = dot(s1, float3(0.2126, 0.7152, 0.0722));
                    float l2 = dot(s2, float3(0.2126, 0.7152, 0.0722));
                    halo += s1 * smoothstep(${cfg.threshold}, 1.0, l1) * 0.085;
                    halo += s2 * smoothstep(${cfg.threshold}, 1.0, l2) * 0.040;
                }
                float3 top = clamp(halo * $tintExpr * ${cfg.intensity} * $gainMul, 0.0, 1.0);
                """.trimIndent()
            }
            ShaderPreset.CHROMATIC_ABERRATION -> """
                float2 caDir = (uv - 0.5) * (${cfg.intensity} * 0.016 * ${cfg.size});
                float rCh = sampleBase(uv + caDir).r;
                float gCh = base.g;
                float bCh = sampleBase(uv - caDir).b;
                float3 top = float3(rCh, gCh, bCh);
            """.trimIndent()
            ShaderPreset.DUOTONE -> """
                float luma = dot(base, float3(0.2126, 0.7152, 0.0722));
                float3 top = mix(float3($ca), float3($cb), clamp(luma, 0.0, 1.0));
            """.trimIndent()
        }
        return """
            uniform float2 uResolution;
            uniform float uTime;
            $baseSample
            $blendFn
            half4 main(float2 fragCoord) {
                float2 uv = fragCoord / max(uResolution, float2(1.0));
                float3 base = sampleBase(uv);
                $effectBody
                float3 blended = ${if (hasInputImage) "mix(base, applyBlend(base, top, ${cfg.blendMode.id}), ${cfg.opacity})" else "clamp(top * ${cfg.opacity}, 0.0, 1.0)"};
                return half4(half3(clamp(blended, 0.0, 1.0)), 1.0);
            }
        """.trimIndent()
    }

    private const val VERTEX_SHADER_ES100 = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    private const val BLEND_PRESET_FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform float uTime;
uniform float uPreset;
uniform float uBlendMode;
uniform float uOpacity;
uniform float uIntensity;
uniform float uSpeed;
uniform float uSize;
uniform float uThreshold;
uniform vec3 uColorA;
uniform vec3 uColorB;
varying vec2 vTexSamplingCoord;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 applyBlend(vec3 base, vec3 top, float mode) {
    if (mode < 0.5) return top;
    if (mode < 1.5) return 1.0 - (1.0 - base) * (1.0 - top);
    if (mode < 2.5) return base * top;
    if (mode < 3.5) {
        vec3 lo = 2.0 * base * top;
        vec3 hi = 1.0 - 2.0 * (1.0 - base) * (1.0 - top);
        return vec3(base.r < 0.5 ? lo.r : hi.r, base.g < 0.5 ? lo.g : hi.g, base.b < 0.5 ? lo.b : hi.b);
    }
    if (mode < 4.5) return min(base + top, vec3(1.0));
    if (mode < 5.5) return (1.0 - 2.0 * top) * base * base + 2.0 * top * base;
    if (mode < 6.5) return max(base, top);
    return min(base, top);
}

vec3 sampleHighlightHalo(vec2 uv, vec2 px, float thresh) {
    vec3 acc = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        float ang = float(i) * 0.785398;
        vec2 off = vec2(cos(ang), sin(ang)) * px;
        vec3 s1 = texture2D(uTexSampler, clamp(uv + off, 0.0, 1.0)).rgb;
        vec3 s2 = texture2D(uTexSampler, clamp(uv + off * 2.2, 0.0, 1.0)).rgb;
        float l1 = dot(s1, vec3(0.2126, 0.7152, 0.0722));
        float l2 = dot(s2, vec3(0.2126, 0.7152, 0.0722));
        acc += s1 * smoothstep(thresh, 1.0, l1) * 0.085;
        acc += s2 * smoothstep(thresh, 1.0, l2) * 0.040;
    }
    return acc;
}

void main() {
    vec2 uv = vTexSamplingCoord;
    vec4 baseSample = texture2D(uTexSampler, uv);
    vec3 base = baseSample.rgb;
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    float t = uTime * uSpeed;
    vec3 fx = base;

    if (uPreset < 0.5) {
        // 0: grain
        vec2 gc = floor(gl_FragCoord.xy / max(uSize, 0.5));
        float n = hash12(gc + fract(uTime * 17.31) * 1000.0) - 0.5;
        fx = clamp(base + vec3(n) * uIntensity * 0.28, 0.0, 1.0);
    } else if (uPreset < 1.5) {
        // 1: light_leak
        vec2 p1 = vec2(0.16 + 0.16 * sin(t * 0.68), 0.24 + 0.20 * cos(t * 0.52));
        vec2 p2 = vec2(0.84 + 0.14 * cos(t * 0.57), 0.74 + 0.18 * sin(t * 0.77));
        float g1 = exp(-dot(uv - p1, uv - p1) * (3.2 / max(uSize, 0.2)));
        float g2 = exp(-dot(uv - p2, uv - p2) * (2.6 / max(uSize, 0.2)));
        float streak = exp(-abs(uv.x - (0.5 + 0.36 * sin(t * 0.42))) * 5.0) * 0.42;
        fx = clamp((uColorA * (g1 + streak) + uColorB * g2) * uIntensity, 0.0, 1.0);
    } else if (uPreset < 2.5) {
        // 2: vignette
        float d = length((uv - 0.5) * vec2(aspect, 1.0));
        float v = 1.0 - smoothstep(0.30 * uSize, 0.78 * uSize, d);
        fx = mix(uColorA, vec3(1.0), mix(1.0 - clamp(uIntensity, 0.0, 1.0), 1.0, v));
    } else if (uPreset < 3.5) {
        // 3: bokeh
        vec3 acc = vec3(0.0);
        for (int i = 0; i < 10; i++) {
            float fi = float(i);
            float seed = fi * 1.73 + 0.37;
            vec2 center = vec2(
                fract(sin(seed * 12.9898) * 43758.5453 + t * (0.016 + 0.007 * mod(fi, 3.0))),
                fract(cos(seed * 78.233) * 23421.631 - t * (0.022 + 0.009 * mod(fi, 4.0)))
            );
            float rad = (0.042 + 0.052 * fract(sin(seed * 91.7) * 9182.3)) * uSize;
            float dist = length((uv - center) * vec2(aspect, 1.0));
            float disc = 1.0 - smoothstep(rad * 0.58, rad, dist);
            float ring = (1.0 - smoothstep(rad * 0.72, rad * 0.96, dist)) * smoothstep(rad * 0.48, rad * 0.72, dist);
            vec3 orbCol = mix(uColorA, uColorB, fract(fi * 0.37));
            acc += orbCol * (disc * 0.45 + ring * 0.55) * 0.55;
        }
        fx = clamp(acc * uIntensity, 0.0, 1.0);
    } else if (uPreset < 4.5) {
        // 4: film_halation
        vec2 px = (5.0 * uSize) / max(uResolution, vec2(1.0));
        vec3 halo = sampleHighlightHalo(uv, px, uThreshold);
        fx = clamp(halo * vec3(1.0, 0.30, 0.12) * uIntensity * 1.8, 0.0, 1.0);
    } else if (uPreset < 5.5) {
        // 5: bloom
        vec2 px = (6.0 * uSize) / max(uResolution, vec2(1.0));
        vec3 halo = sampleHighlightHalo(uv, px, uThreshold);
        fx = clamp(halo * uIntensity * 1.6, 0.0, 1.0);
    } else if (uPreset < 6.5) {
        // 6: chromatic_aberration
        vec2 dir = (uv - 0.5) * uIntensity * 0.016 * uSize;
        float r = texture2D(uTexSampler, clamp(uv + dir, 0.0, 1.0)).r;
        float g = base.g;
        float b = texture2D(uTexSampler, clamp(uv - dir, 0.0, 1.0)).b;
        fx = vec3(r, g, b);
    } else {
        // 7: duotone
        float luma = dot(base, vec3(0.2126, 0.7152, 0.0722));
        fx = mix(uColorA, uColorB, clamp(luma, 0.0, 1.0));
    }

    vec3 outRgb = mix(base, applyBlend(base, fx, uBlendMode), clamp(uOpacity, 0.0, 1.0));
    gl_FragColor = vec4(clamp(outRgb, 0.0, 1.0), baseSample.a);
}
"""
}
