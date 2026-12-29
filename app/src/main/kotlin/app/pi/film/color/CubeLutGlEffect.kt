package app.pi.film.color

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
import java.nio.ByteBuffer

/**
 * Hardware GLES 2.0 3D `.cube` LUT shader effect using a packed 2D strip atlas (`size*size × size`).
 *
 * Works universally on every Android GPU (including GLES 2.0 devices without `sampler3D`),
 * performs zero CPU readback during video frames, and interpolates between blue slices smoothly
 * with configurable [strength] (0..1).
 */
@OptIn(UnstableApi::class)
class CubeLutGlEffect(
    private val lut: CubeLut,
    private val strength: Float = 1f,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {

            private val glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }

            private val lutSize = lut.size.coerceIn(2, 64)
            private val lutTexId: Int = uploadLutAtlas(lut, lutSize)

            override fun configure(inputWidth: Int, inputHeight: Int): Size =
                Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setSamplerTexIdUniform("uLutSampler", lutTexId, 1)
                    glProgram.setFloatUniform("uLutSize", lutSize.toFloat())
                    glProgram.setFloatUniform("uStrength", strength.coerceIn(0f, 1f))
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("CubeLutGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { glProgram.delete() }
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0) }
            }
        }

    private fun uploadLutAtlas(src: CubeLut, n: Int): Int {
        // Pack 3D LUT (n x n x n) into a 2D RGBA texture of width = n*n, height = n.
        // Horizontal slices correspond to blue index `b = 0..n-1`; inside each slice x=r, y=g.
        val width = n * n
        val height = n
        val buf = ByteBuffer.allocateDirect(width * height * 4)
        for (g in 0 until n) {
            val gf = g.toFloat() / (n - 1)
            for (b in 0 until n) {
                val bf = b.toFloat() / (n - 1)
                for (r in 0 until n) {
                    val rf = r.toFloat() / (n - 1)
                    val out = src.sample(rf, gf, bf)
                    buf.put((out[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                    buf.put((out[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                    buf.put((out[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                    buf.put(0xFF.toByte())
                }
            }
        }
        buf.flip()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        return ids[0]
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
            uniform sampler2D uLutSampler;
            uniform float uLutSize;
            uniform float uStrength;
            varying vec2 vTexSamplingCoord;
            vec3 sampleStripLut(vec3 color) {
                float n = uLutSize;
                float sliceMax = n - 1.0;
                float blueScaled = clamp(color.b, 0.0, 1.0) * sliceMax;
                float b0 = floor(blueScaled);
                float b1 = min(b0 + 1.0, sliceMax);
                float fb = blueScaled - b0;
                float atlasW = n * n;
                float rCoord = 0.5 + clamp(color.r, 0.0, 1.0) * sliceMax;
                float gCoord = (0.5 + clamp(color.g, 0.0, 1.0) * sliceMax) / n;
                vec2 uv0 = vec2((b0 * n + rCoord) / atlasW, gCoord);
                vec2 uv1 = vec2((b1 * n + rCoord) / atlasW, gCoord);
                vec3 c0 = texture2D(uLutSampler, uv0).rgb;
                vec3 c1 = texture2D(uLutSampler, uv1).rgb;
                return mix(c0, c1, fb);
            }
            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 graded = sampleStripLut(src.rgb);
                gl_FragColor = vec4(mix(src.rgb, graded, uStrength), src.a);
            }
        """
    }
}
