package app.pi.film.audio

import androidx.media3.common.C
import androidx.media3.common.audio.GainProcessor
import app.pi.film.doc.FilmVolumeKey
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.pow

/** A volume point `[seconds into the clip on the film, level, curve?]` as OpenFilm's film-doc keeps it. */
data class FilmLevelPoint(
    val timeSec: Double,
    val level: Double,
    val ease: String? = null,
)

/**
 * 1:1 Kotlin port of OpenFilm `plugins/film/lib/ducking.mjs` and the easing / volume-line helpers of
 * `plugins/film/lib/film-doc.mjs` (`EASES`, `eased`, `levelAt`, `clipVolumeKeys`, `clipLevels`, `backwardsEase`):
 * a sound with `duck` goes down `db` BEFORE=0.18 s before speech, stays down through gaps shorter than
 * HOLD=1.2 s, and comes back over AFTER=0.65 s with ease-in-out ramps; two volume lines combine by
 * pointwise product (`bothLevels`), sampling STEPS=8 points where both move at once.
 */
object FilmDucking {
    const val BEFORE = 0.18
    const val AFTER = 0.65
    const val HOLD = 1.2
    const val STEPS = 8

    private val EASES = mapOf(
        "linear" to "linear",
        "ease-in" to "cubic-bezier(0.42, 0, 1, 1)",
        "ease-out" to "cubic-bezier(0, 0, 0.58, 1)",
        "ease-in-out" to "cubic-bezier(0.42, 0, 0.58, 1)",
        "hold" to "steps(1, end)",
    )
    private val BACKWARDS = mapOf(
        "ease-in" to "ease-out",
        "ease-out" to "ease-in",
        "ease-in-out" to "ease-in-out",
    )
    val VOLUME_EASES = listOf("linear", "ease-in", "ease-out", "ease-in-out")

    data class Heard(
        val src: String,
        val at: Double,
        val from: Double,
        val to: Double,
        val speed: Double,
        val volume: Double = 1.0,
        val speedCurve: List<app.pi.film.doc.SpeedPoint> = emptyList(),
        val reverse: Boolean = false,
        val levels: List<FilmLevelPoint>? = null,
        val role: String? = null,
        val audioOnly: Boolean = false,
    )

    fun lengthOf(s: Heard): Double = (s.to - s.from) / s.speed

    fun backwardsEase(ease: String?): String? = if (ease == null) null else BACKWARDS[ease]

    private fun bezier(x1: Double, y1: Double, x2: Double, y2: Double, x: Double): Double {
        fun at(a: Double, b: Double, s: Double): Double {
            val u = 1.0 - s
            return 3.0 * a * s * u * u + 3.0 * b * s * s * u + s * s * s
        }
        var lo = 0.0
        var hi = 1.0
        for (i in 0 until 30) {
            val mid = (lo + hi) / 2.0
            if (at(x1, x2, mid) < x) lo = mid else hi = mid
        }
        return at(y1, y2, (lo + hi) / 2.0)
    }

    private fun bezierArgs(name: String): String? {
        var at = name.indexOf("cubic-bezier(")
        while (at >= 0) {
            val from = at + "cubic-bezier(".length
            val close = name.indexOf(')', from)
            if (close < 0) return null
            if (close > from) return name.substring(from, close)
            at = name.indexOf("cubic-bezier(", at + 1)
        }
        return null
    }

    /** How far an easing (a name of EASES, or CSS) has gone at x (0–1). */
    fun eased(ease: String?, x: Double): Double {
        val name = if (ease != null && EASES.containsKey(ease)) EASES.getValue(ease) else (ease ?: "linear")
        if (name == "linear") return x
        if (name.startsWith("steps")) return if (x < 1.0) 0.0 else 1.0
        val args = bezierArgs(name)
        if (args == null) return x
        val nums = args.split(',').map { it.trim().toDoubleOrNull() ?: return x }
        if (nums.size < 4) return x
        return bezier(nums[0], nums[1], nums[2], nums[3], x)
    }

    /** The level of a line of points `[x, level, curve?]` at `x` (cube-root interpolation, or the named easing). */
    fun levelAt(points: List<FilmLevelPoint>?, x: Double): Double {
        if (points.isNullOrEmpty()) return 1.0
        if (!(x > points[0].timeSec)) return points[0].level
        for (i in 1 until points.size) {
            if (x < points[i].timeSec) {
                val a = points[i - 1]
                val b = points[i]
                val ca = cbrt(a.level)
                val cb = cbrt(b.level)
                val ease = a.ease
                val v = if (ease != null && ease != "linear") {
                    ca + (cb - ca) * eased(ease, (x - a.timeSec) / (b.timeSec - a.timeSec))
                } else {
                    ca + ((cb - ca) * (x - a.timeSec)) / (b.timeSec - a.timeSec)
                }
                return v * v * v
            }
        }
        return points[points.size - 1].level
    }

    /** Whether someone may be speaking in it: all but music and effects, as marked or as their files say. */
    fun maySpeak(s: Heard, src: String = s.src): Boolean {
        val role = s.role ?: (if (s.audioOnly) soundSays(src) else null)
        return role != "music" && role != "sfx" && s.volume > 0.0
    }

