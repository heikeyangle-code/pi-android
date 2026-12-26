package app.pi.bridge.studio

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin DOM -> GPU bridge for hardware `<video>` composite transforms, clipping,
 * opacity, and W3C CSS filter chains. Kept free of Android UI dependencies so math and
 * parsing stay 100% JVM-testable.
 */
object StudioVideoDomBridge {

    private const val EPS = 1e-4

    data class VideoGpuTransformState(
        val invRow0: FloatArray,
        val invRow1: FloatArray,
        val invRow2: FloatArray,
        val clipRect: FloatArray,
        val colorRow0: FloatArray,
        val colorRow1: FloatArray,
        val colorRow2: FloatArray,
        val hasTransformOrClip: Boolean,
        val hasColorFilter: Boolean,
        val opacity: Float,
        val blurPx: Float,
        val clipRadiusNorm: Float,
    ) {
        companion object {
            val IDENTITY = VideoGpuTransformState(
                invRow0 = floatArrayOf(1f, 0f, 0f, 1f),
                invRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                invRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                clipRect = floatArrayOf(0f, 0f, 1f, 1f),
                colorRow0 = floatArrayOf(1f, 0f, 0f, 0f),
                colorRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                colorRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                hasTransformOrClip = false,
                hasColorFilter = false,
                opacity = 1f,
                blurPx = 0f,
                clipRadiusNorm = 0f,
            )
        }
    }

    internal data class CompiledCssFilter(
        val row0: FloatArray,
        val row1: FloatArray,
        val row2: FloatArray,
        val blurPx: Float,
        val isIdentity: Boolean,
    )

    internal fun invert3x3RowMajor(m: DoubleArray): DoubleArray? {
        if (m.size != 9) return null
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val c00 = e * i - f * h
        val c01 = -(d * i - f * g)
        val c02 = d * h - e * g
        val c10 = -(b * i - c * h)
        val c11 = a * i - c * g
        val c12 = -(a * h - b * g)
        val c20 = b * f - c * e
        val c21 = -(a * f - c * d)
        val c22 = a * e - b * d

        val det = a * c00 + b * c01 + c * c02
        if (!det.isFinite() || abs(det) < 1e-9) return null
        val invDet = 1.0 / det
        val out = doubleArrayOf(
            c00 * invDet, c10 * invDet, c20 * invDet,
            c01 * invDet, c11 * invDet, c21 * invDet,
            c02 * invDet, c12 * invDet, c22 * invDet,
        )
        for (v in out) {
            if (!v.isFinite()) return null
        }
        return out
    }

