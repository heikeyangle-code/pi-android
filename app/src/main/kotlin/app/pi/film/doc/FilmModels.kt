package app.pi.film.doc

import kotlin.math.abs

/**
 * Pure Kotlin (zero Android dependency) data models for OpenFilm `film.html` Protocol 0.1.
 *
 * Designed for direct JVM unit testing against OpenFilm fixtures and clean incremental
 * edits without losing comments, indentation, unknown attributes, or `--of-*` CSS properties.
 */
object FilmProtocol {
    const val SPEC_VERSION = "0.1"
    const val FILM_FILE = "film.html"
    const val STATE_DIR = ".openfilm"
    const val MARKERS_FILE = "markers.json"
    const val AI_STATE_FILE = "ai.json"
    const val HISTORY_DIR = "history"

    const val DEFAULT_STAGE_WIDTH = 1920
    const val DEFAULT_STAGE_HEIGHT = 1080

    const val SPEED_MIN = 0.1
    const val SPEED_MAX = 100.0
    const val MEDIA_END_TOLERANCE_SEC = 0.05 + 1e-6
    const val PAST_END_EPS_SEC = 0.001 + 1e-6
    const val STREAMS_MAX = 64
    const val VOLUME_KEYS_MAX = 1000
    const val RUNS_MAX = 200

    val VALID_OVERRIDE_FIELDS = setOf(
        "at", "n", "t", "s", "r", "style", "lock",
        "text", "runs", "split",
        "fade", "volume", "audio", "voiceClean", "audioRepair",
    )

    val VALID_AUDIO_FIELDS = setOf(
        "channels", "denoise", "dereverb", "enhance",
        "voice", "pitch", "formant", "eq",
        "place", "wet", "balance", "preservesPitch", "duck",
    )

    val VALID_VOICES = setOf(
        "deep", "man", "woman", "child", "elder", "chipmunk", "giant", "monster",
        "robot", "mecha", "alien", "ghost", "whisper", "tremble", "crowd",
    )

    val VALID_PLACES = setOf(
        "room", "bathroom", "corridor", "hall", "church", "cave", "valley", "stadium",
        "phone", "intercom", "radio", "megaphone", "announcement", "underwater", "wall",
    )

    val VALID_CHANNELS = setOf("left", "right", "mono", "swap")
}

enum class FilmClipKind(val tagName: String) {
    PAGE("iframe"),
    VIDEO("video"),
    STILL("img"),
    SOUND("audio");

    companion object {
        fun fromTag(tag: String): FilmClipKind? = when (tag.lowercase()) {
            "iframe" -> PAGE
            "video" -> VIDEO
            "img" -> STILL
            "audio" -> SOUND
            else -> null
        }
    }
}

enum class FilmIssueSeverity { ERROR, WARNING, INFO }

data class FilmIssue(
    val severity: FilmIssueSeverity,
    val code: String,
    val message: String,
    val line: Int? = null,
    val column: Int? = null,
    val fix: String = "",
)

data class FilmStage(
    val width: Int = FilmProtocol.DEFAULT_STAGE_WIDTH,
    val height: Int = FilmProtocol.DEFAULT_STAGE_HEIGHT,
)

data class MediaFragment(
    val startSec: Double? = null,
    val endSec: Double? = null,
    val track: Int? = null,
) {
    fun hasTime(): Boolean = startSec != null || endSec != null

    fun format(): String {
        val parts = ArrayList<String>(2)
        if (startSec != null || endSec != null) {
            val s = formatSec(startSec ?: 0.0)
            if (endSec != null) {
                parts.add("t=$s,${formatSec(endSec)}")
            } else {
                parts.add("t=$s")
            }
        }
        if (track != null) {
            parts.add("track=$track")
        }
        return if (parts.isEmpty()) "" else "#${parts.joinToString("&")}"
    }

    companion object {
        fun formatSec(value: Double): String {
            if (!value.isFinite()) return "0"
            val roundedMs = kotlin.math.round(value * 1000.0) / 1000.0
            val roundedInt = kotlin.math.round(roundedMs)
            return if (abs(roundedMs - roundedInt) < 1e-6) {
                roundedInt.toLong().toString()
            } else {
                val formatted = "%.6f".format(java.util.Locale.US, value)
                formatted.trimEnd('0').trimEnd('.')
            }
        }

        fun formatExactSec(value: Double): String {
            if (!value.isFinite()) return "0"
            val formatted = "%.9f".format(java.util.Locale.US, value)
            val trimmed = formatted.trimEnd('0').trimEnd('.')
            return if (trimmed == "-0" || trimmed.isEmpty()) "0" else trimmed
        }
    }
}

