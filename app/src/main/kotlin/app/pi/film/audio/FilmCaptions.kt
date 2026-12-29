package app.pi.film.audio

import app.pi.film.doc.FilmClip
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Pure Kotlin WebVTT / caption engine:
 * - Parse & serialize WebVTT (preserving cues, ids, voices, settings, and STYLE blocks).
 * - Automatic retiming when a clip is trimmed, sped up, speed-curved, or reversed.
 * - Dual-threshold VAD speech segment detector & smart subtitle line wrapping.
 */
data class CaptionCue(
    val id: String? = null,
    val startSec: Double,
    val endSec: Double,
    val text: String,
    val settings: String? = null,
    val voice: String? = null,
)

data class CaptionDocument(
    val cues: List<CaptionCue> = emptyList(),
    val styles: List<String> = emptyList(),
    val regions: List<String> = emptyList(),
    val noteHandCut: Boolean = false,
)

data class SpeechSegment(
    val startSec: Double,
    val endSec: Double,
)

object FilmCaptions {

    private const val HAND_CUT_NOTE = "NOTE Each cue is one subtitle, as cut by hand in OpenFilm Studio."
    private val TIMING_RE = Regex("""^((?:\d+:)?\d{2}:\d{2}\.\d{3})\s+-->\s+((?:\d+:)?\d{2}:\d{2}\.\d{3})(?:\s+(.*))?$""")
    private val VOICE_RE = Regex("""^<v(?:\.[^ >]+)?\s+([^>]+)>(.+?)(?:</v>)?$""")

    fun parseVtt(raw: String): CaptionDocument {
        val text = raw.replace("\r\n", "\n").replace("\r", "\n").removePrefix("\uFEFF")
        val blocks = text.split(Regex("\n{2,}"))
        val cues = ArrayList<CaptionCue>()
        val styles = ArrayList<String>()
        val regions = ArrayList<String>()
        var handCut = false

        for (block in blocks) {
            val lines = block.lines().dropWhile { it.isBlank() }
            if (lines.isEmpty()) continue
            val first = lines.first().trim()
            if (first.startsWith("WEBVTT")) continue
            if (first.startsWith("NOTE")) {
                if (block.contains("cut by hand in OpenFilm Studio", ignoreCase = true)) handCut = true
                continue
            }
            if (first == "STYLE") {
                styles.add(lines.drop(1).joinToString("\n"))
                continue
            }
            if (first == "REGION") {
                regions.add(lines.drop(1).joinToString("\n"))
                continue
            }

            var cueId: String? = null
            var timingIdx = 0
            var match = TIMING_RE.matchEntire(lines[0].trim())
            if (match == null && lines.size >= 2) {
                cueId = lines[0].trim()
                timingIdx = 1
                match = TIMING_RE.matchEntire(lines[1].trim())
            }
            if (match == null) continue

            val start = parseTimestamp(match.groupValues[1]) ?: continue
            val end = parseTimestamp(match.groupValues[2]) ?: continue
            val settings = match.groupValues[3].trim().ifEmpty { null }
            val body = lines.drop(timingIdx + 1).joinToString("\n").trim()
            val vMatch = VOICE_RE.matchEntire(body)
            val voice = vMatch?.groupValues?.get(1)?.trim()
            val cleanText = vMatch?.groupValues?.get(2)?.trim() ?: body
            cues.add(CaptionCue(id = cueId, startSec = start, endSec = maxOf(start, end), text = cleanText, settings = settings, voice = voice))
        }
        return CaptionDocument(cues = cues, styles = styles, regions = regions, noteHandCut = handCut)
    }

    fun formatVtt(doc: CaptionDocument): String = buildString {
        append("WEBVTT\n\n")
        if (doc.noteHandCut) {
            append(HAND_CUT_NOTE).append("\n\n")
        }
        for (region in doc.regions) {
            append("REGION\n").append(region.trim()).append("\n\n")
        }
        for (style in doc.styles) {
            append("STYLE\n").append(style.trim()).append("\n\n")
        }
        for (cue in doc.cues.sortedBy { it.startSec }) {
            cue.id?.takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
            append(formatVttTime(cue.startSec))
            append(" --> ")
            append(formatVttTime(cue.endSec))
            cue.settings?.takeIf { it.isNotBlank() }?.let { append(' ').append(it) }
            append('\n')
            if (cue.voice != null) {
                append("<v ").append(cue.voice).append('>').append(cue.text).append("</v>")
            } else {
                append(cue.text)
            }
            append("\n\n")
        }
    }

    fun formatSrt(cues: List<CaptionCue>): String = buildString {
        cues.sortedBy { it.startSec }.forEachIndexed { idx, cue ->
            append(idx + 1).append('\n')
            append(formatSrtTime(cue.startSec)).append(" --> ").append(formatSrtTime(cue.endSec)).append('\n')
            append(cue.text.trim()).append("\n\n")
        }
    }

