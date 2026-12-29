package app.pi.film.color

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Lightweight pure-Kotlin reader for OpenFilm `.ctf` / `.clf` (`<ProcessList>`) color layers.
 *
 * Reads the exact named ops authored by desktop OpenFilm `packages/openfilm/src/color/adjust.mjs`:
 * - `adjust` (`GradingPrimary`, log style): exposure, temperature, tint, contrast, saturation
 * - `adjust-tone` (`GradingTone`, log style): highlights, shadows, whites, blacks, brilliance (`midtones`)
 * - `adjust-vibrance` (`GradingHueCurve`): vibrance curve anchor at x=0.1
 * - `adjust-fade` (`ASC_CDL`): fade slope
 *
 * Zero Android dependencies so desktop OpenFilm projects with `looks/shot-<id>.ctf` round-trip cleanly on JVM.
 */
object FilmCtfParser {

    private val PRIMARY_OP_RE = Regex(
        """<GradingPrimary\b[^>]*\bname\s*=\s*"adjust"[^>]*>([\s\S]*?)</GradingPrimary>""",
        RegexOption.IGNORE_CASE,
    )
    private val TONE_OP_RE = Regex(
        """<GradingTone\b[^>]*\bname\s*=\s*"adjust-tone"[^>]*>([\s\S]*?)</GradingTone>""",
        RegexOption.IGNORE_CASE,
    )
    private val FADE_OP_RE = Regex(
        """<ASC_CDL\b[^>]*\bname\s*=\s*"adjust-fade"[^>]*>([\s\S]*?)</ASC_CDL>""",
        RegexOption.IGNORE_CASE,
    )
    private val VIBRANCE_OP_RE = Regex(
        """<GradingHueCurve\b[^>]*\bname\s*=\s*"adjust-vibrance"[^>]*>([\s\S]*?)</GradingHueCurve>""",
        RegexOption.IGNORE_CASE,
    )

    fun parseAdjustGrade(ctfXml: String): FilmColorGrade {
        var exposure = 0f
        var temperature = 0f
        var tint = 0f
        var contrast = 0f
        var saturation = 0f
        var highlights = 0f
        var shadows = 0f
        var whites = 0f
        var blacks = 0f
        var brilliance = 0f
        var vibrance = 0f
        var fade = 0f

        PRIMARY_OP_RE.find(ctfXml)?.groupValues?.get(1)?.let { body ->
            extractRgbMaster(body, "Brightness")?.let { (r, g, b, m) ->
                val common = (r + b) * 0.5f
                exposure = round2((m + common) / FilmColorGrade.PER_STOP)
                temperature = round1(((r - b) * 0.5f) / (FilmColorGrade.WARM_STOPS * FilmColorGrade.PER_STOP) * 100f)
                tint = round1((common - g) / (FilmColorGrade.TINT_STOPS * FilmColorGrade.PER_STOP) * 100f)
            }
            extractRgbMaster(body, "Contrast")?.let { (_, _, _, m) ->
                if (m > 0f) {
                    contrast = round1((ln(m.toDouble()) / ln(2.0)).toFloat() / FilmColorGrade.CONTRAST_LOG2 * 100f)
                }
            }
            Regex("""<Saturation>\s*([-\d.eE+]+)\s*</Saturation>""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)?.toFloatOrNull()?.let { sat ->
                    saturation = round1((sat - 1f) * 100f)
                }
        }

        TONE_OP_RE.find(ctfXml)?.groupValues?.get(1)?.let { body ->
            highlights = zoneSlider(body, "Highlights", FilmColorGrade.TONE_SPAN_HIGHLIGHTS)
            shadows = zoneSlider(body, "Shadows", FilmColorGrade.TONE_SPAN_SHADOWS)
            whites = zoneSlider(body, "Whites", FilmColorGrade.TONE_SPAN_WHITES)
            blacks = zoneSlider(body, "Blacks", FilmColorGrade.TONE_SPAN_BLACKS)
            brilliance = zoneSlider(body, "Midtones", FilmColorGrade.TONE_SPAN_MIDTONES)
        }

        VIBRANCE_OP_RE.find(ctfXml)?.groupValues?.get(1)?.let { body ->
            val ptsBlock = Regex("""<SatSat>[\s\S]*?<ControlPoints[^>]*>([\s\S]*?)</ControlPoints>""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)
            if (ptsBlock != null) {
                val nums = Regex("""[-\d.eE+]+""").findAll(ptsBlock).mapNotNull { it.value.toFloatOrNull() }.toList()
                var i = 0
                while (i + 1 < nums.size) {
                    val x = nums[i]
                    val y = nums[i + 1]
                    if (kotlin.math.abs(x - 0.1f) < 1e-3f) {
                        vibrance = round1(((y - 0.1f) / 0.06f) * 100f).coerceIn(-100f, 100f)
                        break
                    }
                    i += 2
                }
            }
        }

        FADE_OP_RE.find(ctfXml)?.groupValues?.get(1)?.let { body ->
            Regex("""<Slope>\s*([-\d.eE+]+)\s+([-\d.eE+]+)\s+([-\d.eE+]+)\s*</Slope>""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(2)?.toFloatOrNull()?.let { slopeG ->
                    fade = round1((1f - slopeG) / FilmColorGrade.FADE_SPAN * 100f).coerceIn(0f, 100f)
                }
        }

        return FilmColorGrade(
            exposure = exposure.coerceIn(-4f, 4f),
            contrast = contrast.coerceIn(-100f, 100f),
            highlights = highlights,
            shadows = shadows,
            whites = whites,
            blacks = blacks,
            brilliance = brilliance,
            temperature = temperature.coerceIn(-100f, 100f),
            tint = tint.coerceIn(-100f, 100f),
            saturation = saturation.coerceIn(-100f, 100f),
            vibrance = vibrance,
            fade = fade,
        )
    }

    private fun zoneSlider(toneBody: String, tag: String, span: Float): Float {
        val m = extractRgbMaster(toneBody, tag) ?: return 0f
        return round1((m.m - 1f) / span * 100f).coerceIn(-100f, 100f)
    }

    private data class RgbMaster(val r: Float, val g: Float, val b: Float, val m: Float)

    private fun extractRgbMaster(parent: String, tag: String): RgbMaster? {
        val tagRegex = Regex("""<$tag\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        val attrs = tagRegex.find(parent)?.groupValues?.get(1) ?: return null
        val rgbMatch = Regex("""\brgb\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1)
        val masterMatch = Regex("""\bmaster\s*=\s*"([-\d.eE+]+)"""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1)
        val parts = rgbMatch?.trim()?.split(Regex("""\s+"""))?.mapNotNull { it.toFloatOrNull() }
        val r = parts?.getOrNull(0) ?: 0f
        val g = parts?.getOrNull(1) ?: 0f
        val b = parts?.getOrNull(2) ?: 0f
        val m = masterMatch?.toFloatOrNull() ?: if (tag.equals("Brightness", ignoreCase = true)) 0f else 1f
        return RgbMaster(r, g, b, m)
    }

    private fun round1(v: Float): Float = (v * 10f).roundToInt() / 10f
    private fun round2(v: Float): Float = (v * 100f).roundToInt() / 100f
}
