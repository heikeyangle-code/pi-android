package app.pi.film.treat

import app.pi.film.doc.FilmClip

/**
 * Video treatment metadata & execution planner for OpenFilm Protocol 0.1:
 * `--of-stabilize` (1..100), `--of-stabilize-crop: none`, `--of-deflicker: on`,
 * `--of-denoise` (1..100), `--of-slow-motion: flow|blend`, `--of-motion-blur` (1..100),
 * and the `reverse` attribute.
 */
data class FilmTreatSpec(
    /** 0 = off, 1..100 as written in CSS (`--of-stabilize`). */
    val stabilizeStrength: Float = 0f,
    val stabilizeCrop: Boolean = true,
    val stabilizeMaxZoom: Float = 1.25f,
    /** 0 = off, 1 = `--of-deflicker: on`. */
    val deflickerStrength: Float = 0f,
    /** 0 = off, 1..100 as written in CSS (`--of-denoise`). */
    val denoiseStrength: Float = 0f,
    /** "blend" | "flow" from `--of-slow-motion`, or null. */
    val slowMotionMode: String? = null,
    /** 0 = off, 1..100 as written in CSS (`--of-motion-blur`). */
    val motionBlurStrength: Float = 0f,
    val reverse: Boolean = false,
    /** Picture finish (`--of-sharpen` 0..1, `--of-clarity` -1..1, `--of-grain` 0..1, `--of-vignette` -1..1). */
    val sharpen: Float = 0f,
    val clarity: Float = 0f,
    val grain: Float = 0f,
    val vignette: Float = 0f,
    /** `--of-flip`: x / y / x y. */
    val flipX: Boolean = false,
    val flipY: Boolean = false,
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
        val stabilize = props["--of-stabilize"]?.toFloatOrNull()?.takeIf { it.isFinite() }
            ?.coerceIn(1f, 100f) ?: 0f
        val crop = props["--of-stabilize-crop"]?.trim()?.lowercase() != "none"
        val deflickerRaw = props["--of-deflicker"]?.trim()?.lowercase()
        val deflicker = if (deflickerRaw == "on" || deflickerRaw == "true" || deflickerRaw == "1") 1f else 0f
        val denoise = props["--of-denoise"]?.toFloatOrNull()?.takeIf { it.isFinite() }
            ?.coerceIn(1f, 100f) ?: 0f
        val slow = props["--of-slow-motion"]?.trim()?.lowercase()?.takeIf { it == "flow" || it == "blend" }
        val blur = props["--of-motion-blur"]?.toFloatOrNull()?.takeIf { it.isFinite() }
            ?.coerceIn(1f, 100f) ?: 0f
        val sharpen = props["--of-sharpen"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val clarity = props["--of-clarity"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val grain = props["--of-grain"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val vignette = props["--of-vignette"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        val flipRaw = props["--of-flip"]?.trim()?.lowercase().orEmpty()
        val flipX = flipRaw.split(Regex("\\s+")).contains("x")
        val flipY = flipRaw.split(Regex("\\s+")).contains("y")
        return FilmTreatSpec(
            stabilizeStrength = stabilize,
            stabilizeCrop = crop,
            stabilizeMaxZoom = 1.25f,
            deflickerStrength = deflicker,
            denoiseStrength = denoise,
            slowMotionMode = slow,
            motionBlurStrength = blur,
            reverse = clip.reverse,
            sharpen = sharpen,
            clarity = clarity,
            grain = grain,
            vignette = vignette,
            flipX = flipX,
            flipY = flipY,
        )
    }

    fun plan(clip: FilmClip): FilmTreatDecision {
        val spec = parse(clip)
        val supported = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (spec.stabilizeStrength > 0f) supported.add("stabilize(${spec.stabilizeStrength.toInt()})")
        if (spec.deflickerStrength > 0f) supported.add("deflicker")
        if (spec.denoiseStrength > 0f) {
            supported.add("denoise(${spec.denoiseStrength.toInt()})")
        }
        if (spec.slowMotionMode != null) {
            supported.add("slow-motion(${spec.slowMotionMode})")
        }
        if (spec.motionBlurStrength > 0f) {
            supported.add("motion-blur(${spec.motionBlurStrength.toInt()})")
        }
        if (spec.reverse) supported.add("reverse")
        if (spec.sharpen > 0f || spec.clarity != 0f || spec.grain > 0f || spec.vignette != 0f) supported.add("finish")
        if (spec.flipX || spec.flipY) supported.add("flip")
        return FilmTreatDecision(spec, supported, warnings)
    }
}