data class SpeedPoint(
    val sourceSec: Double,
    val speed: Double,
)

data class FilmSize(
    val width: Int,
    val height: Int,
) {
    fun format(): String = "${width}x$height"
}

data class FilmVolumeKey(
    val timeSec: Double,
    val gain: Double,
    /** Optional easing name for the stretch to the next point: ease-in | ease-out | ease-in-out. */
    val ease: String? = null,
)

data class FilmAudioOverride(
    val channels: String? = null,
    val denoise: Double? = null,
    val dereverb: Double? = null,
    val enhance: Double? = null,
    val voice: String? = null,
    val pitch: Double? = null,
    val formant: Double? = null,
    val eq: List<Double>? = null,
    val place: String? = null,
    val wet: Double? = null,
    val balance: Double? = null,
    val preservesPitch: Boolean? = null,
    val duck: Double? = null,
    /** Unknown future fields preserved verbatim for lossless round-trip. */
    val extrasJson: Map<String, String> = emptyMap(),
)

data class FilmOverride(
    /** CSS selector targeting an element inside a page clip; null = clip-level override. */
    val at: String? = null,
    val n: Int? = null,
    val translate: Pair<Double, Double>? = null,
    /** Scale X, or uniform scale when [scaleY] is null. */
    val scale: Double? = null,
    /** Scale Y when the authored `s` was an array `[sx, sy]`. */
    val scaleY: Double? = null,
    val rotateDeg: Double? = null,
    val style: Map<String, String> = emptyMap(),
    val lock: Boolean? = null,
    val text: String? = null,
    val runsJson: String? = null,
    val splitJson: String? = null,
    val fade: Pair<Double, Double>? = null,
    val volumeKeys: List<FilmVolumeKey>? = null,
    val audio: FilmAudioOverride? = null,
    val voiceCleanJson: String? = null,
    val audioRepairJson: String? = null,
    /** Raw JSON keys outside the known set, preserved verbatim. */
    val extrasJson: Map<String, String> = emptyMap(),
) {
    val isClipLevel: Boolean get() = at == null
}

