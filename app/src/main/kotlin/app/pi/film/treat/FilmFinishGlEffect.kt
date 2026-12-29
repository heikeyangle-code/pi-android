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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** One finish layer (SPEC §1 / upstream `finish.mjs`): sharpen 0..1, clarity -1..1, grain 0..1, vignette -1..1. */
data class FilmFinishSpec(
    val sharpen: Float = 0f,
    val clarity: Float = 0f,
    val grain: Float = 0f,
    val vignette: Float = 0f,
) {
    fun isNoOp(): Boolean =
        sharpen <= 1e-4f && abs(clarity) <= 1e-4f && grain <= 1e-4f && abs(vignette) <= 1e-4f
}

/** Parses `--of-sharpen/clarity/grain/vignette` and per-layer `--of-*-2`… in authored order. */
object FilmFinishParser {
    private val PROP_RE = Regex(
        """--of-(sharpen|clarity|grain|vignette)(?:-(\d+))?\s*:\s*(-?(?:\d+(?:\.\d+)?|\.\d+))""",
        RegexOption.IGNORE_CASE,
    )

    fun parseLayers(style: String?): List<FilmFinishSpec> {
        if (style.isNullOrBlank() || !style.contains("--of-", ignoreCase = true)) return emptyList()
        val map = HashMap<Int, HashMap<String, Float>>()
        for (m in PROP_RE.findAll(style)) {
            val name = m.groupValues[1].lowercase()
            val layer = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 1
            if (layer < 1 || layer > 32) continue
            val v = m.groupValues[3].toFloatOrNull() ?: continue
            map.getOrPut(layer) { HashMap() }[name] = v
        }
        if (map.isEmpty()) return emptyList()
        val out = ArrayList<FilmFinishSpec>()
        for (layer in map.keys.sorted()) {
            val m = map[layer]!!
            val spec = FilmFinishSpec(
                sharpen = (m["sharpen"] ?: 0f).coerceIn(0f, 1f),
                clarity = (m["clarity"] ?: 0f).coerceIn(-1f, 1f),
                grain = (m["grain"] ?: 0f).coerceIn(0f, 1f),
                vignette = (m["vignette"] ?: 0f).coerceIn(-1f, 1f),
            )
            if (!spec.isNoOp()) out.add(spec)
        }
        return out
    }
}

/**
 * Exact port of upstream `plugins/film/lib/finish.mjs` as a reusable renderer:
 *
 *  - detail(amount, reach/gain/limit/spread):
 *      blur = Gaussian(σ = reach · u) of current picture;
 *      apart = 0.5 + spread·(picture − blur);
 *      bent = 0.5 + 0.5·tanh((apart − 0.5)/spread · gain·amount / most), most = limit·√amount;
 *      out = clamp(picture + most·(2·bent − 1), 0, 1) clipped to SourceAlpha.
 *    clarity > 0 → CLARITY(14, 1.25, 0.075, 2); clarity < 0 → SOFT(14, −0.8, 0.22, 2); sharpen → SHARPEN(1.4, 2.6, 0.16, 1.5).
 *  - vignette: square-stretched mask over pictureRect, r = length(q−0.5)·√2, k = smoothstep(0.28→1, r),
 *    alpha = k·|v|·(0.92 dark / 0.75 light), color = 0 (dark) or 1 (light) composited over.
 *  - grain: 2-octave gradient (Perlin) fractal noise at baseFrequency 0.72/u per channel, seed = floor(t·24+1e-4)%9973,
 *    mapped k = grain·2.2, s = clamp(k·n + 0.5 − k/2), overlay-blended with the picture.
 *  - u = max(stageW, stageH) / 1920; blur σ in pixels = reach · u (input texture pixels are stage pixels).
 *  - layers run one after another; each layer's detail runs before its vignette and grain.
 */
@OptIn(UnstableApi::class)
internal class FilmFinishRenderer {
    private var detailProg: GlProgram? = null
    private var finalProg: GlProgram? = null
    private val blur = app.pi.bridge.studio.StudioSeparableGaussianBlur()

    private var fboA = 0
    private var texA = 0
    private var wA = 0
    private var hA = 0
    private var fboB = 0
    private var texB = 0
    private var wB = 0
    private var hB = 0

