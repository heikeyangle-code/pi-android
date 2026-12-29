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

/** Parsed `--of-fill` (SPEC §1): `blur` / `blur 0..100` or a CSS color (`#rgb`, `#rrggbb`, `rgb()`, named). */
data class FilmFillSpec(
    val blur: Boolean,
    val blurStrength: Float,
    val colorArgb: Int,
)

object FilmFillParser {
    private val PROP_RE = Regex("--of-fill\\s*:\\s*([^;]+)", RegexOption.IGNORE_CASE)
    private val BLUR_RE = Regex("^blur(?:\\s+(\\d+(?:\\.\\d+)?|\\.\\d+))?$", RegexOption.IGNORE_CASE)

    fun parse(style: String?): FilmFillSpec? {
        if (style.isNullOrBlank() || !style.contains("--of-fill", ignoreCase = true)) return null
        val raw = PROP_RE.findAll(style).lastOrNull()?.groupValues?.get(1)?.trim() ?: return null
        if (raw.isEmpty() || raw.equals("none", ignoreCase = true)) return null
        val bm = BLUR_RE.matchEntire(raw)
        if (bm != null) {
            val strength = bm.groupValues[1].takeIf { it.isNotEmpty() }?.toFloatOrNull()?.coerceIn(0f, 100f) ?: 50f
            return FilmFillSpec(blur = true, blurStrength = strength, colorArgb = 0)
        }
        val color = parseColor(raw) ?: return null
        return FilmFillSpec(blur = false, blurStrength = 0f, colorArgb = color)
    }

    internal fun parseColor(raw: String): Int? {
        val v = raw.trim().lowercase()
        if (v.isEmpty()) return null
        if (v.startsWith("#")) {
            val hex = v.substring(1)
            val expanded = when (hex.length) {
                3, 4 -> hex.map { "$it$it" }.joinToString("")
                6, 8 -> hex
                else -> return null
            }
            val withAlpha = if (expanded.length == 6) "ff$expanded" else expanded.substring(6, 8) + expanded.substring(0, 6)
            return withAlpha.toLongOrNull(16)?.toInt()
        }
        val rgb = Regex("^rgba?\\(\\s*([0-9.]+)\\s*[, ]\\s*([0-9.]+)\\s*[, ]\\s*([0-9.]+)(?:\\s*[,/]\\s*([0-9.]+%?))?\\s*\\)$").matchEntire(v)
        if (rgb != null) {
            val r = rgb.groupValues[1].toFloatOrNull()?.coerceIn(0f, 255f) ?: return null
            val g = rgb.groupValues[2].toFloatOrNull()?.coerceIn(0f, 255f) ?: return null
            val b = rgb.groupValues[3].toFloatOrNull()?.coerceIn(0f, 255f) ?: return null
            val aRaw = rgb.groupValues[4]
            val a = if (aRaw.isEmpty()) 1f else {
                if (aRaw.endsWith("%")) (aRaw.dropLast(1).toFloatOrNull()?.div(100f) ?: 1f)
                else (aRaw.toFloatOrNull() ?: 1f)
            }.coerceIn(0f, 1f)
            return android.graphics.Color.argb((a * 255f).toInt(), r.toInt(), g.toInt(), b.toInt())
        }
        return runCatching { android.graphics.Color.parseColor(v) }.getOrNull()
    }
}

/**
 * `--of-fill` compositor (single pass, no extra render pass):
 *  - the clip's picture is contained in its box (Presentation fits it there);
 *  - the whole stage behind it is filled with the same picture scaled to cover + blurred
 *    (`blur [0..100]`, reach 5% of the stage's long side at 50) or with a solid color.
 * Output is the full stage (outW x outH), so the compositor draws it at full frame.
 */
