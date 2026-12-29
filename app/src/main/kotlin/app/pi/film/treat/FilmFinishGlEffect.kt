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
 * Picture finish drawn after grade and before CSS filter (SPEC §1):
 * `--of-sharpen` (0..1), `--of-clarity` (-1..1), `--of-grain` (0..1, seeded per 1/24 s),
 * `--of-vignette` (-1..1), plus spatial `--of-denoise` (1..100, edge-preserving blend).
 */
@OptIn(UnstableApi::class)
class FilmFinishGlEffect(
    private val sharpen: Float = 0f,
    private val clarity: Float = 0f,
    private val grain: Float = 0f,
    private val vignette: Float = 0f,
    private val denoise: Float = 0f,
    private val stageWidth: Float = 1920f,
    private val stageHeight: Float = 1080f,
) : GlEffect {

    fun isNoOp(): Boolean =
        sharpen <= 1e-4f && kotlin.math.abs(clarity) <= 1e-4f && grain <= 1e-4f &&
            kotlin.math.abs(vignette) <= 1e-4f && denoise <= 1e-4f

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val glProgram: GlProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            private var texW = 1f
            private var texH = 1f

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                texW = inputWidth.coerceAtLeast(1).toFloat()
                texH = inputHeight.coerceAtLeast(1).toFloat()
                return Size(inputWidth, inputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatsUniform("uTexel", floatArrayOf(1f / texW, 1f / texH))
                    glProgram.setFloatUniform("uSharpen", sharpen)
                    glProgram.setFloatUniform("uClarity", clarity)
                    glProgram.setFloatUniform("uGrain", grain)
                    glProgram.setFloatUniform("uVignette", vignette)
                    glProgram.setFloatUniform("uDenoise", denoise)
                    // grain: a new pattern every 1/24 s, deterministic for the same moment
                    val grainStep = Math.floor((presentationTimeUs / 1_000_000.0) * 24.0)
                    glProgram.setFloatUniform("uGrainSeed", (grainStep * 0.61803398875).toFloat())
                    glProgram.setFloatUniform("uStageAspect", stageWidth / stageHeight.coerceAtLeast(1f))
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmFinishGlEffect draw failed: ${err.message}", err)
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
            uniform vec2 uTexel;
            uniform float uSharpen;
            uniform float uClarity;
            uniform float uGrain;
            uniform float uVignette;
            uniform float uDenoise;
            uniform float uGrainSeed;
            uniform float uStageAspect;
            varying vec2 vTexSamplingCoord;

            float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
            float hash(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }

            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 c = src.rgb;
                vec2 uv = vTexSamplingCoord;

                // Spatial denoise: edge-preserving blend with a 3x3 average (0..1 strength from --of-denoise/100).
                if (uDenoise > 0.001) {
                    vec3 avg = c * 0.25;
                    vec3 n = texture2D(uTexSampler, uv + vec2(0.0, uTexel.y)).rgb;
                    vec3 s = texture2D(uTexSampler, uv - vec2(0.0, uTexel.y)).rgb;
                    vec3 e = texture2D(uTexSampler, uv + vec2(uTexel.x, 0.0)).rgb;
                    vec3 w = texture2D(uTexSampler, uv - vec2(uTexel.x, 0.0)).rgb;
                    avg += (n + s + e + w) * 0.125;
                    vec3 ne = texture2D(uTexSampler, uv + uTexel).rgb;
                    vec3 nw = texture2D(uTexSampler, uv + vec2(-uTexel.x, uTexel.y)).rgb;
                    vec3 se = texture2D(uTexSampler, uv + vec2(uTexel.x, -uTexel.y)).rgb;
                    vec3 sw = texture2D(uTexSampler, uv - uTexel).rgb;
                    avg += (ne + nw + se + sw) * 0.0625;
                    float edge = smoothstep(0.02, 0.18, abs(luma(c) - luma(avg)));
                    c = mix(c, avg, uDenoise * (1.0 - edge));
                }

                // Sharpen: fine detail (3x3 laplacian), and clarity: larger shapes (5-tap mid-frequency contrast).
                if (uSharpen > 0.001) {
                    vec3 blur = (texture2D(uTexSampler, uv + vec2(0.0, uTexel.y)).rgb +
                                 texture2D(uTexSampler, uv - vec2(0.0, uTexel.y)).rgb +
                                 texture2D(uTexSampler, uv + vec2(uTexel.x, 0.0)).rgb +
                                 texture2D(uTexSampler, uv - vec2(uTexel.x, 0.0)).rgb) * 0.25;
                    c += (c - blur) * (uSharpen * 1.6);
                }
                if (abs(uClarity) > 0.001) {
                    vec2 d = uTexel * 3.0;
                    vec3 blur = (texture2D(uTexSampler, uv + vec2(0.0, d.y)).rgb +
                                 texture2D(uTexSampler, uv - vec2(0.0, d.y)).rgb +
                                 texture2D(uTexSampler, uv + vec2(d.x, 0.0)).rgb +
                                 texture2D(uTexSampler, uv - vec2(d.x, 0.0)).rgb) * 0.25;
                    c += (c - blur) * (uClarity * 0.9);
                }

                // Vignette: corners darker (or lighter below 0), sized by the stage's long side.
                if (abs(uVignette) > 0.001) {
                    vec2 p = uv - vec2(0.5);
                    p.x *= uStageAspect;
                    float r = length(p) / (0.5 * sqrt(1.0 + uStageAspect * uStageAspect));
                    float k = smoothstep(0.35, 1.0, r);
                    c *= mix(1.0, 1.0 - 0.65 * uVignette, k);
                }

                // Film grain: another each 24th of a second, the same at the same moment.
                if (uGrain > 0.001) {
                    float g = hash(uv * vec2(1920.0, 1080.0) + vec2(uGrainSeed * 91.7, uGrainSeed * 37.3)) - 0.5;
                    c += g * (uGrain * 0.22);
                }

                gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
            }
        """
    }
}
