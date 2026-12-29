package app.pi.film.treat

import app.pi.film.doc.FilmClip

/**
 * Video treatment metadata & execution planner for stabilization, deflicker, denoise,
 * slow-motion blending, motion blur, and reverse playback.
 *
 * Keeps desktop OpenFilm CSS tokens (`--of-stabilize`, `--of-deflicker`, etc.) strictly
 * preserved even when a mobile hardware backend downgrades or warns.
 */
data class FilmTreatSpec(
    val stabilizeStrength: Float = 0f,
    val stabilizeMaxZoom: Float = 1.25f,
    val deflickerStrength: Float = 0f,
    val denoiseStrength: Float = 0f,
    val slowMotionMode: String? = null, // "blend" | "flow"
    val motionBlurSamples: Int = 1,
    val reverse: Boolean = false,
)

data class FilmTreatDecision(
    val spec: FilmTreatSpec,
    val supportedNatively: List<String>,
    val warnings: List<String>,
)

object FilmTreatPlanner {

    private val PROP_RE = Regex("""(--of-[a-z-]+)\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE)

    fun parse(clip: FilmClip): FilmTreatSpec {
        val style = clip.style.orEmpty()
        val props = HashMap<String, String>()
        PROP_RE.findAll(style).forEach { m ->
            props[m.groupValues[1].lowercase()] = m.groupValues[2].trim()
        }
        return FilmTreatSpec(
            stabilizeStrength = props["--of-stabilize"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f,
            stabilizeMaxZoom = props["--of-stabilize-zoom"]?.toFloatOrNull()?.coerceIn(1f, 1.5f) ?: 1.25f,
            deflickerStrength = props["--of-deflicker"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f,
            denoiseStrength = props["--of-denoise"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f,
            slowMotionMode = props["--of-slowmo"]?.lowercase(),
            motionBlurSamples = props["--of-motion-blur"]?.toIntOrNull()?.coerceIn(1, 16) ?: 1,
            reverse = clip.reverse,
        )
    }

    fun plan(clip: FilmClip): FilmTreatDecision {
        val spec = parse(clip)
        val supported = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (spec.stabilizeStrength > 0f) {
            warnings.add("stabilize (${spec.stabilizeStrength}) preserved in film.html; run offline pass before final export.")
        }
        if (spec.deflickerStrength > 0f) {
            warnings.add("deflicker (${spec.deflickerStrength}) preserved in film.html; requires multi-frame luma pass.")
        }
        if (spec.denoiseStrength > 0f) {
            supported.add("spatial-denoise")
        }
        if (spec.motionBlurSamples > 1) {
            supported.add("subframe-motion-blur(${spec.motionBlurSamples})")
        }
        if (spec.reverse) {
            warnings.add("reverse playback preserved; hardware reverse pre-pass required for GOP-heavy H.264/HEVC.")
        }
        return FilmTreatDecision(spec, supported, warnings)
    }
}