    private fun compile(frag: String): GlProgram =
        GlProgram(VERTEX_SHADER, frag).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        }

    private fun ensureFbo(isA: Boolean, w: Int, h: Int): Triple<Int, Int, Boolean> {
        var fbo = if (isA) fboA else fboB
        var tex = if (isA) texA else texB
        if (fbo != 0 && tex != 0 && (if (isA) wA else wB) == w && (if (isA) hA else hB) == h) return Triple(fbo, tex, true)
        if (tex == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            tex = ids[0]
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        if (fbo == 0) {
            val fids = IntArray(1)
            GLES20.glGenFramebuffers(1, fids, 0)
            fbo = fids[0]
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        if (isA) {
            fboA = fbo
            texA = tex
            wA = if (ok) w else 0
            hA = if (ok) h else 0
        } else {
            fboB = fbo
            texB = tex
            wB = if (ok) w else 0
            hB = if (ok) h else 0
        }
        return Triple(fbo, tex, ok)
    }

    private fun drawPass(prog: GlProgram, targetFbo: Int, w: Int, h: Int, setup: () -> Unit) {
        val prevFbo = IntArray(1)
        val prevViewport = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
        val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
        try {
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
            GLES20.glViewport(0, 0, w, h)
            prog.use()
            setup()
            prog.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
            GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
            if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
        }
    }

    /**
     * Renders [layers] over [inputTexId] (w × h texture). Returns the resulting texture id (may be [inputTexId]
     * when every layer is a no-op). [pictureRect] = (x, y, w, h) normalized in texture uv (y-up) for vignette.
     */
    fun render(
        inputTexId: Int,
        w: Int,
        h: Int,
        layers: List<FilmFinishSpec>,
        pictureRect: FloatArray,
        u: Float,
        timeSec: Double,
    ): Int {
        if (layers.isEmpty() || w <= 1 || h <= 1) return inputTexId
        var curTex = inputTexId
        var toggle = false
        val seed = (Math.floor(timeSec * 24.0 + 1e-4).toInt() % 9973 + 9973) % 9973

        fun detailPass(origTex: Int, blurTex: Int, amount: Float, reach: Float, gain: Float, limit: Float, spread: Float) {
            val most = limit * sqrt(amount)
            val prog = detailProg ?: compile(DETAIL_FRAGMENT_SHADER).also { detailProg = it }
            val target = ensureFbo(!toggle, w, h)
            if (!target.third) return
            toggle = !toggle
            drawPass(prog, target.first, w, h) {
                prog.setSamplerTexIdUniform("uOrig", origTex, 0)
                prog.setSamplerTexIdUniform("uBlur", blurTex, 1)
                prog.setFloatUniform("uSpread", spread)
                prog.setFloatUniform("uGain", gain)
                prog.setFloatUniform("uAmount", amount)
                prog.setFloatUniform("uMost", most)
            }
            curTex = target.second
            // reach is unused inside the shader; sigma is applied by the blur helper before this pass.
            if (reach < 0f) return
        }

        fun layerFinal(vignette: Float, grain: Float, targetFbo: Int) {
            val prog = finalProg ?: compile(FINAL_FRAGMENT_SHADER).also { finalProg = it }
            drawPass(prog, targetFbo, w, h) {
                prog.setSamplerTexIdUniform("uTex", curTex, 0)
                prog.setFloatUniform("uVignette", vignette)
                prog.setFloatUniform("uGrain", grain)
                prog.setFloatUniform("uGrainSeed", seed.toFloat())
                prog.setFloatUniform("uGrainFreq", 0.72f / u.coerceAtLeast(1e-4f))
                prog.setFloatsUniform("uTexSize", floatArrayOf(w.toFloat(), h.toFloat()))
                prog.setFloatsUniform("uPicRect", pictureRect)
            }
        }

        for (layer in layers) {
            if (abs(layer.clarity) > 1e-4f) {
                val soft = layer.clarity < 0f
                val amount = abs(layer.clarity)
                val sigma = 14f * u
                val blurTex = blur.blurIfNeeded(curTex, w, h, sigma)
                detailPass(
                    curTex, blurTex, amount,
                    reach = 14f,
                    gain = if (soft) -0.8f else 1.25f,
                    limit = if (soft) 0.22f else 0.075f,
                    spread = 2f,
                )
            }
            if (layer.sharpen > 1e-4f) {
                val sigma = 1.4f * u
                val blurTex = blur.blurIfNeeded(curTex, w, h, sigma)
                detailPass(
                    curTex, blurTex, layer.sharpen,
                    reach = 1.4f,
                    gain = 2.6f,
                    limit = 0.16f,
                    spread = 1.5f,
                )
            }
            if (abs(layer.vignette) > 1e-4f || layer.grain > 1e-4f) {
                // Vignette + grain for this layer (in the same order as upstream finishMarkup).
                val target = ensureFbo(!toggle, w, h)
                if (target.third) {
                    toggle = !toggle
                    layerFinal(layer.vignette, layer.grain, target.first)
                    curTex = target.second
                }
            }
        }
        return curTex
    }

    /** Like [render] but writes the final result into the currently bound framebuffer (Media3's output). */
    fun drawFinal(
        inputTexId: Int,
        w: Int,
        h: Int,
        layers: List<FilmFinishSpec>,
        pictureRect: FloatArray,
        u: Float,
        timeSec: Double,
    ) {
        val finished = render(inputTexId, w, h, layers, pictureRect, u, timeSec)
        val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_BLEND)
        try {
        if (finished == inputTexId) {
            // Copy (alpha preserved) straight to the bound framebuffer.
            val prog = finalProg ?: compile(FINAL_FRAGMENT_SHADER).also { finalProg = it }
            val prevViewport = IntArray(4)
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
            prog.use()
            prog.setSamplerTexIdUniform("uTex", inputTexId, 0)
            prog.setFloatUniform("uVignette", 0f)
            prog.setFloatUniform("uGrain", 0f)
            prog.setFloatUniform("uGrainSeed", 0f)
            prog.setFloatUniform("uGrainFreq", 0f)
            prog.setFloatsUniform("uTexSize", floatArrayOf(w.toFloat(), h.toFloat()))
            prog.setFloatsUniform("uPicRect", pictureRect)
            prog.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            return
        }
        val prog = finalProg ?: compile(FINAL_FRAGMENT_SHADER).also { finalProg = it }
        prog.use()
        prog.setSamplerTexIdUniform("uTex", finished, 0)
        prog.setFloatUniform("uVignette", 0f)
        prog.setFloatUniform("uGrain", 0f)
        prog.setFloatUniform("uGrainSeed", 0f)
        prog.setFloatUniform("uGrainFreq", 0f)
        prog.setFloatsUniform("uTexSize", floatArrayOf(w.toFloat(), h.toFloat()))
        prog.setFloatsUniform("uPicRect", pictureRect)
        prog.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
        }
    }

    fun release() {
        runCatching { detailProg?.delete() }
        runCatching { finalProg?.delete() }
        detailProg = null
        finalProg = null
        runCatching { blur.release() }
        if (fboA != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(fboA), 0) }
        if (texA != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(texA), 0) }
        if (fboB != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(fboB), 0) }
        if (texB != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(texB), 0) }
        fboA = 0
        texA = 0
        wA = 0
        hA = 0
        fboB = 0
        texB = 0
        wB = 0
        hB = 0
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

        private const val DETAIL_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uOrig;
            uniform sampler2D uBlur;
            uniform float uSpread;
            uniform float uGain;
            uniform float uAmount;
            uniform float uMost;
            varying vec2 vTexSamplingCoord;
            vec3 ffTanh(vec3 x) {
                vec3 e2 = exp(clamp(2.0 * x, vec3(-20.0), vec3(20.0)));
                return (e2 - vec3(1.0)) / (e2 + vec3(1.0));
            }
            void main() {
                vec4 src = texture2D(uOrig, vTexSamplingCoord);
                vec3 blurred = texture2D(uBlur, vTexSamplingCoord).rgb;
                vec3 apart = vec3(0.5) + uSpread * (src.rgb - blurred);
                vec3 bent = vec3(0.5) + 0.5 * ffTanh((apart - 0.5) / max(uSpread, 1e-4) * uGain * uAmount / max(uMost, 1e-5));
                vec3 outC = clamp(src.rgb + uMost * (2.0 * bent - 1.0), 0.0, 1.0);
                gl_FragColor = vec4(outC, src.a);
            }
        """

        private const val FINAL_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform float uVignette;
            uniform float uGrain;
            uniform float uGrainSeed;
            uniform float uGrainFreq;
            uniform vec2 uTexSize;
            uniform vec4 uPicRect;
            varying vec2 vTexSamplingCoord;

            vec2 ffGrad(vec2 p, float seed) {
                float h = fract(sin(dot(p, vec2(127.1, 311.7)) + seed) * 43758.5453123);
                float a = h * 6.28318530718;
                return vec2(cos(a), sin(a));
            }
            float ffPerlin(vec2 p, float seed) {
                vec2 i = floor(p);
                vec2 f = fract(p);
                vec2 u = f * f * (3.0 - 2.0 * f);
                float a = dot(ffGrad(i + vec2(0.0, 0.0), seed), f - vec2(0.0, 0.0));
                float b = dot(ffGrad(i + vec2(1.0, 0.0), seed), f - vec2(1.0, 0.0));
                float c = dot(ffGrad(i + vec2(0.0, 1.0), seed), f - vec2(0.0, 1.0));
                float d = dot(ffGrad(i + vec2(1.0, 1.0), seed), f - vec2(1.0, 1.0));
                return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }
            float ffTurbulence(vec2 p, float seed) {
                float v = ffPerlin(p, seed) * 0.8;
                v += ffPerlin(p * 2.0, seed + 31.7) * 0.4;
                return clamp(0.5 + 0.5 * v, 0.0, 1.0);
            }

            void main() {
                vec4 src = texture2D(uTex, vTexSamplingCoord);
                vec3 c = src.rgb;
                if (abs(uVignette) > 1e-4) {
                    vec2 q = (vTexSamplingCoord - uPicRect.xy) / max(uPicRect.zw, vec2(1e-4));
                    float r = length(q - vec2(0.5)) * 1.41421356;
                    float k = clamp((r - 0.28) / (1.0 - 0.28), 0.0, 1.0);
                    k = k * k * (3.0 - 2.0 * k);
                    float dark = uVignette > 0.0 ? 1.0 : 0.0;
                    float most = abs(uVignette) * (dark > 0.5 ? 0.92 : 0.75);
                    float a = clamp(k * most, 0.0, 1.0);
                    c = mix(c, vec3(1.0 - dark), a);
                }
                if (uGrain > 1e-4) {
                    vec2 px = vTexSamplingCoord * uTexSize;
                    vec2 p = px * uGrainFreq;
                    vec3 n = vec3(
                        ffTurbulence(p, uGrainSeed),
                        ffTurbulence(p, uGrainSeed + 101.3),
                        ffTurbulence(p, uGrainSeed + 211.7)
                    );
                    float k = uGrain * 2.2;
                    vec3 s = clamp(n * k + vec3(0.5 - k * 0.5), 0.0, 1.0);
                    vec3 over = mix(
                        2.0 * c * s,
                        1.0 - 2.0 * (1.0 - c) * (1.0 - s),
                        step(vec3(0.5), c)
                    );
                    c = over;
                }
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
            }
        """
    }
}

/**
 * Media3 effect wrapper around [FilmFinishRenderer]: finish layers run after grade and before CSS filter.
 * [pictureRect] = (x, y, w, h) normalized in input texture uv (y-up) of the picture inside its box.
 */
@OptIn(UnstableApi::class)
class FilmFinishGlEffect(
    private val layers: List<FilmFinishSpec>,
    private val pictureRect: FloatArray = floatArrayOf(0f, 0f, 1f, 1f),
    private val stageWidth: Float = 1920f,
    private val stageHeight: Float = 1080f,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val renderer = FilmFinishRenderer()
            private var texW = 1
            private var texH = 1

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                texW = inputWidth.coerceAtLeast(1)
                texH = inputHeight.coerceAtLeast(1)
                return Size(inputWidth, inputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    val u = max(stageWidth, stageHeight) / 1920f
                    renderer.drawFinal(
                        inputTexId = inputTexId,
                        w = texW,
                        h = texH,
                        layers = layers,
                        pictureRect = pictureRect,
                        u = u,
                        timeSec = presentationTimeUs / 1_000_000.0,
                    )
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmFinishGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { renderer.release() }
            }
        }
}