    /** Retimes source-relative cues onto the film timeline following clip trim, speed, speed-curve, and reverse. */
    fun retimeForClip(sourceCues: List<CaptionCue>, clip: FilmClip, fallbackMediaDurationSec: Double? = null): List<CaptionCue> {
        val inSec = clip.fragment.startSec ?: 0.0
        val outSec = clip.fragment.endSec ?: fallbackMediaDurationSec ?: return emptyList()
        if (outSec <= inSec) return emptyList()
        val clipFilmDur = SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, inSec, outSec).let {
            if (clip.speedCurve.size >= 2) it else (outSec - inSec) / clip.speed
        }
        val out = ArrayList<CaptionCue>()
        for (cue in sourceCues) {
            if (cue.endSec <= inSec || cue.startSec >= outSec) continue
            val s0 = cue.startSec.coerceIn(inSec, outSec)
            val s1 = cue.endSec.coerceIn(inSec, outSec)
            var t0 = SpeedCurveMath.sourceToFilmOffset(s0, inSec, outSec, clip.speed, clip.speedCurve)
            var t1 = SpeedCurveMath.sourceToFilmOffset(s1, inSec, outSec, clip.speed, clip.speedCurve)
            if (clip.reverse) {
                val r0 = (clipFilmDur - t1).coerceAtLeast(0.0)
                val r1 = (clipFilmDur - t0).coerceAtLeast(r0)
                t0 = r0
                t1 = r1
            }
            if (t1 > t0 + 0.02) {
                out.add(cue.copy(startSec = clip.atSec + t0, endSec = clip.atSec + t1))
            }
        }
        return out
    }

    /** Dual-threshold hysteresis VAD over RMS envelope frames (in dBFS) for breath-aware cue splitting. */
    fun detectSpeechSegments(
        frameRmsDbfs: DoubleArray,
        hopSec: Double,
        enterThresholdDb: Double = -38.0,
        exitThresholdDb: Double = -44.0,
        minSpeechSec: Double = 0.18,
        minGapMergeSec: Double = 0.28,
        padBeforeSec: Double = 0.06,
        padAfterSec: Double = 0.12,
    ): List<SpeechSegment> {
        if (frameRmsDbfs.isEmpty() || hopSec <= 0.0) return emptyList()
        val totalDur = frameRmsDbfs.size * hopSec
        val raw = ArrayList<SpeechSegment>()
        var inSpeech = false
        var startIdx = 0
        for (i in frameRmsDbfs.indices) {
            val db = frameRmsDbfs[i]
            if (!inSpeech && db >= enterThresholdDb) {
                inSpeech = true
                startIdx = i
            } else if (inSpeech && db < exitThresholdDb) {
                inSpeech = false
                val s = startIdx * hopSec
                val e = i * hopSec
                if (e - s >= minSpeechSec) raw.add(SpeechSegment(s, e))
            }
        }
        if (inSpeech) {
            val s = startIdx * hopSec
            if (totalDur - s >= minSpeechSec) raw.add(SpeechSegment(s, totalDur))
        }
        if (raw.isEmpty()) return emptyList()
        val merged = ArrayList<SpeechSegment>()
        var cur = raw.first()
        for (i in 1 until raw.size) {
            val next = raw[i]
            if (next.startSec - cur.endSec <= minGapMergeSec) {
                cur = SpeechSegment(cur.startSec, next.endSec)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged.map {
            SpeechSegment(
                startSec = (it.startSec - padBeforeSec).coerceAtLeast(0.0),
                endSec = (it.endSec + padAfterSec).coerceAtMost(totalDur),
            )
        }
    }

    /** Wraps a single subtitle line cleanly for mobile/vertical or desktop stage aspect ratios. */
    fun wrapSubtitleLine(text: String, maxUnitsPerLine: Int = 18): String {
        val clean = text.trim()
        if (displayUnits(clean) <= maxUnitsPerLine) return clean
        val isCjkDominant = clean.count { it.code >= 0x2E80 } > clean.length / 3
        if (isCjkDominant) {
            val out = StringBuilder()
            var units = 0
            for (ch in clean) {
                val u = if (ch.code >= 0x2E80) 2 else 1
                if (units + u > maxUnitsPerLine * 2 && out.isNotEmpty() && ch !in "，。！？、；：,.!?") {
                    out.append('\n')
                    units = 0
                }
                out.append(ch)
                units += u
            }
            return out.toString()
        }
        val words = clean.split(Regex("\\s+"))
        val lines = ArrayList<String>()
        var cur = StringBuilder()
        for (w in words) {
            if (cur.isNotEmpty() && cur.length + 1 + w.length > maxUnitsPerLine) {
                lines.add(cur.toString())
                cur = StringBuilder(w)
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(w)
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())
        return lines.joinToString("\n")
    }

    private fun displayUnits(text: String): Int =
        text.sumOf { if (it.code >= 0x2E80) 2 else 1 } / 2

    fun parseTimestamp(raw: String): Double? {
        val parts = raw.trim().split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toIntOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                m * 60.0 + s
            }
            3 -> {
                val h = parts[0].toIntOrNull() ?: return null
                val m = parts[1].toIntOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                h * 3600.0 + m * 60.0 + s
            }
            else -> null
        }
    }

    fun formatVttTime(sec: Double): String {
        val msTotal = (sec.coerceAtLeast(0.0) * 1000.0).roundToLong()
        val h = msTotal / 3_600_000L
        val m = (msTotal / 60_000L) % 60L
        val s = (msTotal / 1000L) % 60L
        val ms = msTotal % 1000L
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", h, m, s, ms)
    }

    fun formatSrtTime(sec: Double): String = formatVttTime(sec).replace('.', ',')

    fun formatTimecode(sec: Double): String {
        val clamped = sec.coerceAtLeast(0.0)
        val totalTenths = floor(clamped * 10.0 + 1e-6).toLong()
        val min = totalTenths / 600L
        val s = (totalTenths / 10L) % 60L
        val tenths = totalTenths % 10L
        return String.format(Locale.US, "%02d:%02d.%d", min, s, tenths)
    }
}