    private val CSS_FILTER_FN_REGEX = Regex("""([a-z-]+)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
    private val CSS_NUM_UNIT_REGEX = Regex("""^\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?)\s*([a-z%]*)\s*$""", RegexOption.IGNORE_CASE)
    private val INLINE_VIDEO_STYLE_REGEX = Regex(
        """(?:^|[;\s])(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_OPACITY_REGEX = Regex(
        """(?:^|[;\s])opacity\s*:\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?)\s*(%?)""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_BLOCK_VIDEO_EFFECT_REGEX = Regex(
        """(?:^|[;{\s])(?:transform|translate|rotate|scale|filter|clip-path|perspective|border-radius)\s*:""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseCssNumber(raw: String, defaultVal: Double): Double {
        val m = CSS_NUM_UNIT_REGEX.matchEntire(raw) ?: return defaultVal
        val v = m.groupValues[1].toDoubleOrNull() ?: return defaultVal
        if (!v.isFinite()) return defaultVal
        return if (m.groupValues[2] == "%") v / 100.0 else v
    }

    private fun parseCssAngleRad(raw: String): Double {
        val m = CSS_NUM_UNIT_REGEX.matchEntire(raw) ?: return 0.0
        val v = m.groupValues[1].toDoubleOrNull() ?: return 0.0
        if (!v.isFinite()) return 0.0
        return when (m.groupValues[2].lowercase(Locale.US)) {
            "rad" -> v
            "turn" -> v * 2.0 * PI
            "grad" -> v * PI / 200.0
            else -> v * PI / 180.0
        }
    }

    private fun parseCssPx(raw: String): Double {
        val m = CSS_NUM_UNIT_REGEX.matchEntire(raw) ?: return 0.0
        val v = m.groupValues[1].toDoubleOrNull() ?: return 0.0
        if (!v.isFinite()) return 0.0
        return when (m.groupValues[2].lowercase(Locale.US)) {
            "rem" -> v * 16.0
            "px", "" -> v
            else -> v
        }
    }

    /**
     * Left-multiplies 3x4 affine RGB matrix `f` onto accumulator `m`: `m' = f * m`.
     */
    private fun leftMultiply3x4(f: DoubleArray, m: DoubleArray): DoubleArray {
        val out = DoubleArray(12)
        for (r in 0 until 3) {
            val rf = r * 4
            out[rf + 0] = f[rf + 0] * m[0] + f[rf + 1] * m[4] + f[rf + 2] * m[8]
            out[rf + 1] = f[rf + 0] * m[1] + f[rf + 1] * m[5] + f[rf + 2] * m[9]
            out[rf + 2] = f[rf + 0] * m[2] + f[rf + 1] * m[6] + f[rf + 2] * m[10]
            out[rf + 3] = f[rf + 0] * m[3] + f[rf + 1] * m[7] + f[rf + 2] * m[11] + f[rf + 3]
        }
        return out
    }

    private fun saturateMatrix(s: Double): DoubleArray = doubleArrayOf(
        0.2126 + 0.7874 * s, 0.7152 - 0.7152 * s, 0.0722 - 0.0722 * s, 0.0,
        0.2126 - 0.2126 * s, 0.7152 + 0.2848 * s, 0.0722 - 0.0722 * s, 0.0,
        0.2126 - 0.2126 * s, 0.7152 - 0.7152 * s, 0.0722 + 0.9278 * s, 0.0,
    )

    internal fun compileCssFilterChain(filterSpec: String): CompiledCssFilter {
        if (filterSpec.isBlank() || filterSpec.trim().equals("none", ignoreCase = true)) {
            return CompiledCssFilter(
                row0 = floatArrayOf(1f, 0f, 0f, 0f),
                row1 = floatArrayOf(0f, 1f, 0f, 0f),
                row2 = floatArrayOf(0f, 0f, 1f, 0f),
                blurPx = 0f,
                isIdentity = true,
            )
        }
        var m = doubleArrayOf(
            1.0, 0.0, 0.0, 0.0,
            0.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
        )
        var blurPx = 0.0
        for (match in CSS_FILTER_FN_REGEX.findAll(filterSpec)) {
            val name = match.groupValues[1].lowercase(Locale.US)
            val arg = match.groupValues[2].trim()
            val fnMat: DoubleArray? = when (name) {
                "brightness" -> {
                    val b = parseCssNumber(arg, 1.0).coerceAtLeast(0.0)
                    doubleArrayOf(
                        b, 0.0, 0.0, 0.0,
                        0.0, b, 0.0, 0.0,
                        0.0, 0.0, b, 0.0,
                    )
                }
                "contrast" -> {
                    val s = parseCssNumber(arg, 1.0).coerceAtLeast(0.0)
                    val off = 0.5 * (1.0 - s)
                    doubleArrayOf(
                        s, 0.0, 0.0, off,
                        0.0, s, 0.0, off,
                        0.0, 0.0, s, off,
                    )
                }
                "saturate" -> saturateMatrix(parseCssNumber(arg, 1.0).coerceAtLeast(0.0))
                "grayscale" -> {
                    val a = 1.0 - parseCssNumber(arg, 0.0).coerceIn(0.0, 1.0)
                    saturateMatrix(a)
                }
                "sepia" -> {
                    val t = parseCssNumber(arg, 0.0).coerceIn(0.0, 1.0)
                    val u = 1.0 - t
                    doubleArrayOf(
                        0.393 * t + u, 0.769 * t, 0.189 * t, 0.0,
                        0.349 * t, 0.686 * t + u, 0.168 * t, 0.0,
                        0.272 * t, 0.534 * t, 0.131 * t + u, 0.0,
                    )
                }
                "hue-rotate" -> {
                    val rad = parseCssAngleRad(arg)
                    val c = cos(rad)
                    val s = sin(rad)
                    doubleArrayOf(
                        0.213 + 0.787 * c - 0.213 * s, 0.715 - 0.715 * c - 0.715 * s, 0.072 - 0.072 * c + 0.928 * s, 0.0,
                        0.213 - 0.213 * c + 0.143 * s, 0.715 + 0.285 * c + 0.140 * s, 0.072 - 0.072 * c - 0.283 * s, 0.0,
                        0.213 - 0.213 * c - 0.787 * s, 0.715 - 0.715 * c + 0.715 * s, 0.072 + 0.928 * c + 0.072 * s, 0.0,
                    )
                }
                "invert" -> {
                    val t = parseCssNumber(arg, 0.0).coerceIn(0.0, 1.0)
                    val sc = 1.0 - 2.0 * t
                    doubleArrayOf(
                        sc, 0.0, 0.0, t,
                        0.0, sc, 0.0, t,
                        0.0, 0.0, sc, t,
                    )
                }
                "blur" -> {
                    blurPx = (blurPx + parseCssPx(arg).coerceIn(0.0, 64.0)).coerceIn(0.0, 64.0)
                    null
                }
                else -> null
            }
            if (fnMat != null) {
                m = leftMultiply3x4(fnMat, m)
            }
        }
        val colorIdentity =
            abs(m[0] - 1.0) < EPS && abs(m[1]) < EPS && abs(m[2]) < EPS && abs(m[3]) < EPS &&
                abs(m[4]) < EPS && abs(m[5] - 1.0) < EPS && abs(m[6]) < EPS && abs(m[7]) < EPS &&
                abs(m[8]) < EPS && abs(m[9]) < EPS && abs(m[10] - 1.0) < EPS && abs(m[11]) < EPS
        val blurF = blurPx.toFloat()
        return CompiledCssFilter(
            row0 = floatArrayOf(m[0].toFloat(), m[1].toFloat(), m[2].toFloat(), m[3].toFloat()),
            row1 = floatArrayOf(m[4].toFloat(), m[5].toFloat(), m[6].toFloat(), m[7].toFloat()),
            row2 = floatArrayOf(m[8].toFloat(), m[9].toFloat(), m[10].toFloat(), m[11].toFloat()),
            blurPx = blurF,
            isIdentity = colorIdentity && blurF < 0.25f,
        )
    }

    private fun isColorMatrixIdentity(f: CompiledCssFilter): Boolean =
        abs(f.row0[0] - 1f) < EPS.toFloat() && abs(f.row0[1]) < EPS.toFloat() && abs(f.row0[2]) < EPS.toFloat() && abs(f.row0[3]) < EPS.toFloat() &&
            abs(f.row1[0]) < EPS.toFloat() && abs(f.row1[1] - 1f) < EPS.toFloat() && abs(f.row1[2]) < EPS.toFloat() && abs(f.row1[3]) < EPS.toFloat() &&
            abs(f.row2[0]) < EPS.toFloat() && abs(f.row2[1]) < EPS.toFloat() && abs(f.row2[2] - 1f) < EPS.toFloat() && abs(f.row2[3]) < EPS.toFloat()

    /**
     * Parses the compact JS payload format:
     * `h0,h1,h2,h3,h4,h5,h6,h7,h8;opacity;clipL,clipT,clipR,clipB,radPx;filterStr`
     * (or shorthand `I` for exact identity).
     */
    internal fun parseVideoTransformPayload(payload: String?, renderH: Int): VideoGpuTransformState {
        val raw = payload?.trim().orEmpty()
        if (raw.isEmpty() || raw == "I") return VideoGpuTransformState.IDENTITY

        val parts = raw.split(';', limit = 4)
        val hToken = parts.getOrNull(0)?.trim().orEmpty()
        val inv: DoubleArray = if (hToken.isEmpty() || hToken == "I") {
            doubleArrayOf(
                1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            )
        } else {
            val hVals = hToken.split(',')
            if (hVals.size != 9) return VideoGpuTransformState.IDENTITY
            val forward = DoubleArray(9)
            for (k in 0 until 9) {
                val dv = hVals[k].trim().toDoubleOrNull() ?: return VideoGpuTransformState.IDENTITY
                if (!dv.isFinite()) return VideoGpuTransformState.IDENTITY
                forward[k] = dv
            }
            invert3x3RowMajor(forward) ?: doubleArrayOf(
                1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            )
        }

        var opacity = parts.getOrNull(1)?.trim()?.toFloatOrNull()
            ?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f

        var clipL = 0f
        var clipT = 0f
        var clipR = 1f
        var clipB = 1f
        var radPx = 0f
        val clipToken = parts.getOrNull(2)?.trim().orEmpty()
        if (clipToken.isNotEmpty() && clipToken != "I") {
            val cVals = clipToken.split(',')
            if (cVals.size >= 4) {
                val l = cVals[0].trim().toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
                val t = cVals[1].trim().toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
                val r = cVals[2].trim().toFloatOrNull()?.takeIf { it.isFinite() } ?: 1f
                val b = cVals[3].trim().toFloatOrNull()?.takeIf { it.isFinite() } ?: 1f
                clipL = l.coerceIn(0f, 1f)
                clipT = t.coerceIn(0f, 1f)
                clipR = r.coerceIn(0f, 1f)
                clipB = b.coerceIn(0f, 1f)
                if (clipR <= clipL || clipB <= clipT) {
                    opacity = 0f
                }
                if (cVals.size >= 5) {
                    radPx = cVals[4].trim().toFloatOrNull()?.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
                }
            }
        }
        val clipRadiusNorm = (radPx / renderH.coerceAtLeast(1).toFloat()).coerceIn(0f, 0.5f)

        val filterToken = parts.getOrNull(3)?.trim().orEmpty()
        val compiledFilter = compileCssFilterChain(filterToken)
        val hasColorFilter = !isColorMatrixIdentity(compiledFilter)

        val matIdentity =
            abs(inv[0] - 1.0) < EPS && abs(inv[1]) < EPS && abs(inv[2]) < EPS &&
                abs(inv[3]) < EPS && abs(inv[4] - 1.0) < EPS && abs(inv[5]) < EPS &&
                abs(inv[6]) < EPS && abs(inv[7]) < EPS && abs(inv[8] - 1.0) < EPS
        val clipIdentity =
            abs(clipL) < EPS.toFloat() && abs(clipT) < EPS.toFloat() &&
                abs(clipR - 1f) < EPS.toFloat() && abs(clipB - 1f) < EPS.toFloat() &&
                clipRadiusNorm <= EPS.toFloat()
        val hasTransformOrClip = !matIdentity || !clipIdentity || opacity < 0.999f

        return VideoGpuTransformState(
            invRow0 = floatArrayOf(inv[0].toFloat(), inv[1].toFloat(), inv[2].toFloat(), opacity),
            invRow1 = floatArrayOf(inv[3].toFloat(), inv[4].toFloat(), inv[5].toFloat(), compiledFilter.blurPx),
            invRow2 = floatArrayOf(inv[6].toFloat(), inv[7].toFloat(), inv[8].toFloat(), clipRadiusNorm),
            clipRect = floatArrayOf(clipL, clipT, clipR, clipB),
            colorRow0 = compiledFilter.row0,
            colorRow1 = compiledFilter.row1,
            colorRow2 = compiledFilter.row2,
            hasTransformOrClip = hasTransformOrClip,
            hasColorFilter = hasColorFilter,
            opacity = opacity,
            blurPx = compiledFilter.blurPx,
            clipRadiusNorm = clipRadiusNorm,
        )
    }

    private fun hasInlineVideoVisualStyling(style: String): Boolean {
        if (style.isBlank()) return false
        if (INLINE_VIDEO_STYLE_REGEX.containsMatchIn(style)) return true
        val opMatch = INLINE_OPACITY_REGEX.find(style)
        if (opMatch != null) {
            val rawVal = opMatch.groupValues[1].toDoubleOrNull()
            val v = if (rawVal != null && opMatch.groupValues[2] == "%") rawVal / 100.0 else rawVal
            if (v != null && v.isFinite() && v < 0.999) return true
        }
        return false
    }

    /**
     * Returns true when an HTML document with `<video>` tags contains transform/filter/clip-path/
     * border-radius/perspective/opacity styling on a `<video>` (or its ancestor chain) or inside
     * `<style>` blocks, so static Tier 0/1/1.5 shortcuts do not silently drop visual video effects.
     */
    internal fun hasVideoDomVisualStyling(html: String, parsedDoc: Document? = null): Boolean {
        if (!html.contains("<video", ignoreCase = true)) return false
        val doc = parsedDoc ?: runCatching { Jsoup.parse(html) }.getOrNull() ?: return false
        val videos = doc.select("video")
        if (videos.isEmpty()) return false
        for (v in videos) {
            var cur = v
            while (true) {
                val tag = cur.tagName().lowercase(Locale.US)
                if (tag == "html" || tag == "body") break
                if (hasInlineVideoVisualStyling(cur.attr("style"))) return true
                cur = cur.parent() ?: break
            }
        }
        val styles = doc.select("style:not([data-pi-vars=1])")
        for (st in styles) {
            val css = st.data().replace(Regex("""/\*[\s\S]*?\*/"""), "")
            if (STYLE_BLOCK_VIDEO_EFFECT_REGEX.containsMatchIn(css)) {
                return true
            }
        }
        return false
    }
}
