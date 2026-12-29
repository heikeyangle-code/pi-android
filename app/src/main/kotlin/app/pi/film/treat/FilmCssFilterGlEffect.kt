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
import kotlin.math.cos
import kotlin.math.sin

/** One CSS filter function in authored order. */
data class CssFilterFn(
    val name: String,
    val value: Float = 0f,
    val dx: Float = 0f,
    val dy: Float = 0f,
    val blur: Float = 0f,
    val colorArgb: Int = 0xFF000000.toInt(),
)

/**
 * A clip's CSS `filter` chain (W3C Filter Effects Level 1), kept in authored order so
 * brightness/contrast/saturate/hue-rotate/sepia/grayscale/invert/opacity compose as color
 * matrices, while `blur()` and `drop-shadow()` split the chain into real Gaussian passes.
 */
data class FilmCssFilterParsed(
    val chain: List<CssFilterFn> = emptyList(),
) {
    private fun lastValue(name: String, default: Float): Float =
        chain.lastOrNull { it.name == name }?.value ?: default

    val brightness: Float get() = lastValue("brightness", 1f)
    val contrast: Float get() = lastValue("contrast", 1f)
    val saturate: Float get() = lastValue("saturate", 1f)
    val grayscale: Float get() = lastValue("grayscale", 0f)
    val sepia: Float get() = lastValue("sepia", 0f)
    val hueRotateDeg: Float get() = lastValue("hue-rotate", 0f)
    val invert: Float get() = lastValue("invert", 0f)
    val blurPx: Float get() = chain.filter { it.name == "blur" }.sumOf { it.value.toDouble() }.toFloat()

    fun isNoOp(): Boolean = chain.isEmpty()
}

