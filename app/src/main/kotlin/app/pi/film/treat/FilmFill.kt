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
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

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
 * `--of-fill` (SPEC §1, upstream `plugins/film/lib/video-fill.mjs`) rendered to spec:
 *
 *  - Foreground: the picture contained in its clip box (or cover if `object-fit: cover`), flipped/rotated
 *    about the box's centre, then picture finish (`--of-sharpen/clarity/grain/vignette`, denoise) and the
 *    clip's CSS `filter` — same shared GLSL as the standalone effects.
 *  - Background:
 *      - `blur [0..100]`: the graded picture scaled to cover a padded 0.25×-stage canvas (padding 3σ like
 *        upstream's padded canvas), CSS `filter` applied, then a true separable Gaussian with
 *        σ = 0.05 × stage long side × (strength/50) (in 0.25× canvas pixels) using the same Skia/Blink-style
 *        2×-downsample pyramid + bilinear-paired 2-pass Gaussian as Studio's CSS blur. Finish is NOT applied
 *        to the background.
 *      - a CSS color: flat colour, unaffected by grade or filter.
 *  - Composite: plain axis-aligned clips show the background only outside the picture rectangle
 *    (upstream clears that rectangle); rotated clips composite the foreground silhouette over the background.
 *  - The whole composite is one layer, so the clip's opacity/fade applies to fill + picture as a group
 *    (matches upstream's `[data-film-fill-group]` opacity/blend grouping).
 */
@OptIn(UnstableApi::class)
class FilmFillGlEffect(
    private val inW: Int,
    private val inH: Int,
    private val outW: Int,
    private val outH: Int,
    /** Placement box in normalized stage coords, top-left origin. */
    private val boxX: Float,
    private val boxY: Float,
    private val boxW: Float,
    private val boxH: Float,
    /** Source picture aspect (width / height). */
    private val srcAspect: Float,
    private val coverFit: Boolean,
    private val rotateDeg: Float,
    private val flipX: Boolean,
    private val flipY: Boolean,
    private val fill: FilmFillSpec,
    private val finish: FilmTreatSpec,
    private val cssFilter: FilmCssFilterParsed,
) : GlEffect {

    private val contentRect: FloatArray = run {
        val sa = srcAspect.coerceAtLeast(1e-4f)
        val boxAspect = (boxW * outW) / (boxH * outH).coerceAtLeast(1e-4f)
        if (coverFit) {
            floatArrayOf(0f, 0f, 1f, 1f)
        } else if (sa > boxAspect) {
            val ch = boxAspect / sa
            floatArrayOf(0f, (1f - ch) * 0.5f, 1f, ch)
        } else {
            val cw = sa / boxAspect
            floatArrayOf((1f - cw) * 0.5f, 0f, cw, 1f)
        }
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val blur = app.pi.bridge.studio.StudioSeparableGaussianBlur()
            private val compProgram: GlProgram = GlProgram(VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            private var bgProgram: GlProgram? = null
            private var padFbo = 0
            private var padTex = 0
            private var padW = 0
            private var padH = 0

            private fun ensurePadFbo(w: Int, h: Int): Boolean {
                if (padFbo != 0 && padTex != 0 && padW == w && padH == h) return true
                if (padTex == 0) {
                    val ids = IntArray(1)
                    GLES20.glGenTextures(1, ids, 0)
                    padTex = ids[0]
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, padTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                if (padFbo == 0) {
                    val fids = IntArray(1)
                    GLES20.glGenFramebuffers(1, fids, 0)
                    padFbo = fids[0]
                }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, padFbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, padTex, 0)
                val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
                padW = if (ok) w else 0
                padH = if (ok) h else 0
                return ok
            }

            private fun setCssFilterUniforms(p: GlProgram) {
                p.setFloatUniform("uBrightness", cssFilter.brightness)
                p.setFloatUniform("uContrast", cssFilter.contrast)
                p.setFloatUniform("uSaturate", cssFilter.saturate)
                p.setFloatUniform("uGrayscale", cssFilter.grayscale)
                p.setFloatUniform("uSepia", cssFilter.sepia)
                p.setFloatUniform("uHueRotate", cssFilter.hueRotateDeg * (Math.PI.toFloat() / 180f))
                p.setFloatUniform("uInvert", cssFilter.invert)
            }

            override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(outW, outH)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                val prevFbo = IntArray(1)
                val prevViewport = IntArray(4)
                GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
                val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                try {
                    GLES20.glDisable(GLES20.GL_BLEND)
                    var blurTex = inputTexId
                    var canvasW = 1f
                    var canvasH = 1f
                    var pad = 0f
                    var paddedW = 1f
                    var paddedH = 1f
                    if (fill.blur) {
                        val sigmaStage = 0.05f * max(outW, outH) * (fill.blurStrength / 50f)
                        val cw = max(1, (outW * 0.25f).roundToInt())
                        val ch = max(1, (outH * 0.25f).roundToInt())
                        val sigmaCanvas = sigmaStage * 0.25f
                        val padPx = ceil(3f * sigmaCanvas).toInt().coerceAtLeast(0)
                        val pw = cw + 2 * padPx
                        val ph = ch + 2 * padPx
                        canvasW = cw.toFloat()
                        canvasH = ch.toFloat()
                        pad = padPx.toFloat()
                        paddedW = pw.toFloat()
                        paddedH = ph.toFloat()
                        if (ensurePadFbo(pw, ph)) {
                            val bg = bgProgram ?: GlProgram(VERTEX_SHADER, BG_FRAGMENT_SHADER).apply {
                                setBufferAttribute(
                                    "aFramePosition",
                                    GlUtil.getNormalizedCoordinateBounds(),
                                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                                )
                            }.also { bgProgram = it }
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, padFbo)
                            GLES20.glViewport(0, 0, pw, ph)
                            bg.use()
                            bg.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            bg.setFloatUniform("uContX", contentRect[0])
                            bg.setFloatUniform("uContY", contentRect[1])
                            bg.setFloatUniform("uContW", contentRect[2])
                            bg.setFloatUniform("uContH", contentRect[3])
                            bg.setFloatUniform("uPadAspect", pw.toFloat() / ph.coerceAtLeast(1))
                            bg.setFloatUniform("uSrcAspect", srcAspect.coerceAtLeast(1e-4f))
                            setCssFilterUniforms(bg)
                            bg.bindAttributesAndUniforms()
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            blurTex = blur.blurIfNeeded(padTex, pw, ph, sigmaCanvas)
                        }
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                    }

                    compProgram.use()
                    compProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    compProgram.setSamplerTexIdUniform("uBlurSampler", blurTex, 1)
                    // finish uniforms
                    compProgram.setFloatsUniform("uTexel", floatArrayOf(1f / inW.coerceAtLeast(1), 1f / inH.coerceAtLeast(1)))
                    compProgram.setFloatUniform("uSharpen", finish.sharpen)
                    compProgram.setFloatUniform("uClarity", finish.clarity)
                    compProgram.setFloatUniform("uGrain", finish.grain)
                    compProgram.setFloatUniform("uVignette", finish.vignette)
                    compProgram.setFloatUniform("uDenoise", finish.denoiseStrength / 100f)
                    val seed = Math.floor((presentationTimeUs / 1_000_000.0) * 24.0 + 1e-4).toInt() % 9973
                    compProgram.setFloatUniform("uGrainSeed", seed.toFloat())
                    compProgram.setFloatUniform("uStageAspect", outW.toFloat() / outH.coerceAtLeast(1))
                    // css filter uniforms
                    setCssFilterUniforms(compProgram)
                    // geometry
                    val byV = 1f - boxY.coerceIn(0f, 1f) - boxH.coerceIn(0.001f, 1f)
                    compProgram.setFloatUniform("uBoxX", boxX.coerceIn(0f, 1f))
                    compProgram.setFloatUniform("uBoxY", byV.coerceAtLeast(0f))
                    compProgram.setFloatUniform("uBoxW", boxW.coerceIn(0.001f, 1f))
                    compProgram.setFloatUniform("uBoxH", boxH.coerceIn(0.001f, 1f))
                    compProgram.setFloatUniform("uContX", contentRect[0])
                    compProgram.setFloatUniform("uContY", contentRect[1])
                    compProgram.setFloatUniform("uContW", contentRect[2])
                    compProgram.setFloatUniform("uContH", contentRect[3])
                    compProgram.setFloatUniform("uMode", if (fill.blur) 0f else 1f)
                    val color = fill.colorArgb
                    compProgram.setFloatUniform("uColorR", ((color shr 16) and 0xFF) / 255f)
                    compProgram.setFloatUniform("uColorG", ((color shr 8) and 0xFF) / 255f)
                    compProgram.setFloatUniform("uColorB", (color and 0xFF) / 255f)
                    val plain = kotlin.math.abs(rotateDeg) < 0.01f
                    compProgram.setFloatUniform("uPlain", if (plain) 1f else 0f)
                    compProgram.setFloatUniform("uRotate", rotateDeg * (Math.PI.toFloat() / 180f))
                    compProgram.setFloatUniform("uFlipX", if (flipX) 1f else 0f)
                    compProgram.setFloatUniform("uFlipY", if (flipY) 1f else 0f)
                    compProgram.setFloatUniform("uCanvasW", canvasW)
                    compProgram.setFloatUniform("uCanvasH", canvasH)
                    compProgram.setFloatUniform("uPad", pad)
                    compProgram.setFloatUniform("uPadW", paddedW)
                    compProgram.setFloatUniform("uPadH", paddedH)
                    compProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmFillGlEffect draw failed: ${err.message}", err)
                } finally {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                    if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
                }
            }

            override fun release() {
                super.release()
                runCatching { compProgram.delete() }
                runCatching { bgProgram?.delete() }
                bgProgram = null
                runCatching { blur.release() }
                if (padFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(padFbo), 0) }
                if (padTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(padTex), 0) }
                padFbo = 0
                padTex = 0
                padW = 0
                padH = 0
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

        private val BG_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform float uContX;
            uniform float uContY;
            uniform float uContW;
            uniform float uContH;
            uniform float uPadAspect;
            uniform float uSrcAspect;
            ${FilmCssFilterGlsl.UNIFORMS}
            varying vec2 vTexSamplingCoord;
            ${FilmCssFilterGlsl.FUNCTIONS}
            void main() {
                vec2 uv = vTexSamplingCoord;
                vec2 srcUv = 0.5 + (uv - 0.5) * vec2(
                    min(1.0, uPadAspect / max(uSrcAspect, 1e-4)),
                    min(1.0, uSrcAspect / max(uPadAspect, 1e-4))
                );
                vec2 texUv = vec2(
                    uContX + clamp(srcUv.x, 0.0, 1.0) * uContW,
                    uContY + clamp(srcUv.y, 0.0, 1.0) * uContH
                );
                vec3 c = texture2D(uTexSampler, texUv).rgb;
                c = applyCssFilter(c);
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
        """

        private val COMPOSITE_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uBlurSampler;
            ${FilmFinishGlsl.UNIFORMS}
            ${FilmCssFilterGlsl.UNIFORMS}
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
            uniform float uPlain;
            uniform float uRotate;
            uniform float uFlipX;
            uniform float uFlipY;
            uniform float uCanvasW;
            uniform float uCanvasH;
            uniform float uPad;
            uniform float uPadW;
            uniform float uPadH;
            varying vec2 vTexSamplingCoord;
            ${FilmFinishGlsl.FUNCTIONS}
            ${FilmCssFilterGlsl.FUNCTIONS}

            void main() {
                vec2 p = vTexSamplingCoord;
                vec3 bg;
                if (uMode > 0.5) {
                    bg = vec3(uColorR, uColorG, uColorB);
                } else {
                    vec2 bp = vec2(
                        (p.x * uCanvasW + uPad) / max(uPadW, 1.0),
                        (p.y * uCanvasH + uPad) / max(uPadH, 1.0)
                    );
                    bg = texture2D(uBlurSampler, clamp(bp, 0.0, 1.0)).rgb;
                }
                vec2 bsz = vec2(max(uBoxW, 1e-4), max(uBoxH, 1e-4));
                vec2 bp = (p - vec2(uBoxX, uBoxY)) / bsz;
                if (uPlain < 0.5 && abs(uRotate) > 1e-4) {
                    vec2 q = bp - 0.5;
                    float ax = max(bsz.x, 1e-4) * uStageAspect;
                    float ay = max(bsz.y, 1e-4);
                    vec2 qa = vec2(q.x * ax, q.y * ay);
                    float c = cos(uRotate), s = sin(uRotate);
                    vec2 r = vec2(c * qa.x - s * qa.y, s * qa.x + c * qa.y);
                    bp = vec2(r.x / max(ax, 1e-4), r.y / max(ay, 1e-4)) + 0.5;
                }
                if (uFlipX > 0.5) bp.x = 1.0 - bp.x;
                if (uFlipY > 0.5) bp.y = 1.0 - bp.y;
                bool inContent = bp.x >= uContX && bp.x <= uContX + uContW
                    && bp.y >= uContY && bp.y <= uContY + uContH;
                vec3 fg = bg;
                float fgAlpha = 0.0;
                if (inContent) {
                    vec2 uv = clamp(bp, 0.0, 1.0);
                    vec3 c = texture2D(uTexSampler, uv).rgb;
                    c = applyFinish(c, uv);
                    c = applyCssFilter(c);
                    fg = clamp(c, 0.0, 1.0);
                    fgAlpha = 1.0;
                }
                vec3 outColor = (uPlain > 0.5) ? (inContent ? fg : bg) : mix(bg, fg, fgAlpha);
                gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
            }
        """
    }
}
