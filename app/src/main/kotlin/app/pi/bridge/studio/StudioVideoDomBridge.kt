package app.pi.bridge.studio

import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-JVM CSS-to-GPU video compositing bridge compiling DOM `<video>` (and ancestor wrapper)
 * styles into single-pass OpenGL ES 2.0 uniforms:
 * - 3x3 projective homography (`transform`, W3C Level 2 `translate`/`rotate`/`scale`, `perspective`,
 *   `perspective-origin`, `object-fit`/`object-position`, and `backface-visibility: hidden`)
 * - Screen-space `overflow: hidden/clip` intersection + 4-corner independent `border-radius` SDF
 * - Local-space rotated/shaped `clip-path` (`inset`, `xywh`, `rect`, `circle`, `ellipse`, `polygon` <= 8 verts)
 * - W3C Filter Effects Level 1 (`brightness`, `contrast`, `saturate`, `grayscale`, `sepia`,
 *   `hue-rotate`, `invert`, `opacity`, `blur`) with LRU compilation cache
 * - 2-stop `mask-image` (`linear-gradient` / `radial-gradient`) feathering
 * - W3C separable `mix-blend-mode` compositing against the video backdrop color (`uVideoBgAndMeta.rgb`)
 */
internal object StudioVideoDomBridge {

    private const val EPS = 1e-5
    private const val FILTER_CACHE_MAX = 32
    internal const val MAX_POLYGON_VERTICES = 8

    internal const val SHAPE_NONE = 0
    internal const val SHAPE_ROUNDED_RECT = 1
    internal const val SHAPE_ELLIPSE = 2
    internal const val SHAPE_POLYGON = 3

    internal const val MASK_NONE = 0
    internal const val MASK_LINEAR = 1
    internal const val MASK_RADIAL = 2