object FilmCssFilterParser {
    private val FILTER_RE = Regex("""(?:^|;)\s*filter\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE)

    fun parse(style: String?): FilmCssFilterParsed {
        if (style.isNullOrBlank()) return FilmCssFilterParsed()
        val raw = FILTER_RE.findAll(style).lastOrNull()?.groupValues?.get(1)?.trim() ?: return FilmCssFilterParsed()
        if (raw.isEmpty() || raw.equals("none", ignoreCase = true)) return FilmCssFilterParsed()
        val fns = splitFunctions(raw) ?: return FilmCssFilterParsed()
        val out = ArrayList<CssFilterFn>(fns.size)
        for ((name, args) in fns) {
            val fn = parseFunction(name, args) ?: return FilmCssFilterParsed()
            out.add(fn)
        }
        return FilmCssFilterParsed(out)
    }

    private fun splitFunctions(raw: String): List<Pair<String, String>>? {
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        while (i < raw.length) {
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length) break
            val nameStart = i
            while (i < raw.length && (raw[i].isLetter() || raw[i] == '-')) i++
            val name = raw.substring(nameStart, i).lowercase()
            if (name.isEmpty()) return null
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length || raw[i] != '(') return null
            var depth = 0
            val argStart = i + 1
            var j = i
            while (j < raw.length) {
                when (raw[j]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                j++
            }
            if (depth != 0 || j >= raw.length) return null
            out.add(name to raw.substring(argStart, j).trim())
            i = j + 1
        }
        return out
    }

    private fun parseFunction(name: String, args: String): CssFilterFn? {
        if (args.isEmpty()) return null
        return when (name) {
            "brightness", "contrast", "saturate" -> {
                val v = parseNumberOrPercent(args) ?: return null
                CssFilterFn(name, value = v.coerceAtLeast(0f))
            }
            "grayscale", "sepia", "invert" -> {
                val v = parseNumberOrPercent(args) ?: return null
                CssFilterFn(name, value = v.coerceIn(0f, 1f))
            }
            "opacity" -> {
                val v = parseNumberOrPercent(args) ?: return null
                CssFilterFn(name, value = v.coerceIn(0f, 1f))
            }
            "hue-rotate" -> {
                val deg = parseAngleDeg(args) ?: return null
                CssFilterFn(name, value = deg)
            }
            "blur" -> {
                val px = parseLengthPx(args) ?: return null
                if (px < 0f) return null
                CssFilterFn(name, value = px)
            }
            "drop-shadow" -> parseDropShadow(args)
            "url" -> return null // filter references to document SVG filters are not part of clip CSS here
            else -> null
        }
    }

    private fun parseNumberOrPercent(raw: String): Float? {
        val t = raw.trim().lowercase()
        if (t.isEmpty()) return null
        return when {
            t.endsWith("%") -> t.dropLast(1).toFloatOrNull()?.div(100f)
            else -> t.toFloatOrNull()
        }
    }

    private fun parseAngleDeg(raw: String): Float? {
        val t = raw.trim().lowercase()
        if (t.isEmpty()) return null
        val (numPart, factor) = when {
            t.endsWith("deg") -> t.dropLast(3) to 1f
            t.endsWith("grad") -> t.dropLast(4) to 0.9f
            t.endsWith("rad") -> t.dropLast(3) to (180.0 / Math.PI).toFloat()
            t.endsWith("turn") -> t.dropLast(4) to 360f
            else -> t to 1f
        }
        return numPart.trim().toFloatOrNull()?.times(factor)
    }

    private fun parseLengthPx(raw: String): Float? {
        val t = raw.trim().lowercase()
        if (t.isEmpty()) return null
        return when {
            t.endsWith("px") -> t.dropLast(2).trim().toFloatOrNull()
            t == "0" -> 0f
            else -> t.toFloatOrNull()
        }
    }

    private fun parseColor(raw: String): Int? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("#")) {
            val hex = t.substring(1).lowercase()
            val expanded = when (hex.length) {
                3, 4 -> hex.map { "$it$it" }.joinToString("")
                6, 8 -> hex
                else -> return null
            }
            val argb = if (expanded.length == 6) "ff$expanded" else expanded.substring(6, 8) + expanded.substring(0, 6)
            return argb.toLongOrNull(16)?.toInt()
        }
        val rgb = Regex("^rgba?\\(\\s*([0-9.]+)\\s*[, ]\\s*([0-9.]+)\\s*[, ]\\s*([0-9.]+)(?:\\s*[,/]\\s*([0-9.]+%?))?\\s*\\)$")
            .matchEntire(t.lowercase())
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
        return runCatching { android.graphics.Color.parseColor(t) }.getOrNull()
    }

    private fun parseDropShadow(args: String): CssFilterFn? {
        // Split top-level whitespace tokens (rgb(...) kept whole).
        val tokens = ArrayList<String>()
        var i = 0
        while (i < args.length) {
            while (i < args.length && args[i].isWhitespace()) i++
            if (i >= args.length) break
            val start = i
            var depth = 0
            while (i < args.length) {
                val ch = args[i]
                if (ch == '(') depth++
                else if (ch == ')') depth--
                else if (ch.isWhitespace() && depth == 0) break
                i++
            }
            tokens.add(args.substring(start, i))
        }
        if (tokens.isEmpty() || tokens.size > 4) return null
        val lengths = ArrayList<Float>()
        var color: Int? = null
        for (tok in tokens) {
            val px = parseLengthPx(tok)
            if (px != null) {
                if (lengths.size >= 3) return null
                lengths.add(px)
            } else {
                val c = parseColor(tok) ?: return null
                if (color != null) return null
                color = c
            }
        }
        if (lengths.size < 2) return null
        val dx = lengths[0]
        val dy = lengths[1]
        val blur = lengths.getOrElse(2) { 0f }
        if (blur < 0f) return null
        return CssFilterFn(
            name = "drop-shadow",
            dx = dx,
            dy = dy,
            blur = blur,
            colorArgb = color ?: 0xFF000000.toInt(),
        )
    }
}

/** 4×5 color matrix (row-major) built from W3C Filter Effects matrices. */
internal object FilmCssFilterMath {
    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )

    fun isIdentity(m: FloatArray): Boolean {
        val id = identity()
        for (i in id.indices) if (kotlin.math.abs(m[i] - id[i]) > 1e-5f) return false
        return true
    }

    fun matrixFor(fn: CssFilterFn): FloatArray? {
        val a = fn.value
        return when (fn.name) {
            "brightness" -> identity().also { for (i in 0..2) it[i * 5 + i] = a }
            "contrast" -> identity().also {
                for (i in 0..2) {
                    it[i * 5 + i] = a
                    it[i * 5 + 4] = 0.5f - 0.5f * a
                }
            }
            "opacity" -> identity().also { it[3 * 5 + 3] = a }
            "invert" -> identity().also {
                for (i in 0..2) {
                    it[i * 5 + i] = 1f - 2f * a
                    it[i * 5 + 4] = a
                }
            }
            "grayscale" -> {
                val k = 1f - a
                floatArrayOf(
                    0.2126f + 0.7874f * k, 0.7152f - 0.7152f * k, 0.0722f - 0.0722f * k, 0f, 0f,
                    0.2126f - 0.2126f * k, 0.7152f + 0.2848f * k, 0.0722f - 0.0722f * k, 0f, 0f,
                    0.2126f - 0.2126f * k, 0.7152f - 0.7152f * k, 0.0722f + 0.9278f * k, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            }
            "sepia" -> {
                val k = 1f - a
                floatArrayOf(
                    0.393f + 0.607f * k, 0.769f - 0.769f * k, 0.189f - 0.189f * k, 0f, 0f,
                    0.349f - 0.349f * k, 0.686f + 0.314f * k, 0.168f - 0.168f * k, 0f, 0f,
                    0.272f - 0.272f * k, 0.534f - 0.534f * k, 0.131f + 0.869f * k, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            }
            "saturate" -> {
                val s = a
                floatArrayOf(
                    0.213f + 0.787f * s, 0.715f - 0.715f * s, 0.072f - 0.072f * s, 0f, 0f,
                    0.213f - 0.213f * s, 0.715f + 0.285f * s, 0.072f - 0.072f * s, 0f, 0f,
                    0.213f - 0.213f * s, 0.715f - 0.715f * s, 0.072f + 0.928f * s, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            }
            "hue-rotate" -> {
                val rad = Math.toRadians(a.toDouble())
                val c = cos(rad).toFloat()
                val s = sin(rad).toFloat()
                floatArrayOf(
                    0.213f + c * 0.787f - s * 0.213f, 0.715f - c * 0.715f - s * 0.715f, 0.072f - c * 0.072f + s * 0.928f, 0f, 0f,
                    0.213f - c * 0.213f + s * 0.143f, 0.715f + c * 0.285f + s * 0.140f, 0.072f - c * 0.072f - s * 0.283f, 0f, 0f,
                    0.213f - c * 0.213f - s * 0.787f, 0.715f - c * 0.715f + s * 0.715f, 0.072f + c * 0.928f + s * 0.072f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            }
            else -> null
        }
    }

    /** Compose two 4×5 matrices: apply [first], then [second]. */
    fun compose(second: FloatArray, first: FloatArray): FloatArray {
        val out = FloatArray(20)
        for (r in 0..3) {
            for (c in 0..3) {
                var sum = 0f
                for (k in 0..3) sum += second[r * 5 + k] * first[k * 5 + c]
                out[r * 5 + c] = sum
            }
            var off = second[r * 5 + 4]
            for (k in 0..3) off += second[r * 5 + k] * first[k * 5 + 4]
            out[r * 5 + 4] = off
        }
        return out
    }

    sealed class Segment {
        data class Matrix(val m: FloatArray) : Segment()
        data class Blur(val sigmaPx: Float) : Segment()
        data class DropShadow(val dxPx: Float, val dyPx: Float, val blurPx: Float, val argb: Int) : Segment()
    }

    fun buildSegments(chain: List<CssFilterFn>): List<Segment> {
        val out = ArrayList<Segment>()
        var cur = identity()
        var hasMatrix = false
        fun flush() {
            if (hasMatrix) {
                if (!isIdentity(cur)) out.add(Segment.Matrix(cur))
                cur = identity()
                hasMatrix = false
            }
        }
        for (fn in chain) {
            when (fn.name) {
                "blur" -> {
                    if (fn.value > 0.01f) {
                        flush()
                        out.add(Segment.Blur(fn.value))
                    }
                }
                "drop-shadow" -> {
                    flush()
                    out.add(Segment.DropShadow(fn.dx, fn.dy, fn.blur, fn.colorArgb))
                }
                else -> {
                    val m = matrixFor(fn) ?: continue
                    cur = compose(m, cur)
                    hasMatrix = true
                }
            }
        }
        flush()
        return out
    }
}

/**
 * W3C CSS filter chain renderer: ordered color-matrix passes composed into one matrix between
 * real Gaussian `blur()` passes (premultiplied alpha, Skia/Blink-style separable Gaussian) and
 * `drop-shadow()` passes (σ = blur/2, straight-alpha over composite).
 * [pxScale] converts CSS px to texture pixels (1 for clip textures, 0.25 for fill's quarter canvas).
 */
@OptIn(UnstableApi::class)
internal class FilmCssFilterRenderer {
    private var matrixProg: GlProgram? = null
    private var premulProg: GlProgram? = null
    private var unpremulProg: GlProgram? = null
    private var shadowProg: GlProgram? = null
    private val blur = app.pi.bridge.studio.StudioSeparableGaussianBlur()

    private var fboA = 0
    private var texA = 0
    private var wA = 0
    private var hA = 0
    private var fboB = 0
    private var texB = 0
    private var wB = 0
    private var hB = 0
    private var toggle = false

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

    private fun drawToFbo(prog: GlProgram, targetFbo: Int, w: Int, h: Int, setup: () -> Unit) {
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

    private fun nextTarget(w: Int, h: Int): Pair<Int, Int>? {
        val t = ensureFbo(!toggle, w, h)
        if (!t.third) return null
        toggle = !toggle
        return t.first to t.second
    }

    private fun matrixPass(inputTexId: Int, w: Int, h: Int, m: FloatArray, toFbo: Boolean): Int {
        val prog = matrixProg ?: compile(MATRIX_FRAGMENT_SHADER).also { matrixProg = it }
        val setup = {
            prog.setSamplerTexIdUniform("uTex", inputTexId, 0)
            prog.setFloatsUniform("uM0", floatArrayOf(m[0], m[5], m[10], m[15]))
            prog.setFloatsUniform("uM1", floatArrayOf(m[1], m[6], m[11], m[16]))
            prog.setFloatsUniform("uM2", floatArrayOf(m[2], m[7], m[12], m[17]))
            prog.setFloatsUniform("uM3", floatArrayOf(m[3], m[8], m[13], m[18]))
            prog.setFloatsUniform("uOff", floatArrayOf(m[4], m[9], m[14], m[19]))
        }
        if (!toFbo) {
            val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
            try {
                GLES20.glDisable(GLES20.GL_BLEND)
                prog.use()
                setup()
                prog.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } finally {
                if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
            }
            return inputTexId
        }
        val target = nextTarget(w, h) ?: return inputTexId
        drawToFbo(prog, target.first, w, h, setup)
        return target.second
    }

    private fun premul(inputTexId: Int, w: Int, h: Int, premultiply: Boolean): Int {
        val prog = if (premultiply) {
            premulProg ?: compile(PREMUL_FRAGMENT_SHADER).also { premulProg = it }
        } else {
            unpremulProg ?: compile(UNPREMUL_FRAGMENT_SHADER).also { unpremulProg = it }
        }
        val target = nextTarget(w, h) ?: return inputTexId
        drawToFbo(prog, target.first, w, h) {
            prog.setSamplerTexIdUniform("uTex", inputTexId, 0)
        }
        return target.second
    }

    private fun blurPremultiplied(inputTexId: Int, w: Int, h: Int, sigmaPx: Float): Int {
        if (sigmaPx < 0.25f) return inputTexId
        val pm = premul(inputTexId, w, h, true)
        val blurred = blur.blurIfNeeded(pm, w, h, sigmaPx)
        return premul(blurred, w, h, false)
    }

    private fun dropShadowPass(inputTexId: Int, w: Int, h: Int, seg: FilmCssFilterMath.Segment.DropShadow, pxScale: Float): Int {
        val sigma = (seg.blurPx * pxScale) / 2f
        val shadowTex = if (sigma >= 0.25f) blur.blurIfNeeded(inputTexId, w, h, sigma) else inputTexId
        val prog = shadowProg ?: compile(SHADOW_FRAGMENT_SHADER).also { shadowProg = it }
        val target = nextTarget(w, h) ?: return inputTexId
        val color = seg.argb
        drawToFbo(prog, target.first, w, h) {
            prog.setSamplerTexIdUniform("uOrig", inputTexId, 0)
            prog.setSamplerTexIdUniform("uShadow", shadowTex, 1)
            prog.setFloatsUniform("uOffset", floatArrayOf((seg.dxPx * pxScale) / w.coerceAtLeast(1), -(seg.dyPx * pxScale) / h.coerceAtLeast(1)))
            prog.setFloatsUniform(
                "uColor",
                floatArrayOf(
                    ((color shr 16) and 0xFF) / 255f,
                    ((color shr 8) and 0xFF) / 255f,
                    (color and 0xFF) / 255f,
                    ((color ushr 24) and 0xFF) / 255f,
                ),
            )
        }
        return target.second
    }

    /** Renders the filter segments over [inputTexId]; returns resulting texture (may be [inputTexId]). */
    fun render(inputTexId: Int, w: Int, h: Int, segments: List<FilmCssFilterMath.Segment>, pxScale: Float = 1f): Int {
        if (segments.isEmpty() || w <= 1 || h <= 1) return inputTexId
        toggle = false
        var cur = inputTexId
        for (seg in segments) {
            cur = when (seg) {
                is FilmCssFilterMath.Segment.Matrix -> matrixPass(cur, w, h, seg.m, toFbo = true)
                is FilmCssFilterMath.Segment.Blur -> blurPremultiplied(cur, w, h, seg.sigmaPx * pxScale)
                is FilmCssFilterMath.Segment.DropShadow -> dropShadowPass(cur, w, h, seg, pxScale)
            }
        }
        return cur
    }

    /** Renders the filter and draws the result into the currently bound framebuffer. */
    fun drawFinal(inputTexId: Int, w: Int, h: Int, segments: List<FilmCssFilterMath.Segment>, pxScale: Float = 1f) {
        if (segments.isEmpty()) {
            matrixPass(inputTexId, w, h, FilmCssFilterMath.identity(), toFbo = false)
            return
        }
        if (segments.size == 1 && segments[0] is FilmCssFilterMath.Segment.Matrix) {
            matrixPass(inputTexId, w, h, (segments[0] as FilmCssFilterMath.Segment.Matrix).m, toFbo = false)
            return
        }
        val finished = render(inputTexId, w, h, segments, pxScale)
        val prog = matrixProg ?: compile(MATRIX_FRAGMENT_SHADER).also { matrixProg = it }
        matrixPass(finished, w, h, FilmCssFilterMath.identity(), toFbo = false)
    }

    fun release() {
        runCatching { matrixProg?.delete() }
        runCatching { premulProg?.delete() }
        runCatching { unpremulProg?.delete() }
        runCatching { shadowProg?.delete() }
        matrixProg = null
        premulProg = null
        unpremulProg = null
        shadowProg = null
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

        private const val MATRIX_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform vec4 uM0;
            uniform vec4 uM1;
            uniform vec4 uM2;
            uniform vec4 uM3;
            uniform vec4 uOff;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 c = texture2D(uTex, vTexSamplingCoord);
                float r = c.r * uM0.x + c.g * uM1.x + c.b * uM2.x + c.a * uM3.x + uOff.x;
                float g = c.r * uM0.y + c.g * uM1.y + c.b * uM2.y + c.a * uM3.y + uOff.y;
                float b = c.r * uM0.z + c.g * uM1.z + c.b * uM2.z + c.a * uM3.z + uOff.z;
                float a = c.r * uM0.w + c.g * uM1.w + c.b * uM2.w + c.a * uM3.w + uOff.w;
                gl_FragColor = vec4(clamp(r, 0.0, 1.0), clamp(g, 0.0, 1.0), clamp(b, 0.0, 1.0), clamp(a, 0.0, 1.0));
            }
        """

        private const val PREMUL_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 c = texture2D(uTex, vTexSamplingCoord);
                gl_FragColor = vec4(c.rgb * c.a, c.a);
            }
        """

        private const val UNPREMUL_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 c = texture2D(uTex, vTexSamplingCoord);
                vec3 rgb = c.a > 1e-5 ? c.rgb / c.a : vec3(0.0);
                gl_FragColor = vec4(clamp(rgb, 0.0, 1.0), c.a);
            }
        """

