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

/**
 * Native Media3 GLSL color grading effect supporting exposure, contrast, shadows/highlights,
 * temperature/tint, saturation, vibrance, fade, and lift/gamma/gain wheels with zero CPU readback.
 */
@OptIn(UnstableApi::class)
class FilmColorGlEffect(
    private val grade: FilmColorGrade,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {

            private val glProgram: GlProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }

            override fun configure(inputWidth: Int, inputHeight: Int): Size =
                Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatUniform("uExposure", grade.exposure)
                    glProgram.setFloatUniform("uContrast", grade.contrast)
                    glProgram.setFloatUniform("uHighlights", grade.highlights)
                    glProgram.setFloatUniform("uShadows", grade.shadows)
                    glProgram.setFloatUniform("uWhites", grade.whites)
                    glProgram.setFloatUniform("uBlacks", grade.blacks)
                    glProgram.setFloatUniform("uBrilliance", grade.brilliance)
                    glProgram.setFloatUniform("uTemperature", grade.temperature)
                    glProgram.setFloatUniform("uTint", grade.tint)
                    glProgram.setFloatUniform("uSaturation", grade.saturation)
                    glProgram.setFloatUniform("uVibrance", grade.vibrance)
                    glProgram.setFloatUniform("uFade", grade.fade)
                    glProgram.setFloatsUniform("uLift", grade.lift)
                    glProgram.setFloatsUniform("uGamma", grade.gamma)
                    glProgram.setFloatsUniform("uGain", grade.gain)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmColorGlEffect draw failed: ${err.message}", err)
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

        // Matches OpenFilm `packages/openfilm/src/color/adjust.mjs` ACEScct working space constants.
        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform float uExposure;
            uniform float uContrast;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uWhites;
            uniform float uBlacks;
            uniform float uBrilliance;
            uniform float uTemperature;
            uniform float uTint;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uFade;
            uniform vec3 uLift;
            uniform vec3 uGamma;
            uniform vec3 uGain;
            varying vec2 vTexSamplingCoord;

            vec3 srgbToLinear(vec3 c) {
                vec3 v = max(c, vec3(0.0));
                vec3 lo = v / 12.92;
                vec3 hi = pow((v + 0.055) / 1.055, vec3(2.4));
                return mix(hi, lo, step(v, vec3(0.04045)));
            }
            vec3 linearToSrgb(vec3 c) {
                vec3 v = max(c, vec3(0.0));
                vec3 lo = v * 12.92;
                vec3 hi = 1.055 * pow(v, vec3(1.0 / 2.4)) - 0.055;
                return mix(hi, lo, step(v, vec3(0.0031308)));
            }
            vec3 linearToAcesCct(vec3 x) {
                vec3 v = max(x, vec3(0.0));
                vec3 lo = 10.5402377416545 * v + 0.0729055341958355;
                vec3 hi = (log2(max(v, vec3(1e-6))) + 9.72) / 17.52;
                return mix(hi, lo, step(v, vec3(0.0078125)));
            }
            vec3 acesCctToLinear(vec3 v) {
                vec3 lo = max((v - 0.0729055341958355) / 10.5402377416545, vec3(0.0));
                vec3 hi = exp2(v * 17.52 - 9.72);
                return max(mix(hi, lo, step(v, vec3(0.155251141552511))), vec3(0.0));
            }
            float vibranceBoost(float s) {
                if (s <= 0.0) return 0.0;
                if (s < 0.1) return (s / 0.1) * 0.06;
                if (s < 0.3) return 0.06 + ((s - 0.1) / 0.2) * 0.03;
                if (s < 0.6) return 0.09 + ((s - 0.3) / 0.3) * (-0.05);
                if (s < 1.0) return 0.04 * (1.0 - (s - 0.6) / 0.4);
                return 0.0;
            }
            void main() {
                vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 col = linearToAcesCct(srgbToLinear(clamp(src.rgb, 0.0, 1.0)));
                float expShift = uExposure / 17.52;
                float warmShift = (uTemperature * 0.01) * 0.4 / 17.52;
                float greenShift = -(uTint * 0.01) * 0.3 / 17.52;
                col.r += expShift + warmShift;
                col.g += expShift + greenShift;
                col.b += expShift - warmShift;
                float cMul = exp2((uContrast * 0.01) * 0.6);
                col = (col - 0.4135884) * cMul + 0.4135884;
                col = max(col * uGain + uLift, vec3(0.0));
                col = pow(col, 1.0 / clamp(uGamma, vec3(0.2), vec3(4.0)));
                float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                float sW = pow(clamp(1.0 - ((luma - 0.15) / 0.35), 0.0, 1.0), 2.0);
                float mW = pow(clamp(1.0 - abs(luma - 0.42) / 0.30, 0.0, 1.0), 2.0);
                float hW = pow(clamp((luma - 0.42) / 0.35, 0.0, 1.0), 2.0);
                float bW = pow(clamp(1.0 - (luma / 0.22), 0.0, 1.0), 2.0);
                float wW = pow(clamp((luma - 0.62) / 0.32, 0.0, 1.0), 2.0);
                col += (
                    (uShadows * 0.01) * 0.8 * sW +
                    (uBrilliance * 0.01) * 0.4 * mW +
                    (uHighlights * 0.01) * 0.8 * hW +
                    (uBlacks * 0.01) * 0.9 * bW +
                    (uWhites * 0.01) * 0.9 * wW
                ) * 0.18;
                float curLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                float chroma = clamp(max(max(col.r, col.g), col.b) - min(min(col.r, col.g), col.b), 0.0, 1.0);
                float vibD = vibranceBoost(chroma) * (uVibrance * 0.01);
                float satMul = clamp((1.0 + uSaturation * 0.01) * (1.0 + (chroma > 1e-4 ? vibD / chroma : 0.0)), 0.0, 3.0);
                col = mix(vec3(curLuma), col, satMul);
                float fFrac = clamp(uFade * 0.01, 0.0, 1.0);
                if (fFrac > 0.0) {
                    float k = fFrac * 0.6;
                    float fLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    col = mix(vec3(fLuma), col, 1.0 - 0.2 * fFrac) * (1.0 - k) + vec3(0.5 * k);
                }
                vec3 outSrgb = clamp(linearToSrgb(acesCctToLinear(col)), 0.0, 1.0);
                gl_FragColor = vec4(outSrgb, src.a);
            }
        """
    }
}
