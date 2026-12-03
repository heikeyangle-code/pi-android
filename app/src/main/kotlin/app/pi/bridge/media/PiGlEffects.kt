package app.pi.bridge.media

import android.content.Context
import android.graphics.Color
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * Official Media3 `GlEffect` / `BaseGlShaderProgram` GPU shader suite:
 *  - [ChromaKeyGlEffect]: YCbCr perceptual green/blue/custom chroma key + spill suppression
 *  - [LumaKeyGlEffect]: black/white-screen luma-to-alpha (for glow/particle/flare overlays)
 *  - [ShapeMaskGlEffect]: anti-aliased SDF masks (rounded_rect, circle, ellipse, linear/radial gradient)
 *  - [CinemaColorGradeGlEffect]: unified single-pass grading (temp/tint, exposure, highlights/shadows,
 *    DaVinci 3-way lift/gamma/gain, vibrance, Narkowicz ACES Filmic, vignette, unsharp sharpen,
 *    film grain, chromatic aberration, warm halation)
 *  - [TransitionMaskGlEffect]: clip-boundary GPU transitions (wipe, iris, blur_dissolve, fade_black/white, custom GLSL)
 */
@OptIn(UnstableApi::class)
object PiGlEffects {

    private const val VERTEX_SHADER_ES100 = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    private const val VERTEX_SHADER_ES300 = """#version 300 es
in vec4 aFramePosition;
out vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    private fun vertexFor(fragment: String): String =
        if (fragment.trimStart().startsWith("#version 300 es")) VERTEX_SHADER_ES300 else VERTEX_SHADER_ES100

    private abstract class QuadGlShaderProgram(
        useHighPrecisionColorComponents: Boolean,
        fragmentShader: String,
    ) : BaseGlShaderProgram(useHighPrecisionColorComponents, 1) {

        protected val glProgram: GlProgram
        protected var curWidth = 1
        protected var curHeight = 1

        init {
            try {
                glProgram = GlProgram(vertexFor(fragmentShader), fragmentShader)
                glProgram.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            } catch (err: Exception) {
                throw VideoFrameProcessingException("GLSL 着色器编译失败：${err.message}", err)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            curWidth = inputWidth.coerceAtLeast(1)
            curHeight = inputHeight.coerceAtLeast(1)
            return Size(curWidth, curHeight)
        }

        protected abstract fun bindUniforms(presentationTimeUs: Long)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                if (glProgram.getUniformLocation("uResolution") >= 0) {
                    glProgram.setFloatsUniform("uResolution", floatArrayOf(curWidth.toFloat(), curHeight.toFloat()))
                }
                if (glProgram.getUniformLocation("uTime") >= 0) {
                    glProgram.setFloatUniform("uTime", presentationTimeUs / 1_000_000f)
                }
                bindUniforms(presentationTimeUs)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (err: Exception) {
                throw VideoFrameProcessingException("GLSL 渲染失败：${err.message}", err)
            }
        }

        override fun release() {
            super.release()
            runCatching { glProgram.delete() }
        }
    }

    // -------------------------------------------------------- Chroma Key ----

    data class ChromaKeyConfig(
        val keyR: Float = 0f,
        val keyG: Float = 1f,
        val keyB: Float = 0f,
        val similarity: Float = 0.34f,
        val smoothness: Float = 0.12f,
        val spill: Float = 0.55f,
    )

    class ChromaKeyGlEffect(private val cfg: ChromaKeyConfig) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : QuadGlShaderProgram(useHdr, FRAGMENT) {
                override fun bindUniforms(presentationTimeUs: Long) {
                    glProgram.setFloatsUniform("uKeyColor", floatArrayOf(cfg.keyR, cfg.keyG, cfg.keyB))
                    glProgram.setFloatUniform("uSimilarity", cfg.similarity)
                    glProgram.setFloatUniform("uSmoothness", cfg.smoothness)
                    glProgram.setFloatUniform("uSpill", cfg.spill)
                }
            }

        companion object {
            // Standard YCbCr perceptual chroma distance + smoothstep matte + spill neutralization
            internal const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec3 uKeyColor;
uniform float uSimilarity;
uniform float uSmoothness;
uniform float uSpill;
varying vec2 vTexSamplingCoord;

vec2 rgbToCbCr(vec3 c) {
    float cb = -0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
    float cr =  0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
    return vec2(cb, cr);
}

void main() {
    vec4 tex = texture2D(uTexSampler, vTexSamplingCoord);
    vec2 keyUV = rgbToCbCr(uKeyColor);
    vec2 pixUV = rgbToCbCr(tex.rgb);
    float dist = distance(pixUV, keyUV);
    float baseAlpha = smoothstep(uSimilarity, uSimilarity + max(uSmoothness, 0.005), dist);

    // Spill suppression along key hue axis
    float spillVal = 1.0 - smoothstep(uSimilarity, uSimilarity + max(uSmoothness, 0.01) * 2.5, dist);
    float luma = dot(tex.rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 despilled = mix(tex.rgb, vec3(luma), spillVal * uSpill);
    gl_FragColor = vec4(despilled, tex.a * baseAlpha);
}
"""
        }
    }

    // ---------------------------------------------------------- Luma Key ----

    data class LumaKeyConfig(
        val threshold: Float = 0.08f,
        val smoothness: Float = 0.16f,
        val invert: Boolean = false,
    )

    class LumaKeyGlEffect(private val cfg: LumaKeyConfig) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : QuadGlShaderProgram(useHdr, FRAGMENT) {
                override fun bindUniforms(presentationTimeUs: Long) {
                    glProgram.setFloatUniform("uThreshold", cfg.threshold)
                    glProgram.setFloatUniform("uSmoothness", cfg.smoothness)
                    glProgram.setFloatUniform("uInvert", if (cfg.invert) 1f else 0f)
                }
            }

        companion object {
            internal const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform float uThreshold;
uniform float uSmoothness;
uniform float uInvert;
varying vec2 vTexSamplingCoord;

void main() {
    vec4 tex = texture2D(uTexSampler, vTexSamplingCoord);
    float luma = max(tex.r, max(tex.g, tex.b));
    float alpha = smoothstep(uThreshold, uThreshold + max(uSmoothness, 0.005), luma);
    if (uInvert > 0.5) alpha = 1.0 - alpha;
    // Unpremultiply dark halo only for black-screen keying (uInvert < 0.5); white-screen keying preserves foreground RGB
    vec3 rgb = (uInvert < 0.5 && alpha > 0.02) ? clamp(tex.rgb / max(alpha, 0.25), 0.0, 1.0) : tex.rgb;
    gl_FragColor = vec4(rgb, tex.a * alpha);
}
"""
        }
    }

    // -------------------------------------------------------- Shape Mask ----

    enum class MaskShape(val id: Int) {
        ROUNDED_RECT(0),
        CIRCLE(1),
        ELLIPSE(2),
        LINEAR_GRADIENT(3),
        RADIAL_GRADIENT(4),
    }

    data class ShapeMaskConfig(
        val shape: MaskShape = MaskShape.ROUNDED_RECT,
        val cornerRadius: Float = 0.08f,
        val feather: Float = 0.015f,
        val inset: Float = 0.0f,
        val angleDeg: Float = 0.0f,
        val invert: Boolean = false,
    )

    class ShapeMaskGlEffect(private val cfg: ShapeMaskConfig) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : QuadGlShaderProgram(useHdr, FRAGMENT) {
                override fun bindUniforms(presentationTimeUs: Long) {
                    glProgram.setFloatUniform("uShape", cfg.shape.id.toFloat())
                    glProgram.setFloatUniform("uCorner", cfg.cornerRadius)
                    glProgram.setFloatUniform("uFeather", cfg.feather)
                    glProgram.setFloatUniform("uInset", cfg.inset)
                    glProgram.setFloatUniform("uAngleRad", (cfg.angleDeg * Math.PI / 180.0).toFloat())
                    glProgram.setFloatUniform("uInvert", if (cfg.invert) 1f else 0f)
                }
            }

        companion object {
            // Exact Inigo Quilez signed distance fields for crisp anti-aliased masks
            internal const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform float uShape;
uniform float uCorner;
uniform float uFeather;
uniform float uInset;
uniform float uAngleRad;
uniform float uInvert;
varying vec2 vTexSamplingCoord;

float sdRoundBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

void main() {
    vec4 tex = texture2D(uTexSampler, vTexSamplingCoord);
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    vec2 p = (vTexSamplingCoord - 0.5) * vec2(aspect, 1.0);
    vec2 halfExt = vec2(aspect * 0.5, 0.5) - vec2(uInset);
    float f = max(uFeather, 0.002);
    float mask = 1.0;

    if (uShape < 0.5) {
        // rounded_rect
        float r = min(uCorner, min(halfExt.x, halfExt.y));
        float d = sdRoundBox(p, halfExt, r);
        mask = 1.0 - smoothstep(-f, f, d);
    } else if (uShape < 1.5) {
        // circle
        float rad = min(halfExt.x, halfExt.y);
        float d = length(p) - rad;
        mask = 1.0 - smoothstep(-f, f, d);
    } else if (uShape < 2.5) {
        // ellipse
        vec2 np = p / max(halfExt, vec2(0.001));
        float d = (length(np) - 1.0) * min(halfExt.x, halfExt.y);
        mask = 1.0 - smoothstep(-f, f, d);
    } else if (uShape < 3.5) {
        // linear_gradient
        vec2 dir = vec2(cos(uAngleRad), sin(uAngleRad));
        float proj = dot(vTexSamplingCoord - 0.5, dir) + 0.5;
        mask = smoothstep(uInset, clamp(1.0 - uInset, uInset + 0.01, 1.0), proj);
    } else {
        // radial_gradient
        float rad = min(halfExt.x, halfExt.y);
        float normDist = length(p) / max(rad, 0.001);
        mask = 1.0 - smoothstep(clamp(1.0 - max(uFeather * 4.0, 0.05), 0.0, 0.99), 1.0, normDist);
    }

    if (uInvert > 0.5) mask = 1.0 - mask;
    gl_FragColor = vec4(tex.rgb, tex.a * clamp(mask, 0.0, 1.0));
}
"""
        }
    }

    // -------------------------------------------- Cinema Color Grading Suite ----

    data class CinemaColorGradeConfig(
        val temperature: Float = 0f,
        val tint: Float = 0f,
        val exposure: Float = 0f,
        val highlights: Float = 0f,
        val shadows: Float = 0f,
        val vibrance: Float = 0f,
        val lift: FloatArray = floatArrayOf(0f, 0f, 0f),
        val gamma: FloatArray = floatArrayOf(1f, 1f, 1f),
        val gain: FloatArray = floatArrayOf(1f, 1f, 1f),
        val acesFilmic: Boolean = false,
        val vignetteStrength: Float = 0f,
        val vignetteRadius: Float = 0.72f,
        val vignetteSoftness: Float = 0.42f,
        val sharpen: Float = 0f,
        val grainStrength: Float = 0f,
        val grainSize: Float = 1.0f,
        val chromaticAberration: Float = 0f,
        val halation: Float = 0f,
    ) {
        fun isNoOp(): Boolean =
            abs(temperature) < 1e-4f && abs(tint) < 1e-4f && abs(exposure) < 1e-4f &&
                abs(highlights) < 1e-4f && abs(shadows) < 1e-4f && abs(vibrance) < 1e-4f &&
                lift.all { abs(it) < 1e-4f } && gamma.all { abs(it - 1f) < 1e-4f } &&
                gain.all { abs(it - 1f) < 1e-4f } && !acesFilmic &&
                vignetteStrength < 1e-4f && sharpen < 1e-4f && grainStrength < 1e-4f &&
                chromaticAberration < 1e-4f && halation < 1e-4f
    }

    class CinemaColorGradeGlEffect(private val cfg: CinemaColorGradeConfig) : GlEffect {
        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = cfg.isNoOp()

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            object : QuadGlShaderProgram(useHdr, FRAGMENT) {
                override fun bindUniforms(presentationTimeUs: Long) {
                    glProgram.setFloatsUniform("uTempTintExp", floatArrayOf(cfg.temperature, cfg.tint, cfg.exposure))
                    glProgram.setFloatsUniform("uHiShadVib", floatArrayOf(cfg.highlights, cfg.shadows, cfg.vibrance))
                    glProgram.setFloatsUniform("uLift", cfg.lift)
                    glProgram.setFloatsUniform("uGamma", cfg.gamma)
                    glProgram.setFloatsUniform("uGain", cfg.gain)
                    glProgram.setFloatUniform("uAces", if (cfg.acesFilmic) 1f else 0f)
                    glProgram.setFloatsUniform("uVignette", floatArrayOf(cfg.vignetteStrength, cfg.vignetteRadius, cfg.vignetteSoftness))
                    glProgram.setFloatsUniform("uDetailFx", floatArrayOf(cfg.sharpen, cfg.grainStrength, cfg.grainSize, cfg.chromaticAberration))
                    glProgram.setFloatUniform("uHalation", cfg.halation)
                }
            }

        companion object {
            /**
             * Single-pass Cinema Color Grading shader combining:
             *  - Chromatic aberration & 3x3 unsharp mask
             *  - White balance (temp/tint) & photographic exposure (2^EV)
             *  - DaVinci-style 3-way Lift / Gamma / Gain
             *  - Highlights / Shadows recovery & perceptual Vibrance
             *  - Krzysztof Narkowicz ACES Filmic tone mapping
             *  - Warm film Halation bloom, Vignette & animated Film Grain
             */
            internal const val FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform float uTime;
uniform vec3 uTempTintExp;
uniform vec3 uHiShadVib;
uniform vec3 uLift;
uniform vec3 uGamma;
uniform vec3 uGain;
uniform float uAces;
uniform vec3 uVignette;
uniform vec4 uDetailFx;
uniform float uHalation;
varying vec2 vTexSamplingCoord;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 srgbToLinear(vec3 c) {
    // Clamp base >= 1e-5 before pow() to avoid GLSL ES 1.00 §8.2 pow(0.0, y) undefined NaN on strict mobile GPUs
    vec3 safe = max(c, vec3(0.00001));
    return pow(safe, vec3(2.2)) * step(vec3(0.00001), c);
}

vec3 linearToSrgb(vec3 c) {
    vec3 safe = max(c, vec3(0.00001));
    return pow(safe, vec3(1.0 / 2.2)) * step(vec3(0.00001), c);
}

vec3 acesFilm(vec3 x) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}

void main() {
    vec2 uv = vTexSamplingCoord;
    vec2 px = 1.0 / max(uResolution, vec2(1.0));
    vec4 baseSample = texture2D(uTexSampler, uv);
    vec3 col = baseSample.rgb;

    // 1. Optional radial chromatic aberration
    float ca = uDetailFx.w;
    if (ca > 0.0005) {
        vec2 delta = (uv - 0.5) * ca * 0.018;
        col.r = texture2D(uTexSampler, clamp(uv + delta, 0.0, 1.0)).r;
        col.b = texture2D(uTexSampler, clamp(uv - delta, 0.0, 1.0)).b;
    }

    // 2. Optional 3x3 unsharp mask sharpen
    float sharp = uDetailFx.x;
    if (sharp > 0.0005) {
        vec3 blur = (
            texture2D(uTexSampler, uv + vec2(-px.x, 0.0)).rgb +
            texture2D(uTexSampler, uv + vec2( px.x, 0.0)).rgb +
            texture2D(uTexSampler, uv + vec2(0.0, -px.y)).rgb +
            texture2D(uTexSampler, uv + vec2(0.0,  px.y)).rgb
        ) * 0.25;
        col = clamp(col + (col - blur) * sharp, 0.0, 1.5);
    }

    // 3. Optional warm film halation around clipped highlights
    if (uHalation > 0.0005) {
        vec2 r = px * 4.5;
        vec3 hi = vec3(0.0);
        hi += max(texture2D(uTexSampler, uv + vec2( r.x,  r.y)).rgb - 0.78, 0.0);
        hi += max(texture2D(uTexSampler, uv + vec2(-r.x,  r.y)).rgb - 0.78, 0.0);
        hi += max(texture2D(uTexSampler, uv + vec2( r.x, -r.y)).rgb - 0.78, 0.0);
        hi += max(texture2D(uTexSampler, uv + vec2(-r.x, -r.y)).rgb - 0.78, 0.0);
        float hiLuma = dot(hi * 0.25, vec3(0.2126, 0.7152, 0.0722));
        col += vec3(1.0, 0.32, 0.08) * hiLuma * uHalation * 1.4;
    }

    // 4. Photographic exposure in linear light (2^EV) + White balance (temperature & tint)
    if (abs(uTempTintExp.z) > 0.0005) {
        col = linearToSrgb(srgbToLinear(col) * pow(2.0, uTempTintExp.z));
    }
    col.r *= (1.0 + uTempTintExp.x * 0.18 + uTempTintExp.y * 0.08);
    col.g *= (1.0 - uTempTintExp.y * 0.14);
    col.b *= (1.0 - uTempTintExp.x * 0.18 + uTempTintExp.y * 0.08);
    col = max(col, 0.0);

    // 5. DaVinci 3-way Lift / Gamma / Gain
    col = col * uGain + uLift * (1.0 - col);
    col = clamp(col, 0.0, 2.0);
    col = pow(max(col, vec3(0.00001)), 1.0 / max(uGamma, vec3(0.1))) * step(vec3(0.00001), col);

    // 6. Shadows & Highlights recovery
    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float invLuma = clamp(1.0 - luma, 0.0, 1.0);
    float clLuma = clamp(luma, 0.0, 1.0);
    float shadowMask = invLuma * invLuma;
    float highMask = clLuma * clLuma;
    col += col * (uHiShadVib.y * 0.45 * shadowMask + uHiShadVib.x * 0.45 * highMask);

    // 7. Perceptual Vibrance (boosts muted hues without clipping saturated skin tones)
    if (abs(uHiShadVib.z) > 0.0005) {
        float mx = max(col.r, max(col.g, col.b));
        float mn = min(col.r, min(col.g, col.b));
        float sat = mx - mn;
        float vibScale = uHiShadVib.z * (1.0 - sat);
        float gLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = mix(vec3(gLuma), col, 1.0 + vibScale);
    }

    // 8. Optional Narkowicz ACES Filmic tone mapping in physically linear light space
    if (uAces > 0.5) {
        col = linearToSrgb(acesFilm(srgbToLinear(max(col, 0.0))));
    } else {
        col = clamp(col, 0.0, 1.0);
    }

    // 9. Vignette
    if (uVignette.x > 0.0005) {
        float dist = length((uv - 0.5) * vec2(uResolution.x / max(uResolution.y, 1.0), 1.0));
        float vig = smoothstep(uVignette.y, uVignette.y - max(uVignette.z, 0.05), dist);
        col *= mix(1.0 - uVignette.x, 1.0, vig);
    }

    // 10. Animated organic film grain
    if (uDetailFx.y > 0.0005) {
        vec2 grainCoord = floor(gl_FragCoord.xy / max(uDetailFx.z, 0.5));
        float n = hash12(grainCoord + fract(uTime * 17.31) * 1000.0) - 0.5;
        col = clamp(col + vec3(n) * uDetailFx.y * 0.22, 0.0, 1.0);
    }

    gl_FragColor = vec4(clamp(col, 0.0, 1.0), baseSample.a);
}
"""
        }
    }

    // ----------------------------------------- Clip Transition Mask Shader ----

    enum class TransitionShaderKind(val id: Int) {
        WIPE_LEFT(0),
        WIPE_RIGHT(1),
        WIPE_UP(2),
        WIPE_DOWN(3),
        IRIS_IN(4),
        IRIS_OUT(5),
        BLUR_DISSOLVE(6),
        FADE_BLACK(7),
        FADE_WHITE(8),
        CUSTOM_GLSL(9),
    }

    /**
     * Clip-boundary GPU transition shader (scoped by official Media3 `TimestampWrapper` or active
     * window `[startUs..endUs]`). Outputs smooth alpha/dissolve/blur/dip-to-color progress [0..1]
     * driven by [AudioDspMath.evaluateEasing].
     */
    class TransitionMaskGlEffect(
        private val kind: TransitionShaderKind,
        private val startUs: Long,
        private val endUs: Long,
        private val easing: String = "ease_in_out",
        private val feather: Float = 0.08f,
        private val isOutgoing: Boolean = false,
        private val customFragment: String? = null,
    ) : GlEffect {

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val frag = if (kind == TransitionShaderKind.CUSTOM_GLSL && !customFragment.isNullOrBlank()) {
                customFragment
            } else {
                BUILTIN_FRAGMENT
            }
            return object : QuadGlShaderProgram(useHdr, frag) {
                override fun bindUniforms(presentationTimeUs: Long) {
                    val span = (endUs - startUs).coerceAtLeast(1L).toDouble()
                    val raw = ((presentationTimeUs - startUs).toDouble() / span).coerceIn(0.0, 1.0)
                    val eased = AudioDspMath.evaluateEasing(raw, easing).toFloat().coerceIn(0f, 1f)
                    if (glProgram.getUniformLocation("uProgress") >= 0) {
                        glProgram.setFloatUniform("uProgress", eased)
                    }
                    if (glProgram.getUniformLocation("uKind") >= 0) {
                        glProgram.setFloatUniform("uKind", kind.id.toFloat())
                    }
                    if (glProgram.getUniformLocation("uFeather") >= 0) {
                        glProgram.setFloatUniform("uFeather", feather.coerceIn(0.005f, 0.5f))
                    }
                    if (glProgram.getUniformLocation("uOutgoing") >= 0) {
                        glProgram.setFloatUniform("uOutgoing", if (isOutgoing) 1f else 0f)
                    }
                }
            }
        }

        companion object {
            internal const val BUILTIN_FRAGMENT = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform float uProgress;
uniform float uKind;
uniform float uFeather;
uniform float uOutgoing;
varying vec2 vTexSamplingCoord;

void main() {
    vec2 uv = vTexSamplingCoord;
    vec4 tex = texture2D(uTexSampler, uv);
    float p = clamp(uProgress, 0.0, 1.0);
    float f = max(uFeather, 0.005);

    if (uKind < 0.5) {
        // wipe_left (reveal right -> left)
        float edge = mix(1.0 + f, -f, p);
        float a = smoothstep(edge - f, edge + f, uv.x);
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 1.5) {
        // wipe_right (reveal left -> right)
        float edge = mix(-f, 1.0 + f, p);
        float a = 1.0 - smoothstep(edge - f, edge + f, uv.x);
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 2.5) {
        // wipe_up (reveal bottom -> top)
        float edge = mix(-f, 1.0 + f, p);
        float a = 1.0 - smoothstep(edge - f, edge + f, uv.y);
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 3.5) {
        // wipe_down (reveal top -> bottom)
        float edge = mix(1.0 + f, -f, p);
        float a = smoothstep(edge - f, edge + f, uv.y);
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 4.5) {
        // iris_in (expanding circle from center)
        float aspect = uResolution.x / max(uResolution.y, 1.0);
        vec2 c = (uv - 0.5) * vec2(aspect, 1.0);
        float maxRad = length(vec2(aspect * 0.5, 0.5)) + f;
        float rad = mix(-f, maxRad, p);
        float a = 1.0 - smoothstep(rad - f, rad + f, length(c));
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 5.5) {
        // iris_out (incoming fills from edges inward)
        float aspect = uResolution.x / max(uResolution.y, 1.0);
        vec2 c = (uv - 0.5) * vec2(aspect, 1.0);
        float maxRad = length(vec2(aspect * 0.5, 0.5)) + f;
        float rad = mix(maxRad, -f, p);
        float a = smoothstep(rad - f, rad + f, length(c));
        if (uOutgoing > 0.5) a = 1.0 - a;
        gl_FragColor = vec4(tex.rgb, tex.a * a);
    } else if (uKind < 6.5) {
        // blur_dissolve (9-tap directional blur peaking at p=0.5; compositor blends top lane cleanly without dark dip)
        float blurAmt = sin(p * 3.14159265) * 14.0;
        vec2 px = (blurAmt / max(uResolution, vec2(1.0)));
        vec3 acc = tex.rgb * 0.28;
        acc += texture2D(uTexSampler, clamp(uv + vec2( px.x,  0.0), 0.0, 1.0)).rgb * 0.12;
        acc += texture2D(uTexSampler, clamp(uv + vec2(-px.x,  0.0), 0.0, 1.0)).rgb * 0.12;
        acc += texture2D(uTexSampler, clamp(uv + vec2( 0.0,  px.y), 0.0, 1.0)).rgb * 0.12;
        acc += texture2D(uTexSampler, clamp(uv + vec2( 0.0, -px.y), 0.0, 1.0)).rgb * 0.12;
        acc += texture2D(uTexSampler, clamp(uv + vec2( px.x,  px.y), 0.0, 1.0)).rgb * 0.06;
        acc += texture2D(uTexSampler, clamp(uv + vec2(-px.x,  px.y), 0.0, 1.0)).rgb * 0.06;
        acc += texture2D(uTexSampler, clamp(uv + vec2( px.x, -px.y), 0.0, 1.0)).rgb * 0.06;
        acc += texture2D(uTexSampler, clamp(uv + vec2(-px.x, -px.y), 0.0, 1.0)).rgb * 0.06;
        gl_FragColor = vec4(acc, tex.a);
    } else if (uKind < 7.5) {
        // fade_black (Z-order-invariant dip through black: outgoing [0..0.5), incoming [0.5..1])
        vec3 target = vec3(0.0);
        if (uOutgoing > 0.5) {
            float alpha = p < 0.5 ? 1.0 : 0.0;
            float k = clamp(p * 2.0, 0.0, 1.0);
            gl_FragColor = vec4(mix(tex.rgb, target, k), tex.a * alpha);
        } else {
            float alpha = p < 0.5 ? 0.0 : 1.0;
            float k = clamp((p - 0.5) * 2.0, 0.0, 1.0);
            gl_FragColor = vec4(mix(target, tex.rgb, k), tex.a * alpha);
        }
    } else {
        // fade_white (Z-order-invariant dip through white: outgoing [0..0.5), incoming [0.5..1])
        vec3 target = vec3(1.0);
        if (uOutgoing > 0.5) {
            float alpha = p < 0.5 ? 1.0 : 0.0;
            float k = clamp(p * 2.0, 0.0, 1.0);
            gl_FragColor = vec4(mix(tex.rgb, target, k), tex.a * alpha);
        } else {
            float alpha = p < 0.5 ? 0.0 : 1.0;
            float k = clamp((p - 0.5) * 2.0, 0.0, 1.0);
            gl_FragColor = vec4(mix(target, tex.rgb, k), tex.a * alpha);
        }
    }
}
"""
        }
    }

    // --------------------------------------------------------- JSON Parsers ----

    fun parseChromaKey(raw: Any?, label: String): ChromaKeyGlEffect? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is Boolean) return if (raw) ChromaKeyGlEffect(ChromaKeyConfig()) else null
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是布尔值或对象 {color, similarity, smoothness, spill}。"))
        val colorHex = obj.optString("color", "#00FF00").trim()
        val parsed = parseRgbHex(colorHex, "$label.color")
        val sim = obj.optDouble("similarity", 0.34).toFloat().coerceIn(0.01f, 0.95f)
        val smooth = obj.optDouble("smoothness", 0.12).toFloat().coerceIn(0.005f, 0.8f)
        val spill = obj.optDouble("spill", 0.55).toFloat().coerceIn(0f, 1f)
        return ChromaKeyGlEffect(ChromaKeyConfig(parsed[0], parsed[1], parsed[2], sim, smooth, spill))
    }

    fun parseLumaKey(raw: Any?, label: String): LumaKeyGlEffect? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is Boolean) return if (raw) LumaKeyGlEffect(LumaKeyConfig()) else null
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是布尔值或对象 {threshold, smoothness, invert}。"))
        return LumaKeyGlEffect(
            LumaKeyConfig(
                threshold = obj.optDouble("threshold", 0.08).toFloat().coerceIn(0f, 0.98f),
                smoothness = obj.optDouble("smoothness", 0.16).toFloat().coerceIn(0.005f, 0.95f),
                invert = obj.optBoolean("invert", false),
            ),
        )
    }

    fun parseShapeMask(obj: JSONObject?, label: String): ShapeMaskGlEffect? {
        if (obj == null) return null
        val shapeRaw = obj.optString("shape", "rounded_rect").trim().lowercase(Locale.US)
        val shape = when (shapeRaw) {
            "rounded_rect", "rect", "rounded" -> MaskShape.ROUNDED_RECT
            "circle" -> MaskShape.CIRCLE
            "ellipse", "oval" -> MaskShape.ELLIPSE
            "linear_gradient", "linear" -> MaskShape.LINEAR_GRADIENT
            "radial_gradient", "radial" -> MaskShape.RADIAL_GRADIENT
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label.shape 不支持：'$shapeRaw'（支持 rounded_rect / circle / ellipse / linear_gradient / radial_gradient）。",
                ),
            )
        }
        return ShapeMaskGlEffect(
            ShapeMaskConfig(
                shape = shape,
                cornerRadius = obj.optDouble("cornerRadius", 0.08).toFloat().coerceIn(0f, 0.5f),
                feather = obj.optDouble("feather", 0.015).toFloat().coerceIn(0.001f, 0.45f),
                inset = obj.optDouble("inset", 0.0).toFloat().coerceIn(0f, 0.45f),
                angleDeg = obj.optDouble("angleDeg", 0.0).toFloat(),
                invert = obj.optBoolean("invert", false),
            ),
        )
    }

    fun parseCinemaColorGrade(obj: JSONObject?, label: String): CinemaColorGradeGlEffect? {
        if (obj == null) return null
        val vigObj = obj.optJSONObject("vignette")
        val vigStrength = when {
            vigObj != null -> vigObj.optDouble("strength", 0.35).toFloat()
            obj.has("vignette") && obj.opt("vignette") is Number -> obj.optDouble("vignette", 0.0).toFloat()
            obj.optBoolean("vignette", false) -> 0.35f
            else -> 0f
        }
        val grainObj = obj.optJSONObject("grain")
        val grainStrength = when {
            grainObj != null -> grainObj.optDouble("strength", 0.2).toFloat()
            obj.has("grain") && obj.opt("grain") is Number -> obj.optDouble("grain", 0.0).toFloat()
            obj.optBoolean("grain", false) -> 0.2f
            else -> 0f
        }
        val cfg = CinemaColorGradeConfig(
            temperature = obj.optDouble("temperature", 0.0).toFloat().coerceIn(-1f, 1f),
            tint = obj.optDouble("tint", 0.0).toFloat().coerceIn(-1f, 1f),
            exposure = obj.optDouble("exposure", 0.0).toFloat().coerceIn(-3f, 3f),
            highlights = obj.optDouble("highlights", 0.0).toFloat().coerceIn(-1f, 1f),
            shadows = obj.optDouble("shadows", 0.0).toFloat().coerceIn(-1f, 1f),
            vibrance = obj.optDouble("vibrance", 0.0).toFloat().coerceIn(-1f, 1f),
            lift = parseRgbTriplet(obj.opt("lift"), 0f, -0.5f, 0.5f),
            gamma = parseRgbTriplet(obj.opt("gamma"), 1f, 0.2f, 3.0f),
            gain = parseRgbTriplet(obj.opt("gain"), 1f, 0.2f, 3.0f),
            acesFilmic = obj.optBoolean("acesFilmic", false),
            vignetteStrength = vigStrength.coerceIn(0f, 1f),
            vignetteRadius = vigObj?.optDouble("radius", 0.72)?.toFloat()?.coerceIn(0.2f, 1.4f) ?: 0.72f,
            vignetteSoftness = vigObj?.optDouble("softness", 0.42)?.toFloat()?.coerceIn(0.05f, 1.2f) ?: 0.42f,
            sharpen = obj.optDouble("sharpen", 0.0).toFloat().coerceIn(0f, 3f),
            grainStrength = grainStrength.coerceIn(0f, 1f),
            grainSize = grainObj?.optDouble("size", 1.0)?.toFloat()?.coerceIn(0.5f, 4f) ?: 1.0f,
            chromaticAberration = obj.optDouble("chromaticAberration", 0.0).toFloat().coerceIn(0f, 1f),
            halation = obj.optDouble("halation", 0.0).toFloat().coerceIn(0f, 1f),
        )
        return if (cfg.isNoOp()) null else CinemaColorGradeGlEffect(cfg)
    }

    private fun parseRgbTriplet(raw: Any?, defaultVal: Float, minVal: Float, maxVal: Float): FloatArray {
        if (raw == null || raw === JSONObject.NULL) return floatArrayOf(defaultVal, defaultVal, defaultVal)
        if (raw is Number) {
            val v = raw.toFloat().coerceIn(minVal, maxVal)
            return floatArrayOf(v, v, v)
        }
        if (raw is JSONObject) {
            return floatArrayOf(
                raw.optDouble("r", defaultVal.toDouble()).toFloat().coerceIn(minVal, maxVal),
                raw.optDouble("g", defaultVal.toDouble()).toFloat().coerceIn(minVal, maxVal),
                raw.optDouble("b", defaultVal.toDouble()).toFloat().coerceIn(minVal, maxVal),
            )
        }
        return floatArrayOf(defaultVal, defaultVal, defaultVal)
    }

    internal fun parseRgbHex(raw: String, label: String): FloatArray {
        val hex = raw.trim().removePrefix("#")
        val clean = when (hex.length) {
            6 -> hex
            8 -> hex.substring(2) // strip alpha
            else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是 #RRGGBB 十六进制颜色。"))
        }
        val rgbInt = clean.toIntOrNull(16)
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 颜色格式无效：'$raw'。"))
        val r = ((rgbInt ushr 16) and 0xFF) / 255f
        val g = ((rgbInt ushr 8) and 0xFF) / 255f
        val b = (rgbInt and 0xFF) / 255f
        return floatArrayOf(r, g, b)
    }
}