        private const val SHADOW_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uOrig;
            uniform sampler2D uShadow;
            uniform vec2 uOffset;
            uniform vec4 uColor;
            varying vec2 vTexSamplingCoord;
            void main() {
                vec4 src = texture2D(uOrig, vTexSamplingCoord);
                vec2 suv = vTexSamplingCoord - uOffset;
                float shA = 0.0;
                if (suv.x >= 0.0 && suv.x <= 1.0 && suv.y >= 0.0 && suv.y <= 1.0) {
                    shA = texture2D(uShadow, suv).a;
                }
                shA *= uColor.a;
                float outA = src.a + shA * (1.0 - src.a);
                vec3 outRgb = outA > 1e-5
                    ? (src.rgb * src.a + uColor.rgb * shA * (1.0 - src.a)) / outA
                    : vec3(0.0);
                gl_FragColor = vec4(clamp(outRgb, 0.0, 1.0), clamp(outA, 0.0, 1.0));
            }
        """
    }
}

/** Media3 effect for a clip's CSS `filter` chain (after finish, per SPEC §1). */
@OptIn(UnstableApi::class)
class FilmCssFilterGlEffect(
    private val parsed: FilmCssFilterParsed,
) : GlEffect {

    fun isNoOp(): Boolean = parsed.isNoOp()

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val renderer = FilmCssFilterRenderer()
            private val segments = FilmCssFilterMath.buildSegments(parsed.chain)
            private var texW = 1
            private var texH = 1

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                texW = inputWidth.coerceAtLeast(1)
                texH = inputHeight.coerceAtLeast(1)
                return Size(inputWidth, inputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    renderer.drawFinal(inputTexId, texW, texH, segments, pxScale = 1f)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmCssFilterGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { renderer.release() }
            }
        }
}
