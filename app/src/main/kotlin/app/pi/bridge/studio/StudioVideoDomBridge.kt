package app.pi.bridge.studio

import org.jsoup.nodes.Document
import org.jsoup.Jsoup
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-JVM math & payload compiler bridging DOM `<video>` (and ancestor wrapper) CSS transforms,
 * 3D perspective, `clip-path: inset(...)` / `overflow: hidden` + `border-radius`, `opacity`, and
 * W3C Filter Effects Level 1 chains (`brightness`, `contrast`, `saturate`, `grayscale`, `sepia`,
 * `hue-rotate`, `invert`, `opacity`, `blur`) into single-pass OpenGL ES 2.0 uniforms.
 */
internal object StudioVideoDomBridge {

    private const val EPS = 1e-5
    private val FILTER_FUNC_REGEX = Regex("""([a-z-]+)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
    private val INLINE_VIDEO_STYLE_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_OPACITY_REGEX = Regex(
        """\bopacity\s*:\s*([0-9]*\.?[0-9]+)(%?)""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_BLOCK_VIDEO_EFFECT_REGEX = Regex(
        """(?:\bvideo\b|video-wrap|video-box|video-container|video-stage)[^\{]*\{[^}]*\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|opacity)\s*:""",
        RegexOption.IGNORE_CASE,
    )

    internal data class CompiledCssFilter(
        val row0: FloatArray,
        val row1: FloatArray,
        val row2: FloatArray,
        val blurPx: Float,
        val opacityMul: Float = 1f,
        val isIdentity: Boolean,
    ) {
        companion object {
            val IDENTITY = CompiledCssFilter(
                row0 = floatArrayOf(1f, 0f, 0f, 0f),
                row1 = floatArrayOf(0f, 1f, 0f, 0f),
                row2 = floatArrayOf(0f, 0f, 1f, 0f),
                blurPx = 0f,
                opacityMul = 1f,
                isIdentity = true,
            )
        }
    }

    internal data class VideoGpuTransformState(
        val invRow0: FloatArray, // (h00, h01, h02, opacity)
        val invRow1: FloatArray, // (h10, h11, h12, blurPx)
        val invRow2: FloatArray, // (h20, h21, h22, clipRadiusNorm)
        val clipRect: FloatArray, // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
        val colorRow0: FloatArray, // (m00, m01, m02, t0)
        val colorRow1: FloatArray, // (m10, m11, m12, t1)
        val colorRow2: FloatArray, // (m20, m21, m22, t2)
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

    /**
     * Inverts a row-major 3x3 projective homography matrix `m` (`size == 9`).
     * Returns null if singular (`|det| < 1e-10`).
     */
    internal fun invert3x3RowMajor(m: DoubleArray): DoubleArray? {
        if (m.size != 9) return null
        val a = m[0]
        val b = m[1]
        val c = m[2]
        val d = m[3]
        val e = m[4]
        val f = m[5]
        val g = m[6]
        val h = m[7]
        val i = m[8]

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
        if (!det.isFinite() || abs(det) < 1e-10) return null
        val invDet = 1.0 / det
        val inv = doubleArrayOf(
            c00 * invDet, c10 * invDet, c20 * invDet,
            c01 * invDet, c11 * invDet, c21 * invDet,
            c02 * invDet, c12 * invDet, c22 * invDet,
        )
        // Normalize projective scale so inv[8] == 1 when finite and non-zero
        val w = inv[8]
        if (w.isFinite() && abs(w) > 1e-6) {
            val nw = 1.0 / w
            for (k in 0 until 9) inv[k] *= nw
        }
        return inv
    }

    private fun parseCssNumber(raw: String, defaultVal: Double): Double {
        val s = raw.trim()
        if (s.isEmpty()) return defaultVal
        val isPct = s.endsWith("%")
        val numStr = if (isPct) s.dropLast(1).trim() else s
        val v = numStr.toDoubleOrNull() ?: return defaultVal
        if (!v.isFinite()) return defaultVal
        return if (isPct) v / 100.0 else v
    }

    private fun parseCssAngleRad(raw: String): Double {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return 0.0
        val deg = when {
            s.endsWith("deg") -> s.dropLast(3).trim().toDoubleOrNull() ?: 0.0
            s.endsWith("rad") -> (s.dropLast(3).trim().toDoubleOrNull() ?: 0.0) * (180.0 / PI)
            s.endsWith("grad") -> (s.dropLast(4).trim().toDoubleOrNull() ?: 0.0) * 0.9
            s.endsWith("turn") -> (s.dropLast(4).trim().toDoubleOrNull() ?: 0.0) * 360.0
            else -> s.toDoubleOrNull() ?: 0.0
        }
        if (!deg.isFinite()) return 0.0
        return deg * (PI / 180.0)
    }

    private fun parseCssPx(raw: String): Double {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return 0.0
        val numStr = if (s.endsWith("px")) s.dropLast(2).trim() else s
        val v = numStr.toDoubleOrNull() ?: return 0.0
        return if (v.isFinite() && v > 0.0) v else 0.0
    }

    /**
     * Left-multiplies affine 3x4 RGB color matrix `a` by `b`: `out(rgb) = a(b(rgb))`.
     */
    private fun leftMultiply3x4(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(12)
        for (r in 0 until 3) {
            val ar0 = a[r * 4 + 0]
            val ar1 = a[r * 4 + 1]
            val ar2 = a[r * 4 + 2]
            val art = a[r * 4 + 3]
            out[r * 4 + 0] = ar0 * b[0] + ar1 * b[4] + ar2 * b[8]
            out[r * 4 + 1] = ar0 * b[1] + ar1 * b[5] + ar2 * b[9]
            out[r * 4 + 2] = ar0 * b[2] + ar1 * b[6] + ar2 * b[10]
            out[r * 4 + 3] = ar0 * b[3] + ar1 * b[7] + ar2 * b[11] + art
        }
        return out
    }

    /**
     * Compiles a CSS `filter` string in exact W3C Filter Effects Level 1 left-to-right order into
     * a single 3x4 affine RGB color matrix plus accumulated Gaussian blur radius and opacity factor.
     */
    internal fun compileCssFilterChain(filterStr: String?): CompiledCssFilter {
        if (filterStr.isNullOrBlank() || filterStr.trim().equals("none", ignoreCase = true)) {
            return CompiledCssFilter.IDENTITY
        }
        var m = doubleArrayOf(
            1.0, 0.0, 0.0, 0.0,
            0.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
        )
        var blurPx = 0.0
        var opacityMul = 1.0
        for (match in FILTER_FUNC_REGEX.findAll(filterStr)) {
            val fn = match.groupValues[1].lowercase(Locale.US)
            val arg = match.groupValues[2].trim()
            val fnMat: DoubleArray? = when (fn) {
                "brightness" -> {
                    val v = parseCssNumber(arg, 1.0).coerceIn(0.0, 8.0)
                    doubleArrayOf(
                        v, 0.0, 0.0, 0.0,
                        0.0, v, 0.0, 0.0,
                        0.0, 0.0, v, 0.0,
                    )
                }
                "contrast" -> {
                    val v = parseCssNumber(arg, 1.0).coerceIn(0.0, 8.0)
                    val t = 0.5 * (1.0 - v)
                    doubleArrayOf(
                        v, 0.0, 0.0, t,
                        0.0, v, 0.0, t,
                        0.0, 0.0, v, t,
                    )
                }
                "saturate" -> {
                    val s = parseCssNumber(arg, 1.0).coerceIn(0.0, 8.0)
                    doubleArrayOf(
                        0.2126 + 0.7874 * s, 0.7152 - 0.7152 * s, 0.0722 - 0.0722 * s, 0.0,
                        0.2126 - 0.2126 * s, 0.7152 + 0.2848 * s, 0.0722 - 0.0722 * s, 0.0,
                        0.2126 - 0.2126 * s, 0.7152 - 0.7152 * s, 0.0722 + 0.9278 * s, 0.0,
                    )
                }
                "grayscale" -> {
                    val g = parseCssNumber(arg, 0.0).coerceIn(0.0, 1.0)
                    val s = 1.0 - g
                    doubleArrayOf(
                        0.2126 + 0.7874 * s, 0.7152 - 0.7152 * s, 0.0722 - 0.0722 * s, 0.0,
                        0.2126 - 0.2126 * s, 0.7152 + 0.2848 * s, 0.0722 - 0.0722 * s, 0.0,
                        0.2126 - 0.2126 * s, 0.7152 - 0.7152 * s, 0.0722 + 0.9278 * s, 0.0,
                    )
                }
                "sepia" -> {
                    val t = parseCssNumber(arg, 0.0).coerceIn(0.0, 1.0)
                    val inv = 1.0 - t
                    doubleArrayOf(
                        inv + 0.393 * t, 0.769 * t, 0.189 * t, 0.0,
                        0.349 * t, inv + 0.686 * t, 0.168 * t, 0.0,
                        0.272 * t, 0.534 * t, inv + 0.131 * t, 0.0,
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
                "opacity" -> {
                    opacityMul *= parseCssNumber(arg, 1.0).coerceIn(0.0, 1.0)
                    null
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
        val opF = opacityMul.toFloat().coerceIn(0f, 1f)
        return CompiledCssFilter(
            row0 = floatArrayOf(m[0].toFloat(), m[1].toFloat(), m[2].toFloat(), m[3].toFloat()),
            row1 = floatArrayOf(m[4].toFloat(), m[5].toFloat(), m[6].toFloat(), m[7].toFloat()),
            row2 = floatArrayOf(m[8].toFloat(), m[9].toFloat(), m[10].toFloat(), m[11].toFloat()),
            blurPx = blurF,
            opacityMul = opF,
            isIdentity = colorIdentity && blurF < 0.25f && opF >= 0.999f,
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
        opacity = (opacity * compiledFilter.opacityMul).coerceIn(0f, 1f)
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
    internal fun hasVideoDomVisualStyling(html: String?, parsedDoc: Document? = null): Boolean {
        if (html.isNullOrBlank() || !html.contains("<video", ignoreCase = true)) return false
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