    /** Whether two sounds are near enough on the film for one to give way to the other. */
    fun meets(a: Heard, b: Heard): Boolean =
        a.at < b.at + lengthOf(b) + AFTER && b.at < a.at + lengthOf(a) + BEFORE

    private fun open(levels: List<FilmLevelPoint>?): List<Pair<Double, Double>> {
        if (levels == null || levels.none { it.level == 0.0 }) {
            return listOf(Double.NEGATIVE_INFINITY to Double.POSITIVE_INFINITY)
        }
        val out = ArrayList<Pair<Double, Double>>()
        for (i in 0..levels.size) {
            val before = levels.getOrNull(i - 1)
            val after = levels.getOrNull(i)
            val beforeOn = before != null && before.level != 0.0 && !before.level.isNaN()
            val afterOn = after != null && after.level != 0.0 && !after.level.isNaN()
            if (!beforeOn && !afterOn) continue
            val a = before?.timeSec ?: Double.NEGATIVE_INFINITY
            val b = after?.timeSec ?: Double.POSITIVE_INFINITY
            val last = out.lastOrNull()
            if (last != null && last.second >= a) out[out.size - 1] = last.first to b else out.add(a to b)
        }
        return out
    }

    /** The second of its file a clip shows `sourceSec` into its span, played forward or backwards. */
    fun filmSecondOf(heard: Heard, sourceSec: Double, reverse: Boolean = false): Double {
        val speed = if (heard.speed > 0.0) heard.speed else 1.0
        val forward = if (heard.speedCurve.size >= 2) {
            SpeedCurveMath.sourceToFilmOffset(sourceSec, heard.from, heard.to, heard.speed, heard.speedCurve)
        } else {
            (sourceSec - heard.from) / speed
        }
        return if (reverse) (heard.to - heard.from) / speed - forward else forward
    }

    /** Where on the film the speech of a sound's file (`spans`, its seconds) is heard. */
    fun spokenAt(s: Heard, spans: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val audible = open(s.levels)
        val length = lengthOf(s)
        val out = ArrayList<Pair<Double, Double>>()
        for ((a, b) in spans) {
            val from = maxOf(a, s.from)
            val to = minOf(b, s.to)
            if (!(to > from)) continue
            val x = filmSecondOf(s, if (s.reverse) to else from, s.reverse)
            val y = filmSecondOf(s, if (s.reverse) from else to, s.reverse)
            for ((lo, hi) in audible) {
                val u = maxOf(0.0, x, lo)
                val v = minOf(length, y, hi)
                if (v > u) out.add((s.at + u) to (s.at + v))
            }
        }
        return out
    }

    /** A sound's volume over its time with the way it gives to `words` (film seconds) by `db`. */
    fun duckedLevels(s: Heard, words: List<Pair<Double, Double>>, db: Double): List<FilmLevelPoint>? {
        val down = Math.round(10.0.pow(-db / 20.0) * 1e4) / 1e4
        val length = lengthOf(s)
        val dips = ArrayList<Pair<Double, Double>>()
        for ((a, b) in words.sortedBy { it.first }) {
            val last = dips.lastOrNull()
            if (last != null && a - last.second < HOLD) {
                dips[dips.size - 1] = last.first to maxOf(last.second, b)
            } else {
                dips.add(a to b)
            }
        }
        fun t(x: Double): Double = Math.round((x - s.at) * 1e4) / 1e4
        val line = ArrayList<FilmLevelPoint>()
        for ((a, b) in dips) {
            if (!(b + AFTER > s.at && a - BEFORE < s.at + length)) continue
            line.add(FilmLevelPoint(t(a - BEFORE), 1.0, "ease-in-out"))
            line.add(FilmLevelPoint(t(a), down))
            line.add(FilmLevelPoint(t(b), down, "ease-in-out"))
            line.add(FilmLevelPoint(t(b + AFTER), 1.0))
        }
        return if (line.isNotEmpty() && down < 1.0) bothLevels(s.levels, line) else s.levels
    }

    /** Two lines of volume as one, each as loud as the other lets it be. */
    fun bothLevels(a: List<FilmLevelPoint>?, b: List<FilmLevelPoint>): List<FilmLevelPoint> {
        if (a.isNullOrEmpty()) return b.toList()
        fun at(x: Double): Double = Math.round(levelAt(a, x) * levelAt(b, x) * 1e6) / 1e6
        fun curve(line: List<FilmLevelPoint>, x: Double, y: Double): String? {
            var idx = -1
            for (i in line.indices) if (line[i].timeSec <= x) idx = i
            val ease = if (idx < 0) null else line[idx].ease
            if (ease == null || ease == "linear") return ""
            return if (line[idx].timeSec == x && line.getOrNull(idx + 1)?.timeSec == y) ease else null
        }
        val xs = (a.map { it.timeSec } + b.map { it.timeSec }).distinct().sorted()
        val out = ArrayList<FilmLevelPoint>()
        for (idx in xs.indices) {
            val x = xs[idx]
            val y = xs.getOrNull(idx + 1)
            if (y == null) {
                out.add(FilmLevelPoint(x, at(x)))
                continue
            }
            val moves = listOf(a, b).filter { levelAt(it, x) != levelAt(it, y) }
            val ease = when {
                moves.isEmpty() -> ""
                moves.size == 1 -> curve(moves[0], x, y)
                else -> null
            }
            if (ease != null) {
                out.add(FilmLevelPoint(x, at(x), ease.takeIf { it.isNotEmpty() }))
            } else {
                for (k in 0 until STEPS) {
                    val u = x + ((y - x) * k) / STEPS
                    out.add(FilmLevelPoint(u, at(u)))
                }
            }
        }
        return out
    }