@OptIn(UnstableApi::class)
class FilmFillGlEffect(
    private val outW: Int,
    private val outH: Int,
    /** Placement box in normalized stage coords, top-left origin. */
    private val boxX: Float,
    private val boxY: Float,
    private val boxW: Float,
    private val boxH: Float,
    /** Source picture aspect (width / height). */
    private val srcAspect: Float,
    private val fill: FilmFillSpec,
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

            override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(outW, outH)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    val bx = boxX.coerceIn(0f, 1f)
                    val bw = boxW.coerceIn(0.001f, 1f)
                    val bh = boxH.coerceIn(0.001f, 1f)
                    val byTop = boxY.coerceIn(0f, 1f)
                    // GL sampling v runs bottom-to-top on Media3 textures.
                    val byV = (1f - byTop - bh).coerceAtLeast(0f)
                    val stageAspect = outW.toFloat() / outH.coerceAtLeast(1)
                    val boxAspect = (bw * outW) / (bh * outH).coerceAtLeast(1e-4f)
                    val sa = srcAspect.coerceAtLeast(1e-4f)
                    val cx: Float
                    val cy: Float
                    val cw: Float
                    val ch: Float
                    if (sa > boxAspect) {
                        cx = 0f; cy = (1f - boxAspect / sa) * 0.5f; cw = 1f; ch = boxAspect / sa
                    } else {
                        cw = sa / boxAspect; cx = (1f - cw) * 0.5f; cy = 0f; ch = 1f
                    }
                    val color = fill.colorArgb
                    glProgram.setFloatUniform("uBoxX", bx)
                    glProgram.setFloatUniform("uBoxY", byV)
                    glProgram.setFloatUniform("uBoxW", bw)
                    glProgram.setFloatUniform("uBoxH", bh)
                    glProgram.setFloatUniform("uContX", cx)
                    glProgram.setFloatUniform("uContY", cy)
                    glProgram.setFloatUniform("uContW", cw)
                    glProgram.setFloatUniform("uContH", ch)
                    glProgram.setFloatUniform("uMode", if (fill.blur) 0f else 1f)
                    glProgram.setFloatUniform("uColorR", ((color shr 16) and 0xFF) / 255f)
                    glProgram.setFloatUniform("uColorG", ((color shr 8) and 0xFF) / 255f)
                    glProgram.setFloatUniform("uColorB", (color and 0xFF) / 255f)
                    glProgram.setFloatUniform("uBlurRadius", 0.05f * (fill.blurStrength / 50f))
                    glProgram.setFloatUniform("uStageAspect", stageAspect)
                    glProgram.setFloatUniform("uSrcAspect", sa)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmFillGlEffect draw failed: ${err.message}", err)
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
            uniform float uBoxX;
            uniform float uBoxY;
            uniform float uBoxW;
            uniform float uBoxH;
            uniform float uContX;
            uniform float uContY;
            uniform float uContW;
            uniform float uContH;
            uniform float uMode;
            uniform float uColorR;
            uniform float uColorG;
            uniform float uColorB;
            uniform float uBlurRadius;
            uniform float uStageAspect;
            uniform float uSrcAspect;
            varying vec2 vTexSamplingCoord;

            vec3 sampleSrc(vec2 uv) {
                vec2 c = clamp(uv, vec2(0.0), vec2(1.0));
                return texture2D(uTexSampler, vec2(uContX + c.x * uContW, uContY + c.y * uContH)).rgb;
            }

            void main() {
                vec2 p = vTexSamplingCoord;
                vec2 bp = (p - vec2(uBoxX, uBoxY)) / vec2(max(uBoxW, 1e-4), max(uBoxH, 1e-4));
                bool inBox = bp.x >= 0.0 && bp.x <= 1.0 && bp.y >= 0.0 && bp.y <= 1.0;
                bool inContent = inBox
                    && bp.x >= uContX && bp.x <= uContX + uContW
                    && bp.y >= uContY && bp.y <= uContY + uContH;
                vec3 outColor;
                if (inContent) {
                    outColor = texture2D(uTexSampler, clamp(bp, vec2(0.0), vec2(1.0))).rgb;
                } else if (uMode > 0.5) {
                    outColor = vec3(uColorR, uColorG, uColorB);
                } else {
                    vec2 srcUv = 0.5 + (p - 0.5) * vec2(
                        min(1.0, uStageAspect / max(uSrcAspect, 1e-4)),
                        min(1.0, uSrcAspect / max(uStageAspect, 1e-4))
                    );
                    float r = uBlurRadius;
                    vec3 acc = sampleSrc(srcUv) * 0.25;
                    acc += (sampleSrc(srcUv + vec2(r, 0.0)) + sampleSrc(srcUv - vec2(r, 0.0))
                          + sampleSrc(srcUv + vec2(0.0, r)) + sampleSrc(srcUv - vec2(0.0, r))) * 0.125;
                    float d = r * 0.70710678;
                    acc += (sampleSrc(srcUv + vec2(d, d)) + sampleSrc(srcUv - vec2(d, d))
                          + sampleSrc(srcUv + vec2(d, -d)) + sampleSrc(srcUv + vec2(-d, d))) * 0.0625;
                    outColor = acc;
                }
                gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
            }
        """
    }
}
