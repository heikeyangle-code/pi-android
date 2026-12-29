package app.pi.film.treat

import android.content.Context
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

/**
 * A clip's CSS `filter` (`brightness`, `contrast`, `saturate`, `grayscale`, `sepia`,
 * `hue-rotate`, `invert`) applied to a video/still after grade and finish, per SPEC §1
 * ("How a picture looks is CSS ... its filter").
 */
@OptIn(UnstableApi::class)
class FilmCssFilterGlEffect(
    private val brightness: Float = 1f,
    private val contrast: Float = 1f,
    private val saturate: Float = 1f,
    private val grayscale: Float = 0f,
    private val sepia: Float = 0f,
    private val hueRotateDeg: Float = 0f,
    private val invert: Float = 0f,
) : GlEffect {

    fun isNoOp(): Boolean =
        kotlin.math.abs(brightness - 1f) < 1e-4f && kotlin.math.abs(contrast - 1f) < 1e-4f &&
            kotlin.math.abs(saturate - 1f) < 1e-4f && grayscale < 1e-4f && sepia < 1e-4f &&
            kotlin.math.abs(hueRotateDeg) < 1e-3f && invert < 1e-4f

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val glProgram: GlProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }

            override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatUniform("uBrightness", brightness)
                    glProgram.setFloatUniform("uContrast", contrast)
                    glProgram.setFloatUniform("uSaturate", saturate)
                    glProgram.setFloatUniform("uGrayscale", grayscale)
                    glProgram.setFloatUniform("uSepia", sepia)
                    glProgram.setFloatUniform("uHueRotate", hueRotateDeg * (Math.PI.toFloat() / 180f))
                    glProgram.setFloatUniform("uInvert", invert)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmCssFilterGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { glProgram.delete() }
            }
        }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturate;
            uniform float uGrayscale;
            uniform float uSepia;
            uniform float uHueRotate;
            uniform float uInvert;
            varying vec2 vTexSamplingCoord;

            vec3 hueRotate(vec3 c, float a) {
                float cosA = cos(a), sinA = sin(a);
                mat3 m = mat3(
                    0.213 + cosA * 0.787 - sinA * 0.213,
                    0.213 - cosA * 0.213 + sinA * 0.143,
                    0.213 - cosA * 0.213 - sinA * 0.787,
                    0.715 - cosA * 0.715 - sinA * 0.715,
                    0.715 + cosA * 0.285 + sinA * 0.140,
                    0.715 - cosA * 0.715 + sinA * 0.715,
                    0.072 - cosA * 0.072 + sinA * 0.928,
                    0.072 - cosA * 0.072 - sinA * 0.283,
                    0.072 + cosA * 0.928 + sinA * 0.072
                );
                return clamp(c * m, 0.0, 1.0);
            }

            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 c = src.rgb;
                // CSS filter order as written: applied in the order brightness/contrast/saturate/hue/sepia/grayscale/invert.
                c *= uBrightness;
                c = (c - 0.5) * uContrast + 0.5;
                float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
                c = mix(vec3(luma), c, uSaturate);
                if (abs(uHueRotate) > 1e-4) c = hueRotate(c, uHueRotate);
                if (uSepia > 0.001) {
                    vec3 s = vec3(
                        dot(c, vec3(0.393, 0.769, 0.189)),
                        dot(c, vec3(0.349, 0.686, 0.168)),
                        dot(c, vec3(0.272, 0.534, 0.131))
                    );
                    c = mix(c, s, uSepia);
                }
                if (uGrayscale > 0.001) c = mix(c, vec3(dot(c, vec3(0.2126, 0.7152, 0.0722))), uGrayscale);
                if (uInvert > 0.001) c = mix(c, vec3(1.0) - c, uInvert);
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
            }
        """
    }

}

data class FilmCssFilterParsed(
    val brightness: Float = 1f,
    val contrast: Float = 1f,
    val saturate: Float = 1f,
    val grayscale: Float = 0f,
    val sepia: Float = 0f,
    val hueRotateDeg: Float = 0f,
    val invert: Float = 0f,
    val blurPx: Float = 0f,
)

object FilmCssFilterParser {
        private val FILTER_RE = Regex("""(?:^|;)\s*filter\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE)
        private val FN_RE = Regex("""([a-z-]+)\(([^)]*)\)""", RegexOption.IGNORE_CASE)

        fun parse(style: String?): FilmCssFilterParsed {
            if (style.isNullOrBlank()) return FilmCssFilterParsed()
            val raw = FILTER_RE.find(style)?.groupValues?.get(1) ?: return FilmCssFilterParsed()
            var b = 1f
            var con = 1f
            var sat = 1f
            var gray = 0f
            var sepia = 0f
            var hue = 0f
            var inv = 0f
            var blur = 0f
            fun pct(s: String): Float? {
                val t = s.trim().lowercase()
                return when {
                    t.endsWith("%") -> t.dropLast(1).toFloatOrNull()?.div(100f)
                    else -> t.toFloatOrNull()
                }
            }
            for (m in FN_RE.findAll(raw)) {
                val name = m.groupValues[1].lowercase()
                val arg = m.groupValues[2].trim()
                when (name) {
                    "brightness" -> pct(arg)?.let { b = it.coerceAtLeast(0f) }
                    "contrast" -> pct(arg)?.let { con = it.coerceAtLeast(0f) }
                    "saturate" -> pct(arg)?.let { sat = it.coerceAtLeast(0f) }
                    "grayscale" -> pct(arg)?.let { gray = it.coerceIn(0f, 1f) }
                    "sepia" -> pct(arg)?.let { sepia = it.coerceIn(0f, 1f) }
                    "invert" -> pct(arg)?.let { inv = it.coerceIn(0f, 1f) }
                    "hue-rotate" -> arg.removeSuffix("deg").trim().toFloatOrNull()?.let { hue = it }
                    "blur" -> arg.removeSuffix("px").trim().toFloatOrNull()?.let { blur = it.coerceAtLeast(0f) }
                }
            }
            return FilmCssFilterParsed(b, con, sat, gray, sepia, hue, inv, blur)
        }
    }
