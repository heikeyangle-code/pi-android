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
                    // grain: a new pattern every 1/24 s, deterministic for the same moment (upstream seedAt)
                    val seed = Math.floor((presentationTimeUs / 1_000_000.0) * 24.0 + 1e-4).toInt() % 9973
                    glProgram.setFloatUniform("uGrainSeed", seed.toFloat())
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

        private val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            ${FilmFinishGlsl.UNIFORMS}
            varying vec2 vTexSamplingCoord;
            ${FilmFinishGlsl.FUNCTIONS}
            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                gl_FragColor = vec4(clamp(applyFinish(src.rgb, vTexSamplingCoord), 0.0, 1.0), src.a);
            }
        """
    }
}
