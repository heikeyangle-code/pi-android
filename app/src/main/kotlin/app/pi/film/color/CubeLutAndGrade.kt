package app.pi.film.color

import kotlin.math.floor
import kotlin.math.pow

/**
 * Pure Kotlin parser & trilinear evaluator for Adobe `.cube` 1D / 3D LUT files.
 */
data class CubeLut(
    val title: String? = null,
    val size: Int,
    val is3D: Boolean,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    /** Packed RGB floats (size^3 * 3 for 3D LUT, or size * 3 for 1D LUT). */
    val data: FloatArray,
) {
    /** Evaluates RGB in [0, 1] using fast trilinear interpolation. */
    fun sample(r: Float, g: Float, b: Float): FloatArray {
        val nr = normalize(r, domainMin[0], domainMax[0])
        val ng = normalize(g, domainMin[1], domainMax[1])
        val nb = normalize(b, domainMin[2], domainMax[2])
        if (!is3D) {
            return floatArrayOf(
                sample1D(nr, 0),
                sample1D(ng, 1),
                sample1D(nb, 2),
            )
        }
        val maxIdx = (size - 1).toFloat()
        val rf = nr * maxIdx
        val gf = ng * maxIdx
        val bf = nb * maxIdx
        val r0 = floor(rf).toInt().coerceIn(0, size - 1)
        val g0 = floor(gf).toInt().coerceIn(0, size - 1)
        val b0 = floor(bf).toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)
        val dr = rf - r0
        val dg = gf - g0
        val db = bf - b0

        val out = FloatArray(3)
        for (c in 0..2) {
            val c000 = at3D(r0, g0, b0, c)
            val c100 = at3D(r1, g0, b0, c)
            val c010 = at3D(r0, g1, b0, c)
            val c110 = at3D(r1, g1, b0, c)
            val c001 = at3D(r0, g0, b1, c)
            val c101 = at3D(r1, g0, b1, c)
            val c011 = at3D(r0, g1, b1, c)
            val c111 = at3D(r1, g1, b1, c)
            val c00 = c000 + (c100 - c000) * dr
            val c10 = c010 + (c110 - c010) * dr
            val c01 = c001 + (c101 - c001) * dr
            val c11 = c011 + (c111 - c011) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            out[c] = (c0 + (c1 - c0) * db).coerceIn(0f, 1f)
        }
        return out
    }

    private fun at3D(r: Int, g: Int, b: Int, c: Int): Float =
        data[((b * size + g) * size + r) * 3 + c]

    private fun sample1D(v: Float, c: Int): Float {
        val f = v * (size - 1)
        val i0 = floor(f).toInt().coerceIn(0, size - 1)
        val i1 = (i0 + 1).coerceAtMost(size - 1)
        val t = f - i0
        val a = data[i0 * 3 + c]
        val b = data[i1 * 3 + c]
        return (a + (b - a) * t).coerceIn(0f, 1f)
    }

    private fun normalize(v: Float, minV: Float, maxV: Float): Float {
        val span = (maxV - minV).takeIf { it > 1e-6f } ?: 1f
        return ((v - minV) / span).coerceIn(0f, 1f)
    }

    override fun equals(other: Any?): Boolean =
        other is CubeLut && size == other.size && is3D == other.is3D && title == other.title && data.contentEquals(other.data)

    override fun hashCode(): Int = (size * 31 + is3D.hashCode()) * 31 + data.contentHashCode()
}

object CubeLutParser {

    fun parse(content: String): CubeLut {
        var title: String? = null
        var size3D = 0
        var size1D = 0
        var dMin = floatArrayOf(0f, 0f, 0f)
        var dMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        for (rawLine in content.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0].uppercase()) {
                "TITLE" -> title = line.substring(5).trim().trim('"')
                "LUT_3D_SIZE" -> size3D = parts.getOrNull(1)?.toIntOrNull() ?: 0
                "LUT_1D_SIZE" -> size1D = parts.getOrNull(1)?.toIntOrNull() ?: 0
                "DOMAIN_MIN" -> if (parts.size >= 4) {
                    dMin = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                }
                "DOMAIN_MAX" -> if (parts.size >= 4) {
                    dMax = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                }
                else -> {
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull()
                        val g = parts[1].toFloatOrNull()
                        val b = parts[2].toFloatOrNull()
                        if (r != null && g != null && b != null) {
                            values.add(r)
                            values.add(g)
                            values.add(b)
                        }
                    }
                }
            }
        }

        val is3D = size3D > 0
        val size = if (is3D) size3D else size1D
        require(size >= 2) { "Invalid .cube LUT: missing valid LUT_3D_SIZE or LUT_1D_SIZE." }
        val expected = if (is3D) size * size * size * 3 else size * 3
        require(values.size == expected) { "Invalid .cube LUT: expected $expected floats, got ${values.size}." }
        return CubeLut(title = title, size = size, is3D = is3D, domainMin = dMin, domainMax = dMax, data = values.toFloatArray())
    }
}