data class FilmClip(
    val id: String,
    val kind: FilmClipKind,
    val src: String,
    /** Raw `src` attribute exactly as authored (preserves nanosecond frame-cut fragments). */
    val rawSrcAttr: String? = null,
    val fragment: MediaFragment = MediaFragment(),
    val atSec: Double = 0.0,
    val speed: Double = 1.0,
    val speedCurve: List<SpeedPoint> = emptyList(),
    val reverse: Boolean = false,
    val volume: Double = 1.0,
    val muted: Boolean = false,
    val disabled: Boolean = false,
    val size: FilmSize? = null,
    val className: String? = null,
    val style: String? = null,
    val overrides: List<FilmOverride> = emptyList(),
    /** Raw attribute string of `overrides` as originally authored (used when untouched). */
    val rawOverridesAttr: String? = null,
    /** All `data-*`, `aria-*`, `alt`, `title`, `lang`, `dir` and unknown passthrough attributes. */
    val attrs: Map<String, String> = emptyMap(),
    /** Exact character span in the original document for patch-based writing. */
    val span: TextSpan? = null,
    val line: Int = 1,
) {
    val soundRole: String?
        get() = attrs["data-sound-role"]?.takeIf { it.isNotBlank() }

    val frameCutFps: Double?
        get() = attrs["data-openfilm-frame-cut"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    val loopsPage: Boolean
        get() = attrs.containsKey("data-openfilm-loop")

    val effectiveVolume: Double
        get() = if (muted || disabled) 0.0 else volume

    fun srcWithFragment(): String = encodeSrcHref(src) + fragment.format()

    companion object {
        private val ADDRESS_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

        fun encodeSrcHref(path: String): String {
            if (ADDRESS_RE.containsMatchIn(path)) return path
            return buildString(path.length) {
                for (ch in path) {
                    when (ch) {
                        '%' -> append("%25")
                        '#' -> append("%23")
                        '?' -> append("%3F")
                        else -> append(ch)
                    }
                }
            }
        }

        fun decodeSrcPath(value: String): String {
            if (ADDRESS_RE.containsMatchIn(value)) return value
            val regex = Regex("(?:%[0-9a-fA-F]{2})+")
            return regex.replace(value) { m ->
                runCatching { java.net.URLDecoder.decode(m.value, Charsets.UTF_8.name()) }
                    .getOrDefault(m.value)
            }
        }
    }
}

data class FilmCaptionTrack(
    val src: String,
    val kind: String = "captions",
    val srclang: String? = null,
    val label: String? = null,
    val attrs: Map<String, String> = emptyMap(),
    val span: TextSpan? = null,
    val line: Int = 1,
)

data class FilmTrack(
    val index: Int,
    val id: String? = null,
    val hidden: Boolean = false,
    val muted: Boolean = false,
    val locked: Boolean = false,
    val clips: List<FilmClip> = emptyList(),
    val captionTrack: FilmCaptionTrack? = null,
    val attrs: Map<String, String> = emptyMap(),
    val span: TextSpan? = null,
    val openTagEnd: Int = 0,
    val closeTagStart: Int = 0,
    val line: Int = 1,
) {
    val isCaptionTrack: Boolean get() = captionTrack != null
}

data class TextSpan(
    val start: Int,
    val end: Int,
)

data class FilmDoc(
    val stage: FilmStage = FilmStage(),
    /** Tracks in film.html order: index 0 is topmost on the stage. */
    val tracks: List<FilmTrack> = emptyList(),
    /** Full raw HTML text from which this model was parsed (basis for slice patches). */
    val rawHtml: String = "",
    /** `<head>` CSS styles and fonts preserved verbatim. */
    val headCss: String = "",
    /** Exact span of viewport meta content value if present. */
    val viewportMetaSpan: TextSpan? = null,
    /** Exact span inside `<body>...</body>` for inserting new tracks. */
    val bodyInnerSpan: TextSpan? = null,
    val issues: List<FilmIssue> = emptyList(),
) {
    val hasErrors: Boolean get() = issues.any { it.severity == FilmIssueSeverity.ERROR }

    fun allClips(): List<FilmClip> = tracks.flatMap { it.clips }

    fun findClip(clipId: String): Pair<FilmTrack, FilmClip>? {
        for (track in tracks) {
            val clip = track.clips.firstOrNull { it.id == clipId }
            if (clip != null) return track to clip
        }
        return null
    }

    fun lockedTrackIndices(): Set<Int> =
        tracks.filter { it.locked }.map { it.index }.toSet()

    fun lockedClipIds(): Set<String> = buildSet {
        for (track in tracks) {
            for (clip in track.clips) {
                if (track.locked) add(clip.id)
                if (clip.overrides.any { it.isClipLevel && it.lock == true }) add(clip.id)
            }
        }
    }

    fun contentRev(): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(rawHtml.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Estimates total film end time in seconds across all non-caption tracks. */
    fun estimateDurationSec(mediaDurationsSec: Map<String, Double> = emptyMap()): Double {
        var maxEnd = 0.0
        for (track in tracks) {
            for (clip in track.clips) {
                val srcLen = when {
                    clip.fragment.endSec != null ->
                        (clip.fragment.endSec - (clip.fragment.startSec ?: 0.0)).coerceAtLeast(0.0)
                    else -> {
                        val full = mediaDurationsSec[clip.src] ?: 0.0
                        (full - (clip.fragment.startSec ?: 0.0)).coerceAtLeast(0.0)
                    }
                }
                val effSpeed = clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                val dur = srcLen / effSpeed
                if (clip.atSec + dur > maxEnd) maxEnd = clip.atSec + dur
            }
        }
        return maxEnd
    }
}