    /** A clip's volume points as its sound plays them: seconds into the clip on the film, level, curve. */
    fun clipLevels(
        keys: List<FilmVolumeKey>,
        inSec: Double,
        outSec: Double?,
        speed: Double,
        speedCurve: List<app.pi.film.doc.SpeedPoint>,
        reverse: Boolean,
    ): List<FilmLevelPoint>? {
        if (keys.isEmpty()) return null
        val to = outSec ?: (keys.lastOrNull()?.timeSec ?: inSec)
        val heard = Heard(
            src = "",
            at = 0.0,
            from = inSec,
            to = maxOf(to, keys.lastOrNull()?.timeSec ?: inSec),
            speed = speed,
            speedCurve = speedCurve,
            reverse = reverse,
        )
        fun u(s: Double): Double = Math.round(filmSecondOf(heard, s, reverse) * 1e6) / 1e6
        fun point(x: Double, v: Double, ease: String?): FilmLevelPoint {
            val e = if (ease != null && ease != "linear" && BACKWARDS.containsKey(ease)) ease else null
            return FilmLevelPoint(x, v, e)
        }
        if (!reverse) return keys.map { point(u(it.timeSec), it.gain, it.ease) }
        val n = keys.size
        return List(n) { j ->
            val k = keys[n - 1 - j]
            point(u(k.timeSec), k.gain, backwardsEase(if (n - 2 - j >= 0) keys[n - 2 - j].ease else null))
        }
    }

    /**
     * Official Media3 [GainProcessor.GainProvider] evaluating a [FilmLevelPoint] line at each sample.
     * [itemOffsetMs] shifts sample positions into the line's time base (0 for clip-local lines).
     */
    fun buildGainProvider(
        levels: List<FilmLevelPoint>?,
        itemOffsetMs: Long = 0L,
    ): GainProcessor.GainProvider? {
        if (levels.isNullOrEmpty()) return null
        if (levels.all { it.level >= 0.9999 }) return null
        val last = levels.last()
        return object : GainProcessor.GainProvider {
            override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float {
                val sr = sampleRate.coerceAtLeast(1)
                val tSec = (itemOffsetMs.toDouble() + (samplePosition.coerceAtLeast(0L).toDouble() * 1000.0) / sr.toDouble()) / 1000.0
                return levelAt(levels, tSec).toFloat().coerceIn(0f, 1f)
            }

            override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long {
                val pos = samplePosition.coerceAtLeast(0L)
                val sr = sampleRate.coerceAtLeast(1)
                val g = getGainFactorAtSamplePosition(pos, sr)
                if (g != 1f) return C.TIME_UNSET
                val tSec = (itemOffsetMs.toDouble() + (pos.toDouble() * 1000.0) / sr.toDouble()) / 1000.0
                if (tSec >= last.timeSec && last.level >= 1.0) return C.TIME_END_OF_SOURCE
                return pos + 1L
            }
        }
    }

    /** Whether a file's path/name says it holds music, effects, or a voice (upstream `soundSays`). */
    fun soundSays(src: String): String? {
        val path = src.lowercase()
        val parts = path.split('/')
        val folders = parts.dropLast(1).asReversed()
        for (folder in folders) {
            if (Regex("^(sfx|fx|effects?|sound-?effects?|音效)$").matches(folder)) return "sfx"
            if (Regex("^(music|bgm|音乐|配乐|背景音乐)$").matches(folder)) return "music"
            if (Regex("^(vo|voices?|voice-?over|narration|人声|配音|旁白)$").matches(folder)) return "voice"
        }
        val name = parts.lastOrNull() ?: ""
        val own = Regex("^community-(music|sound)-").find(name)?.groupValues?.get(1)
        if (own != null) return if (own == "music") "music" else "sfx"
        if (Regex("(^|[^a-z])(bed|music|song|soundtrack|score|theme|loop|ambient|ambience|beat|bgm)([^a-z]|$)|音乐|配乐|伴奏|歌曲").containsMatchIn(name)) return "music"
        if (Regex("(^|[^a-z])(sfx|fx|hit|whoosh|swoosh|riser|impact|ding|chime)([^a-z]|$)|音效").containsMatchIn(name)) return "sfx"
        if (Regex("(^|[^a-z])(vo|voice|voice-?over|narration|narrator|dialogue|speech|interview)([^a-z]|$)|人声|配音|旁白|解说|口播|对白|采访").containsMatchIn(name)) return "voice"
        return null
    }
}