/**
 * Color grading parameters aligned 1:1 with OpenFilm `packages/openfilm/src/color/adjust.mjs`
 * (`--color-*` and `--of-lut` CSS custom properties), evaluated in ACEScct working space
 * with CPU preview, LUT baking, and exact constant parity.
 */
data class FilmColorGrade(
    val exposure: Float = 0f,        // -4..4 stops
    val contrast: Float = 0f,        // -100..100
    val highlights: Float = 0f,      // -100..100
    val shadows: Float = 0f,         // -100..100
    val whites: Float = 0f,          // -100..100
    val blacks: Float = 0f,          // -100..100
    val brilliance: Float = 0f,      // -100..100 (midtones)
    val temperature: Float = 0f,     // -100..100
    val tint: Float = 0f,            // -100..100
    val saturation: Float = 0f,      // -100..100
    val vibrance: Float = 0f,        // -100..100
    val fade: Float = 0f,            // 0..100
    val lift: FloatArray = floatArrayOf(0f, 0f, 0f),
    val gamma: FloatArray = floatArrayOf(1f, 1f, 1f),
    val gain: FloatArray = floatArrayOf(1f, 1f, 1f),
    val lutPath: String? = null,
    val lutStrength: Float = 1f,     // 0..1
    val lutChain: List<String> = emptyList(),
) {
    /** All LUT/CTF paths in authored order (handles both single `lutPath` and upstream multi-`url(...)` chains). */
    fun effectiveLutChain(): List<String> = when {
        lutChain.isNotEmpty() -> lutChain
        !lutPath.isNullOrBlank() -> parseLutChain(lutPath)
        else -> emptyList()
    }

    fun isIdentity(): Boolean =
        exposure == 0f && contrast == 0f && highlights == 0f && shadows == 0f &&
            whites == 0f && blacks == 0f && brilliance == 0f && temperature == 0f && tint == 0f &&
            saturation == 0f && vibrance == 0f && fade == 0f && lutPath.isNullOrBlank() && lutChain.isEmpty() &&
            lift.all { it == 0f } && gamma.all { it == 1f } && gain.all { it == 1f }

    /** Evaluates one sRGB pixel in ACEScct working space using OpenFilm `adjust.mjs` constants. */
    fun apply(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        var r = linearToAcesCct(srgbToLinear(rIn.coerceIn(0f, 1f)))
        var g = linearToAcesCct(srgbToLinear(gIn.coerceIn(0f, 1f)))
        var b = linearToAcesCct(srgbToLinear(bIn.coerceIn(0f, 1f)))

        // Exposure, temperature, tint in ACEScct stops (17.52 codes span per unit -> 1 stop = 1 / 17.52).
        val expShift = exposure / ACES_CCT_LOG_SPAN
        val warmShift = (temperature / 100f) * WARM_STOPS / ACES_CCT_LOG_SPAN
        val greenShift = -(tint / 100f) * TINT_STOPS / ACES_CCT_LOG_SPAN
        r += expShift + warmShift
        g += expShift + greenShift
        b += expShift - warmShift

        // Contrast about ACEScct mid-grey (0.18 linear ≈ 0.4135884 ACEScct).
        val cMul = 2.0.pow((contrast / 100.0) * CONTRAST_LOG2).toFloat()
        r = (r - ACES_CCT_MID_GREY) * cMul + ACES_CCT_MID_GREY
        g = (g - ACES_CCT_MID_GREY) * cMul + ACES_CCT_MID_GREY
        b = (b - ACES_CCT_MID_GREY) * cMul + ACES_CCT_MID_GREY

        // Primary lift / gamma / gain wheels.
        r = ((r * gain[0] + lift[0]).coerceAtLeast(0f)).pow(1f / gamma[0].coerceIn(0.2f, 4f))
        g = ((g * gain[1] + lift[1]).coerceAtLeast(0f)).pow(1f / gamma[1].coerceIn(0.2f, 4f))
        b = ((b * gain[2] + lift[2]).coerceAtLeast(0f)).pow(1f / gamma[2].coerceIn(0.2f, 4f))

        // GradingTone zones using OpenFilm TONE_SPAN weights.
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val shadowW = (1f - ((luma - 0.15f) / 0.35f)).coerceIn(0f, 1f).let { it * it }
        val midW = (1f - kotlin.math.abs(luma - 0.42f) / 0.30f).coerceIn(0f, 1f).let { it * it }
        val highW = ((luma - 0.42f) / 0.35f).coerceIn(0f, 1f).let { it * it }
        val blackW = (1f - (luma / 0.22f)).coerceIn(0f, 1f).let { it * it }
        val whiteW = ((luma - 0.62f) / 0.32f).coerceIn(0f, 1f).let { it * it }
        val toneDelta = (
            (shadows / 100f) * TONE_SPAN_SHADOWS * shadowW +
                (brilliance / 100f) * TONE_SPAN_MIDTONES * midW +
                (highlights / 100f) * TONE_SPAN_HIGHLIGHTS * highW +
                (blacks / 100f) * TONE_SPAN_BLACKS * blackW +
                (whites / 100f) * TONE_SPAN_WHITES * whiteW
            ) * 0.18f
        r += toneDelta
        g += toneDelta
        b += toneDelta

        // Saturation + vibrance (OpenFilm VIBRANCE anchor curve: 0.1->0.06, 0.3->0.09, 0.6->0.04).
        val curLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val chroma = (maxC - minC).coerceIn(0f, 1f)
        val vibDelta = vibranceBoost(chroma) * (vibrance / 100f)
        val satMul = ((1f + saturation / 100f) * (1f + if (chroma > 1e-4f) vibDelta / chroma else 0f))
            .coerceIn(0f, 3f)
        r = curLuma + (r - curLuma) * satMul
        g = curLuma + (g - curLuma) * satMul
        b = curLuma + (b - curLuma) * satMul

        // Fade (ASC_CDL adjust-fade in ACEScct: FADE_PIVOT=0.5, FADE_SPAN=0.6, FADE_SAT=0.2).
        val fadeFrac = (fade / 100f).coerceIn(0f, 1f)
        if (fadeFrac > 0f) {
            val k = fadeFrac * FADE_SPAN
            val slope = 1f - k
            val offset = FADE_PIVOT * k
            val fadeLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val fSat = 1f - FADE_SAT * fadeFrac
            r = (fadeLuma + (r - fadeLuma) * fSat) * slope + offset
            g = (fadeLuma + (g - fadeLuma) * fSat) * slope + offset
            b = (fadeLuma + (b - fadeLuma) * fSat) * slope + offset
        }

        return floatArrayOf(
            linearToSrgb(acesCctToLinear(r)).coerceIn(0f, 1f),
            linearToSrgb(acesCctToLinear(g)).coerceIn(0f, 1f),
            linearToSrgb(acesCctToLinear(b)).coerceIn(0f, 1f),
        )
    }

    /** Bakes this grade (optionally composed with [lut]) into a compact 3D [CubeLut]. */
    fun bakeToCube(size: Int = 17, lut: CubeLut? = null): CubeLut {
        val data = FloatArray(size * size * size * 3)
        val inv = 1f / (size - 1)
        var ptr = 0
        for (bi in 0 until size) {
            val b = bi * inv
            for (gi in 0 until size) {
                val g = gi * inv
                for (ri in 0 until size) {
                    val r = ri * inv
                    val graded = apply(r, g, b)
                    val out = if (lut != null && lutStrength > 0f) {
                        val s = lut.sample(graded[0], graded[1], graded[2])
                        val k = lutStrength.coerceIn(0f, 1f)
                        floatArrayOf(
                            graded[0] + (s[0] - graded[0]) * k,
                            graded[1] + (s[1] - graded[1]) * k,
                            graded[2] + (s[2] - graded[2]) * k,
                        )
                    } else graded
                    data[ptr++] = out[0]
                    data[ptr++] = out[1]
                    data[ptr++] = out[2]
                }
            }
        }
        return CubeLut(title = "BakedGrade", size = size, is3D = true, data = data)
    }

    /** Serializes to OpenFilm-compatible CSS custom properties (`--color-*` / `--of-lut`). */
    fun toCssProperties(): Map<String, String> = buildMap {
        if (exposure != 0f) put("--color-exposure", exposure.toString())
        if (contrast != 0f) put("--color-contrast", contrast.toString())
        if (highlights != 0f) put("--color-highlights", highlights.toString())
        if (shadows != 0f) put("--color-shadows", shadows.toString())
        if (whites != 0f) put("--color-whites", whites.toString())
        if (blacks != 0f) put("--color-blacks", blacks.toString())
        if (brilliance != 0f) put("--color-brilliance", brilliance.toString())
        if (temperature != 0f) put("--color-temperature", temperature.toString())
        if (tint != 0f) put("--color-tint", tint.toString())
        if (saturation != 0f) put("--color-saturation", saturation.toString())
        if (vibrance != 0f) put("--color-vibrance", vibrance.toString())
        if (fade != 0f) put("--color-fade", fade.toString())
        val chain = effectiveLutChain()
        if (chain.isNotEmpty()) {
            put(
                "--of-lut",
                chain.joinToString(" ") { u ->
                    if (u.contains(' ') || u.contains('(') || u.contains(')')) "url(\"$u\")" else "url($u)"
                },
            )
            if (lutStrength != 1f) put("--of-lut-strength", lutStrength.toString())
        }
    }

    companion object {
        // Exact constants from OpenFilm `packages/openfilm/src/color/adjust.mjs`.
        const val PER_STOP = 1023f / 6.25f / 17.52f
        const val WARM_STOPS = 0.4f
        const val TINT_STOPS = 0.3f
        const val CONTRAST_LOG2 = 0.6f
        const val TONE_SPAN_HIGHLIGHTS = 0.8f
        const val TONE_SPAN_SHADOWS = 0.8f
        const val TONE_SPAN_WHITES = 0.9f
        const val TONE_SPAN_BLACKS = 0.9f
        const val TONE_SPAN_MIDTONES = 0.4f
        const val FADE_PIVOT = 0.5f
        const val FADE_SPAN = 0.6f
        const val FADE_SAT = 0.2f
        const val ACES_CCT_LOG_SPAN = 17.52f
        const val ACES_CCT_MID_GREY = 0.4135884f
        const val PRIMARY_BLACK = 0.07290553f
        const val PRIMARY_WHITE = 0.65f

        private val LUT_URL_RE = Regex("""url\(\s*(?:"([^"]+)"|'([^']+)'|([^)\s]+))\s*\)""", RegexOption.IGNORE_CASE)

        /** Parses upstream OpenFilm `--of-lut` chains (`url(a.ctf) url("b.cube")`) or bare single paths. */
        fun parseLutChain(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val urls = LUT_URL_RE.findAll(raw).mapNotNull { m ->
                (m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }).trim().takeIf { it.isNotEmpty() }
            }.toList()
            if (urls.isNotEmpty()) return urls
            return raw.trim().trim('"', '\'').takeIf { it.isNotEmpty() }?.let { listOf(it) } ?: emptyList()
        }

        /** Piecewise linear interpolation of OpenFilm `VIBRANCE = [[0.1, 0.06], [0.3, 0.09], [0.6, 0.04]]`. */
        fun vibranceBoost(sat: Float): Float = when {
            sat <= 0f -> 0f
            sat < 0.1f -> (sat / 0.1f) * 0.06f
            sat < 0.3f -> 0.06f + ((sat - 0.1f) / 0.2f) * 0.03f
            sat < 0.6f -> 0.09f + ((sat - 0.3f) / 0.3f) * (-0.05f)
            sat < 1f -> 0.04f * (1f - (sat - 0.6f) / 0.4f)
            else -> 0f
        }

        fun srgbToLinear(c: Float): Float {
            val v = c.coerceAtLeast(0f)
            return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
        }

        fun linearToSrgb(c: Float): Float {
            val v = c.coerceAtLeast(0f)
            return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
        }

        fun linearToAcesCct(v: Float): Float {
            val x = v.coerceAtLeast(0f)
            return if (x <= 0.0078125f) 10.5402377416545f * x + 0.0729055341958355f
            else ((kotlin.math.ln(x.toDouble()) / kotlin.math.ln(2.0) + 9.72) / 17.52).toFloat()
        }

        fun acesCctToLinear(v: Float): Float {
            return if (v <= 0.155251141552511f) ((v - 0.0729055341958355f) / 10.5402377416545f).coerceAtLeast(0f)
            else 2.0.pow((v * 17.52 - 9.72)).toFloat().coerceAtLeast(0f)
        }

        fun fromCssStyle(style: String?): FilmColorGrade {
            if (style.isNullOrBlank()) return FilmColorGrade()
            val map = HashMap<String, Float>()
            Regex("""(--color-[a-z-]+|--of-lut-strength)\s*:\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .findAll(style).forEach { m ->
                    m.groupValues[2].toFloatOrNull()?.let { map[m.groupValues[1].lowercase()] = it }
                }
            val lutMatch = Regex("""--of-lut\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE).find(style)
            val chain = parseLutChain(lutMatch?.groupValues?.get(1))
            return FilmColorGrade(
                exposure = map["--color-exposure"] ?: 0f,
                contrast = map["--color-contrast"] ?: 0f,
                highlights = map["--color-highlights"] ?: 0f,
                shadows = map["--color-shadows"] ?: 0f,
                whites = map["--color-whites"] ?: 0f,
                blacks = map["--color-blacks"] ?: 0f,
                brilliance = map["--color-brilliance"] ?: 0f,
                temperature = map["--color-temperature"] ?: 0f,
                tint = map["--color-tint"] ?: 0f,
                saturation = map["--color-saturation"] ?: 0f,
                vibrance = map["--color-vibrance"] ?: 0f,
                fade = map["--color-fade"] ?: 0f,
                lutPath = chain.firstOrNull(),
                lutStrength = (map["--of-lut-strength"] ?: 1f).coerceIn(0f, 1f),
                lutChain = chain,
            )
        }
    }
}