    private val FILTER_FUNC_REGEX = Regex("""([a-z-]+)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)
    private val INLINE_VIDEO_STYLE_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|backface-visibility|mix-blend-mode|mask-image|-webkit-mask-image|overflow)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_OPACITY_REGEX = Regex(
        """\bopacity\s*:\s*([0-9]*\.?[0-9]+)(%?)""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_BLOCK_VIDEO_EFFECT_REGEX = Regex(
        """(?:\bvideo\b|video-wrap|video-box|video-container|video-stage|\.vw\b)[^\{]*\{[^}]*\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|backface-visibility|mix-blend-mode|mask-image|-webkit-mask-image|opacity)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_RULE_REGEX = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val CSS_VIDEO_EFFECT_PROP_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|backface-visibility|mix-blend-mode|mask-image|-webkit-mask-image|opacity|animation(?:-name)?|transition)\s*:""",
        RegexOption.IGNORE_CASE,
    )

    private val filterCacheLock = Any()
    private val filterCache = object : LinkedHashMap<String, CompiledCssFilter>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompiledCssFilter>?): Boolean =
            size > FILTER_CACHE_MAX
    }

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
        var invRow0: FloatArray,      // (h00, h01, h02, opacity)
        var invRow1: FloatArray,      // (h10, h11, h12, blurPx)
        var invRow2: FloatArray,      // (h20, h21, h22, blendMode)
        var clipRect: FloatArray,     // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
        var clipRadii: FloatArray,    // (rTR, rBR, rTL, rBL) normalized by renderH (IQ sdRoundedBox order)
        var clipLocal0: FloatArray,   // (La, Lb, Lc, Ld) 2x2 local inverse of nearest shaped/rotated clip node
        var clipLocal1: FloatArray,   // (Le, Lf, shapeType, shapeAspect)
        var clipShape: FloatArray,    // rect:(l,t,r,b) | ellipse:(cx,cy,rx,ry) | poly:(count,0,0,0)
        var clipShapeRadii: FloatArray, // local rounded-rect 4 corners (rTR, rBR, rTL, rBL) normalized by clipBoxH
        var polyPts: FloatArray,      // 16 floats = 8 (x,y) vertices packed into 4 vec4s
        var mask0: FloatArray,        // (maskType, dx/cx, dy/cy, s0/r0)
        var mask1: FloatArray,        // (s1/r1, a0, a1, 0)
        var colorRow0: FloatArray,    // (m00, m01, m02, t0)
        var colorRow1: FloatArray,    // (m10, m11, m12, t1)
        var colorRow2: FloatArray,    // (m20, m21, m22, t2)
        var hasTransformOrClip: Boolean,
        var hasColorFilter: Boolean,
        var opacity: Float,
        var blurPx: Float,
        var blendMode: Int,
        var shapeType: Int,
        var maskType: Int,
    ) {
        companion object {
            val IDENTITY = VideoGpuTransformState(
                invRow0 = floatArrayOf(1f, 0f, 0f, 1f),
                invRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                invRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                clipRect = floatArrayOf(0f, 0f, 1f, 1f),
                clipRadii = floatArrayOf(0f, 0f, 0f, 0f),
                clipLocal0 = floatArrayOf(1f, 0f, 0f, 1f),
                clipLocal1 = floatArrayOf(0f, 0f, 0f, 1f),
                clipShape = floatArrayOf(0f, 0f, 1f, 1f),
                clipShapeRadii = floatArrayOf(0f, 0f, 0f, 0f),
                polyPts = FloatArray(MAX_POLYGON_VERTICES * 2),
                mask0 = floatArrayOf(0f, 0f, 0f, 0f),
                mask1 = floatArrayOf(1f, 1f, 1f, 0f),
                colorRow0 = floatArrayOf(1f, 0f, 0f, 0f),
                colorRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                colorRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                hasTransformOrClip = false,
                hasColorFilter = false,
                opacity = 1f,
                blurPx = 0f,
                blendMode = 0,
                shapeType = SHAPE_NONE,
                maskType = MASK_NONE,
            )

            /** Allocates an independent mutable state instance for in-place [parseVideoTransformPayloadInto] reuse. */
            internal fun mutableIdentity(): VideoGpuTransformState = VideoGpuTransformState(
                invRow0 = floatArrayOf(1f, 0f, 0f, 1f),
                invRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                invRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                clipRect = floatArrayOf(0f, 0f, 1f, 1f),
                clipRadii = floatArrayOf(0f, 0f, 0f, 0f),
                clipLocal0 = floatArrayOf(1f, 0f, 0f, 1f),
                clipLocal1 = floatArrayOf(0f, 0f, 0f, 1f),
                clipShape = floatArrayOf(0f, 0f, 1f, 1f),
                clipShapeRadii = floatArrayOf(0f, 0f, 0f, 0f),
                polyPts = FloatArray(MAX_POLYGON_VERTICES * 2),
                mask0 = floatArrayOf(0f, 0f, 0f, 0f),
                mask1 = floatArrayOf(1f, 1f, 1f, 0f),
                colorRow0 = floatArrayOf(1f, 0f, 0f, 0f),
                colorRow1 = floatArrayOf(0f, 1f, 0f, 0f),
                colorRow2 = floatArrayOf(0f, 0f, 1f, 0f),
                hasTransformOrClip = false,
                hasColorFilter = false,
                opacity = 1f,
                blurPx = 0f,
                blendMode = 0,
                shapeType = SHAPE_NONE,
                maskType = MASK_NONE,
            )
        }
    }

    internal fun determinant3x3RowMajor(m: DoubleArray): Double {
        if (m.size != 9) return 0.0
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = -(m[3] * m[8] - m[5] * m[6])
        val c02 = m[3] * m[7] - m[4] * m[6]
        return m[0] * c00 + m[1] * c01 + m[2] * c02
    }

    /**
     * Inverts a row-major 3x3 projective homography matrix `m` (`size == 9`).
     * Returns null if singular (`|det| < 1e-10`).
     */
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
        if (!det.isFinite() || abs(det) < 1e-10) return null
        val invDet = 1.0 / det
        val inv = doubleArrayOf(
            c00 * invDet, c10 * invDet, c20 * invDet,
            c01 * invDet, c11 * invDet, c21 * invDet,
            c02 * invDet, c12 * invDet, c22 * invDet,
        )
        // Normalize projective scale while preserving sign of w so validW stays consistent.
        val w = inv[8]
        if (w.isFinite() && abs(w) > 1e-6) {
            val nw = 1.0 / abs(w)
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
     * Results are cached in a 32-entry LRU map to eliminate per-frame regex parsing on static filters.
     */
    internal fun compileCssFilterChain(filterStr: String?): CompiledCssFilter {
        val trimmed = filterStr?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) {
            return CompiledCssFilter.IDENTITY
        }
        synchronized(filterCacheLock) {
            filterCache[trimmed]?.let { return it }
        }
        var m = doubleArrayOf(
            1.0, 0.0, 0.0, 0.0,
            0.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
        )
        var blurPx = 0.0
        var opacityMul = 1.0
        for (match in FILTER_FUNC_REGEX.findAll(trimmed)) {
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
        val compiled = CompiledCssFilter(
            row0 = floatArrayOf(m[0].toFloat(), m[1].toFloat(), m[2].toFloat(), m[3].toFloat()),
            row1 = floatArrayOf(m[4].toFloat(), m[5].toFloat(), m[6].toFloat(), m[7].toFloat()),
            row2 = floatArrayOf(m[8].toFloat(), m[9].toFloat(), m[10].toFloat(), m[11].toFloat()),
            blurPx = blurF,
            opacityMul = opF,
            isIdentity = colorIdentity && blurF < 0.25f && opF >= 0.999f,
        )
        synchronized(filterCacheLock) {
            filterCache[trimmed] = compiled
        }
        return compiled
    }

    private fun isColorMatrixIdentity(f: CompiledCssFilter): Boolean =
        abs(f.row0[0] - 1f) < EPS.toFloat() && abs(f.row0[1]) < EPS.toFloat() && abs(f.row0[2]) < EPS.toFloat() && abs(f.row0[3]) < EPS.toFloat() &&
            abs(f.row1[0]) < EPS.toFloat() && abs(f.row1[1] - 1f) < EPS.toFloat() && abs(f.row1[2]) < EPS.toFloat() && abs(f.row1[3]) < EPS.toFloat() &&
            abs(f.row2[0]) < EPS.toFloat() && abs(f.row2[1]) < EPS.toFloat() && abs(f.row2[2] - 1f) < EPS.toFloat() && abs(f.row2[3]) < EPS.toFloat()

    private fun parseFloatSafe(raw: String?, defaultVal: Float): Float =
        raw?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() } ?: defaultVal

    /**
     * Parses the compact tilde-delimited JS payload format (safe inside `;`-delimited `|VB:` batches):
     * `H~opacity[b]~clipRect~clipRadii~localShape~mask~blend~filterStr`
     * (or shorthand `I` for exact identity).
     */
    internal fun parseVideoTransformPayload(payload: String?, renderH: Int): VideoGpuTransformState =
        parseVideoTransformPayloadInto(payload, renderH, VideoGpuTransformState.mutableIdentity())

    /**
     * Allocation-free (steady-state) variant of [parseVideoTransformPayload]: parses into the
     * reusable [out] state so per-frame video-fx updates do not allocate FloatArrays.
     */
    internal fun parseVideoTransformPayloadInto(
        payload: String?,
        renderH: Int,
        out: VideoGpuTransformState,
    ): VideoGpuTransformState {
        val raw = payload?.trim().orEmpty()
        if (raw.isEmpty() || raw == "I") {
            out.invRow0[0] = 1f; out.invRow0[1] = 0f; out.invRow0[2] = 0f; out.invRow0[3] = 1f
            out.invRow1[0] = 0f; out.invRow1[1] = 1f; out.invRow1[2] = 0f; out.invRow1[3] = 0f
            out.invRow2[0] = 0f; out.invRow2[1] = 0f; out.invRow2[2] = 1f; out.invRow2[3] = 0f
            out.clipRect[0] = 0f; out.clipRect[1] = 0f; out.clipRect[2] = 1f; out.clipRect[3] = 1f
            out.clipRadii[0] = 0f; out.clipRadii[1] = 0f; out.clipRadii[2] = 0f; out.clipRadii[3] = 0f
            out.clipLocal0[0] = 1f; out.clipLocal0[1] = 0f; out.clipLocal0[2] = 0f; out.clipLocal0[3] = 1f
            out.clipLocal1[0] = 0f; out.clipLocal1[1] = 0f; out.clipLocal1[2] = 0f; out.clipLocal1[3] = 1f
            out.clipShape[0] = 0f; out.clipShape[1] = 0f; out.clipShape[2] = 1f; out.clipShape[3] = 1f
            out.clipShapeRadii[0] = 0f; out.clipShapeRadii[1] = 0f; out.clipShapeRadii[2] = 0f; out.clipShapeRadii[3] = 0f
            out.mask0[0] = 0f; out.mask0[1] = 0f; out.mask0[2] = 0f; out.mask0[3] = 0f
            out.mask1[0] = 1f; out.mask1[1] = 1f; out.mask1[2] = 1f; out.mask1[3] = 0f
            out.colorRow0[0] = 1f; out.colorRow0[1] = 0f; out.colorRow0[2] = 0f; out.colorRow0[3] = 0f
            out.colorRow1[0] = 0f; out.colorRow1[1] = 1f; out.colorRow1[2] = 0f; out.colorRow1[3] = 0f
            out.colorRow2[0] = 0f; out.colorRow2[1] = 0f; out.colorRow2[2] = 1f; out.colorRow2[3] = 0f
            out.hasTransformOrClip = false
            out.hasColorFilter = false
            out.opacity = 1f
            out.blurPx = 0f
            out.blendMode = 0
            out.shapeType = SHAPE_NONE
            out.maskType = MASK_NONE
            return out
        }

        val parts = raw.split('~', limit = 8)
        val hToken = parts.getOrNull(0)?.trim().orEmpty()
        var forwardDet = 1.0
        var singularMatrix = false
        var inv0 = 1.0; var inv1 = 0.0; var inv2 = 0.0
        var inv3 = 0.0; var inv4 = 1.0; var inv5 = 0.0
        var inv6 = 0.0; var inv7 = 0.0; var inv8 = 1.0
        if (hToken.isNotEmpty() && hToken != "I") {
            val hVals = hToken.split(',')
            if (hVals.size != 9) return copyIdentityInto(out)
            val a = hVals[0].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val b = hVals[1].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val c = hVals[2].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val d = hVals[3].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val e = hVals[4].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val f = hVals[5].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val g = hVals[6].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val h = hVals[7].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            val i = hVals[8].trim().toDoubleOrNull() ?: return copyIdentityInto(out)
            if (!a.isFinite() || !b.isFinite() || !c.isFinite() || !d.isFinite() || !e.isFinite() ||
                !f.isFinite() || !g.isFinite() || !h.isFinite() || !i.isFinite()
            ) {
                return copyIdentityInto(out)
            }
            forwardDet = a * (e * i - f * h) + b * (-(d * i - f * g)) + c * (d * h - e * g)
            val c00 = e * i - f * h
            val c01 = -(d * i - f * g)
            val c02 = d * h - e * g
            val c10 = -(b * i - c * h)
            val c11 = a * i - c * g
            val c12 = -(a * h - b * g)
            val c20 = b * f - c * e
            val c21 = -(a * f - c * d)
            val c22 = a * e - b * d
            if (forwardDet.isFinite() && abs(forwardDet) >= 1e-10) {
                val invDet = 1.0 / forwardDet
                inv0 = c00 * invDet; inv1 = c10 * invDet; inv2 = c20 * invDet
                inv3 = c01 * invDet; inv4 = c11 * invDet; inv5 = c21 * invDet
                inv6 = c02 * invDet; inv7 = c12 * invDet; inv8 = c22 * invDet
                if (inv8.isFinite() && abs(inv8) > 1e-6) {
                    val nw = 1.0 / abs(inv8)
                    inv0 *= nw; inv1 *= nw; inv2 *= nw
                    inv3 *= nw; inv4 *= nw; inv5 *= nw
                    inv6 *= nw; inv7 *= nw; inv8 *= nw
                }
            } else {
                // Degenerate/collapsed transform (e.g. scale(0), scaleY(0), rotateY(90deg)):
                // must render invisible instead of flashing full-screen at identity!
                singularMatrix = true
                inv0 = 1.0; inv1 = 0.0; inv2 = 0.0
                inv3 = 0.0; inv4 = 1.0; inv5 = 0.0
                inv6 = 0.0; inv7 = 0.0; inv8 = 1.0
            }
        }

        val opRaw = parts.getOrNull(1)?.trim().orEmpty()
        val backfaceHidden = opRaw.endsWith("b")
        val opStr = if (backfaceHidden) opRaw.dropLast(1) else opRaw
        var opacity = parseFloatSafe(opStr, 1f).coerceIn(0f, 1f)
        // Exact 3D backface-visibility: hidden check and collapsed/singular matrix hide.
        if (singularMatrix || (backfaceHidden && forwardDet <= 1e-10)) {
            opacity = 0f
        }

        // Screen-space overflow:hidden intersection rect
        var clipL = 0f; var clipT = 0f; var clipR = 1f; var clipB = 1f
        val clipToken = parts.getOrNull(2)?.trim().orEmpty()
        if (clipToken.isNotEmpty() && clipToken != "I") {
            val cVals = clipToken.split(',')
            if (cVals.size >= 4) {
                clipL = parseFloatSafe(cVals[0], 0f).coerceIn(0f, 1f)
                clipT = parseFloatSafe(cVals[1], 0f).coerceIn(0f, 1f)
                clipR = parseFloatSafe(cVals[2], 1f).coerceIn(0f, 1f)
                clipB = parseFloatSafe(cVals[3], 1f).coerceIn(0f, 1f)
                if (clipR <= clipL || clipB <= clipT) opacity = 0f
            }
        }

        // 4 independent corner radii (TL, TR, BR, BL in px -> IQ order TR, BR, TL, BL normalized by renderH)
        val safeH = renderH.coerceAtLeast(1).toFloat()
        var rTL = 0f; var rTR = 0f; var rBR = 0f; var rBL = 0f
        val radToken = parts.getOrNull(3)?.trim().orEmpty()
        if (radToken.isNotEmpty() && radToken != "I") {
            val rVals = radToken.split(',')
            if (rVals.size >= 4) {
                rTL = (parseFloatSafe(rVals[0], 0f).coerceAtLeast(0f) / safeH).coerceIn(0f, 0.5f)
                rTR = (parseFloatSafe(rVals[1], 0f).coerceAtLeast(0f) / safeH).coerceIn(0f, 0.5f)
                rBR = (parseFloatSafe(rVals[2], 0f).coerceAtLeast(0f) / safeH).coerceIn(0f, 0.5f)
                rBL = (parseFloatSafe(rVals[3], 0f).coerceAtLeast(0f) / safeH).coerceIn(0f, 0.5f)
            } else if (rVals.size == 1) {
                val u = (parseFloatSafe(rVals[0], 0f).coerceAtLeast(0f) / safeH).coerceIn(0f, 0.5f)
                rTL = u; rTR = u; rBR = u; rBL = u
            }
        }

        // Local-space clip shape (immune to rotation/3D bounding-box inflation)
        var shapeType = SHAPE_NONE
        out.clipLocal0[0] = 1f; out.clipLocal0[1] = 0f; out.clipLocal0[2] = 0f; out.clipLocal0[3] = 1f
        out.clipLocal1[0] = 0f; out.clipLocal1[1] = 0f; out.clipLocal1[2] = 0f; out.clipLocal1[3] = 1f
        out.clipShape[0] = 0f; out.clipShape[1] = 0f; out.clipShape[2] = 1f; out.clipShape[3] = 1f
        out.clipShapeRadii[0] = 0f; out.clipShapeRadii[1] = 0f; out.clipShapeRadii[2] = 0f; out.clipShapeRadii[3] = 0f
        val shapeToken = parts.getOrNull(4)?.trim().orEmpty()
        if (shapeToken.length >= 2 && shapeToken[1] == ':') {
            val kind = shapeToken[0]
            val sv = shapeToken.substring(2).split(',')
            if (sv.size >= 7) {
                out.clipLocal0[0] = parseFloatSafe(sv[0], 1f)
                out.clipLocal0[1] = parseFloatSafe(sv[1], 0f)
                out.clipLocal0[2] = parseFloatSafe(sv[2], 0f)
                out.clipLocal0[3] = parseFloatSafe(sv[3], 1f)
                out.clipLocal1[0] = parseFloatSafe(sv[4], 0f)
                out.clipLocal1[1] = parseFloatSafe(sv[5], 0f)
                val shapeAspect = parseFloatSafe(sv[6], 1f).coerceIn(0.05f, 20f)
                when (kind) {
                    'R' -> if (sv.size >= 15) {
                        shapeType = SHAPE_ROUNDED_RECT
                        out.clipShape[0] = parseFloatSafe(sv[7], 0f)
                        out.clipShape[1] = parseFloatSafe(sv[8], 0f)
                        out.clipShape[2] = parseFloatSafe(sv[9], 1f)
                        out.clipShape[3] = parseFloatSafe(sv[10], 1f)
                        out.clipShapeRadii[0] = parseFloatSafe(sv[12], 0f).coerceIn(0f, 0.5f)
                        out.clipShapeRadii[1] = parseFloatSafe(sv[13], 0f).coerceIn(0f, 0.5f)
                        out.clipShapeRadii[2] = parseFloatSafe(sv[11], 0f).coerceIn(0f, 0.5f)
                        out.clipShapeRadii[3] = parseFloatSafe(sv[14], 0f).coerceIn(0f, 0.5f)
                    }
                    'C' -> if (sv.size >= 11) {
                        shapeType = SHAPE_ELLIPSE
                        out.clipShape[0] = parseFloatSafe(sv[7], 0.5f)
                        out.clipShape[1] = parseFloatSafe(sv[8], 0.5f)
                        out.clipShape[2] = parseFloatSafe(sv[9], 0.5f).coerceAtLeast(0.0001f)
                        out.clipShape[3] = parseFloatSafe(sv[10], 0.5f).coerceAtLeast(0.0001f)
                    }
                    'P' -> {
                        val vCount = ((sv.size - 7) / 2).coerceIn(0, MAX_POLYGON_VERTICES)
                        if (vCount >= 3) {
                            shapeType = SHAPE_POLYGON
                            out.clipShape[0] = vCount.toFloat()
                            for (vi in 0 until vCount) {
                                out.polyPts[vi * 2] = parseFloatSafe(sv[7 + vi * 2], 0f)
                                out.polyPts[vi * 2 + 1] = parseFloatSafe(sv[8 + vi * 2], 0f)
                            }
                            for (vi in vCount until MAX_POLYGON_VERTICES) {
                                out.polyPts[vi * 2] = out.polyPts[0]
                                out.polyPts[vi * 2 + 1] = out.polyPts[1]
                            }
                        }
                    }
                }
                out.clipLocal1[2] = shapeType.toFloat()
                out.clipLocal1[3] = shapeAspect
            }
        }

        // 2-stop gradient mask (linear or radial)
        var maskType = MASK_NONE
        out.mask0[0] = 0f; out.mask0[1] = 0f; out.mask0[2] = 0f; out.mask0[3] = 0f
        out.mask1[0] = 1f; out.mask1[1] = 1f; out.mask1[2] = 1f; out.mask1[3] = 0f
        val maskToken = parts.getOrNull(5)?.trim().orEmpty()
        if (maskToken.length >= 2 && maskToken[1] == ':') {
            val mk = maskToken[0]
            val mv = maskToken.substring(2).split(',')
            if (mv.size >= 6) {
                maskType = when (mk) {
                    'L' -> MASK_LINEAR
                    'R' -> MASK_RADIAL
                    else -> MASK_NONE
                }
                if (maskType != MASK_NONE) {
                    out.mask0[0] = maskType.toFloat()
                    out.mask0[1] = parseFloatSafe(mv[0], 0f)
                    out.mask0[2] = parseFloatSafe(mv[1], 1f)
                    out.mask0[3] = parseFloatSafe(mv[2], 0f)
                    out.mask1[0] = parseFloatSafe(mv[3], 1f)
                    out.mask1[1] = parseFloatSafe(mv[4], 1f).coerceIn(0f, 1f)
                    out.mask1[2] = parseFloatSafe(mv[5], 0f).coerceIn(0f, 1f)
                }
            }
        }

        // Separable mix-blend-mode against backdrop color uVideoBgAndMeta.rgb
        val blendMode = parts.getOrNull(6)?.trim()?.toIntOrNull()?.coerceIn(0, 11) ?: 0

        val filterToken = parts.getOrNull(7)?.trim().orEmpty()
        val compiledFilter = compileCssFilterChain(filterToken)
        opacity = (opacity * compiledFilter.opacityMul).coerceIn(0f, 1f)
        val hasColorFilter = !isColorMatrixIdentity(compiledFilter)

        val matIdentity =
            abs(inv0 - 1.0) < EPS && abs(inv1) < EPS && abs(inv2) < EPS &&
                abs(inv3) < EPS && abs(inv4 - 1.0) < EPS && abs(inv5) < EPS &&
                abs(inv6) < EPS && abs(inv7) < EPS && abs(inv8 - 1.0) < EPS
        val clipIdentity =
            abs(clipL) < EPS.toFloat() && abs(clipT) < EPS.toFloat() &&
                abs(clipR - 1f) < EPS.toFloat() && abs(clipB - 1f) < EPS.toFloat() &&
                rTL <= EPS.toFloat() && rTR <= EPS.toFloat() &&
                rBR <= EPS.toFloat() && rBL <= EPS.toFloat() &&
                shapeType == SHAPE_NONE
        val hasTransformOrClip =
            !matIdentity || !clipIdentity || opacity < 0.999f || maskType != MASK_NONE || blendMode != 0

        out.invRow0[0] = inv0.toFloat(); out.invRow0[1] = inv1.toFloat()
        out.invRow0[2] = inv2.toFloat(); out.invRow0[3] = opacity
        out.invRow1[0] = inv3.toFloat(); out.invRow1[1] = inv4.toFloat()
        out.invRow1[2] = inv5.toFloat(); out.invRow1[3] = compiledFilter.blurPx
        out.invRow2[0] = inv6.toFloat(); out.invRow2[1] = inv7.toFloat()
        out.invRow2[2] = inv8.toFloat(); out.invRow2[3] = blendMode.toFloat()
        out.clipRect[0] = clipL; out.clipRect[1] = clipT; out.clipRect[2] = clipR; out.clipRect[3] = clipB
        out.clipRadii[0] = rTR; out.clipRadii[1] = rBR; out.clipRadii[2] = rTL; out.clipRadii[3] = rBL
        for (ci in 0 until 4) {
            out.colorRow0[ci] = compiledFilter.row0[ci]
            out.colorRow1[ci] = compiledFilter.row1[ci]
            out.colorRow2[ci] = compiledFilter.row2[ci]
        }
        out.hasTransformOrClip = hasTransformOrClip
        out.hasColorFilter = hasColorFilter
        out.opacity = opacity
        out.blurPx = compiledFilter.blurPx
        out.blendMode = blendMode
        out.shapeType = shapeType
        out.maskType = maskType
        return out
    }

    private fun copyIdentityInto(out: VideoGpuTransformState): VideoGpuTransformState =
        parseVideoTransformPayloadInto("", 1, out)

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
     * Returns true when an HTML document with `<video>` tags contains visual CSS styling on a
     * `<video>` (or its ancestor chain) or inside `<style>` blocks, preventing static Tier 0/1/1.5
     * shortcuts from silently swallowing video-layer effects.
     */
    internal fun hasVideoDomVisualStyling(html: String?, parsedDoc: Document? = null): Boolean {
        if (html.isNullOrBlank() || !html.contains("<video", ignoreCase = true)) return false
        val doc = parsedDoc ?: runCatching { Jsoup.parse(html) }.getOrNull() ?: return false
        val videos = doc.select("video")
        if (videos.isEmpty()) return false
        val chainTokens = HashSet<String>()
        for (v in videos) {
            var cur = v
            while (true) {
                val tag = cur.tagName().lowercase(Locale.US)
                if (tag == "html" || tag == "body") break
                if (hasInlineVideoVisualStyling(cur.attr("style"))) return true
                val id = cur.id().trim()
                if (id.isNotEmpty()) chainTokens.add("#$id".lowercase(Locale.US))
                for (cls in cur.classNames()) {
                    val trimmedCls = cls.trim()
                    if (trimmedCls.isNotEmpty()) chainTokens.add(".$trimmedCls".lowercase(Locale.US))
                }
                cur = cur.parent() ?: break
            }
        }
        val styles = doc.select("style:not([data-pi-vars=1])")
        for (st in styles) {
            val css = st.data().replace(Regex("""/\*[\s\S]*?\*/"""), "")
            if (STYLE_BLOCK_VIDEO_EFFECT_REGEX.containsMatchIn(css)) {
                return true
            }
            if (chainTokens.isNotEmpty()) {
                for (m in STYLE_RULE_REGEX.findAll(css)) {
                    val sel = m.groupValues[1].lowercase(Locale.US)
                    val body = m.groupValues[2]
                    if (!CSS_VIDEO_EFFECT_PROP_REGEX.containsMatchIn(body)) continue
                    if (chainTokens.any { tok ->
                        val idx = sel.indexOf(tok)
                        if (idx < 0) return@any false
                        val after = idx + tok.length
                        after >= sel.length || !(sel[after].isLetterOrDigit() || sel[after] == '-' || sel[after] == '_')
                    }) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Immutable, thread-safe per-video DOM CSS FX lookup table produced by a fast pure-JS
     * pre-sample pass when 2+ `<video>` clips overlap in Media3's multi-track compositor.
     * Each clip's per-clip GL effect reads from this table lock-free on its Media3 GL thread,
     * completely decoupling per-video CSS compositing from the single live WebView.
     */
    internal class MultiVideoDomFxTable(
        val fps: Int,
        val startOffsetMs: Long,
        val frameCount: Int,
        private val byId: Map<String, Array<VideoGpuTransformState>>,
        private val byIndex: List<Array<VideoGpuTransformState>>,
        val hasAnyFx: Boolean,
    ) {
        fun lookup(clipId: String?, clipIndex: Int, timelineMs: Long): VideoGpuTransformState {
            if (frameCount <= 0) return VideoGpuTransformState.IDENTITY
            val frames = (clipId?.takeIf { it.isNotEmpty() }?.let { byId[it] })
                ?: byIndex.getOrNull(clipIndex)
                ?: return VideoGpuTransformState.IDENTITY
            if (frames.isEmpty()) return VideoGpuTransformState.IDENTITY
            val relMs = (timelineMs - startOffsetMs).coerceAtLeast(0L)
            val idx = ((relMs * fps.coerceIn(1, 120) + 500L) / 1000L).toInt().coerceIn(0, frames.size - 1)
            return frames[idx]
        }

        fun clipHasAnyFx(clipId: String?, clipIndex: Int): Boolean {
            val frames = (clipId?.takeIf { it.isNotEmpty() }?.let { byId[it] })
                ?: byIndex.getOrNull(clipIndex)
                ?: return false
            return frames.any { it.hasTransformOrClip || it.hasColorFilter || it.blurPx >= 0.25f }
        }
    }

    /**
     * Parses the compact JSON table emitted by `window.__piPresampleAllVideoStates`:
     * `{"ids":["v1","v2"],"frames":[["payload0","payload1"], ...]}`
     * Identical payload strings are interned to share one immutable [VideoGpuTransformState]
     * instance so static `<video>` FX allocate O(1) objects regardless of timeline length.
     */
    internal fun parsePresampledMultiVideoTable(
        rawJson: String?,
        renderHeight: Int,
        fps: Int,
        startOffsetMs: Long = 0L,
    ): MultiVideoDomFxTable? {
        if (rawJson.isNullOrBlank()) return null
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val idsArr = root.optJSONArray("ids") ?: return null
        val framesArr = root.optJSONArray("frames") ?: return null
        val videoCount = idsArr.length()
        val frameCount = framesArr.length()
        if (videoCount <= 0 || frameCount <= 0) return null

        val safeH = renderHeight.coerceAtLeast(1)
        val internCache = HashMap<String, VideoGpuTransformState>(32)
        internCache[""] = VideoGpuTransformState.IDENTITY
        internCache["I"] = VideoGpuTransformState.IDENTITY

        val perVideo = List(videoCount) { Array(frameCount) { VideoGpuTransformState.IDENTITY } }
        var anyFx = false
        for (fi in 0 until frameCount) {
            val row = framesArr.optJSONArray(fi) ?: continue
            val cols = minOf(videoCount, row.length())
            for (vi in 0 until cols) {
                val payload = row.optString(vi, "").trim()
                val st = internCache.getOrPut(payload) {
                    parseVideoTransformPayload(payload, safeH)
                }
                perVideo[vi][fi] = st
                if (!anyFx && (st.hasTransformOrClip || st.hasColorFilter || st.blurPx >= 0.25f)) {
                    anyFx = true
                }
            }
        }
        val byId = LinkedHashMap<String, Array<VideoGpuTransformState>>(videoCount)
        for (vi in 0 until videoCount) {
            val id = idsArr.optString(vi, "").trim()
            if (id.isNotEmpty() && id !in byId) {
                byId[id] = perVideo[vi]
            }
        }
        return MultiVideoDomFxTable(
            fps = fps.coerceIn(1, 120),
            startOffsetMs = startOffsetMs,
            frameCount = frameCount,
            byId = byId,
            byIndex = perVideo,
            hasAnyFx = anyFx,
        )
    }
}
