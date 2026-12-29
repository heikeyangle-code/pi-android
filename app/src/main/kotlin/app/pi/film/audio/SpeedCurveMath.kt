package app.pi.film.audio

import app.pi.film.doc.FilmProtocol
import app.pi.film.doc.SpeedPoint
import kotlin.math.abs

/**
 * Exact piecewise speed-curve math aligned 1:1 with OpenFilm `packages/openfilm/src/speed-curve.mjs`.
 *
 * Between adjacent points `(s0, v0)` and `(s1, v1)` the speed eases from `v0` to `v1` over the
 * film's time (not linearly over source time):
 *   gone(a, b, t) = a*t + (b-a)*(t^3 - t^4/2)
 *   pace(a, b, t) = a + (b-a)*t^2*(3 - 2*t)
 * A stretch lasts `(s1-s0) / ((v0+v1)/2)` film seconds; `whenGone` inverts `gone` with Newton
 * steps kept between known bounds.
 */
object SpeedCurveMath {

    private fun gone(a: Double, b: Double, t: Double): Double =
        a * t + (b - a) * (t * t * t - t * t * t * t / 2.0)

    private fun pace(a: Double, b: Double, t: Double): Double =
        a + (b - a) * t * t * (3.0 - 2.0 * t)

    private fun whenGone(a: Double, b: Double, x: Double): Double {
        val whole = (a + b) / 2.0
        if (x <= 0.0) return 0.0
        if (x >= whole) return 1.0
        var lo = 0.0
        var hi = 1.0
        var t = x / whole
        repeat(40) {
            val off = gone(a, b, t) - x
            if (abs(off) < 1e-13) return t
            if (off > 0.0) hi = t else lo = t
            val next = t - off / pace(a, b, t)
            t = if (next > lo && next < hi) next else (lo + hi) / 2.0
        }
        return t
    }

    private fun filmTo(points: List<SpeedPoint>, s: Double): Double {
        val sorted = points.sortedBy { it.sourceSec }
        val first = sorted.first()
        val last = sorted.last()
        if (s <= first.sourceSec) return (s - first.sourceSec) / first.speed
        var at = 0.0
        for (i in 1 until sorted.size) {
            val s0 = sorted[i - 1].sourceSec
            val v0 = sorted[i - 1].speed
            val s1 = sorted[i].sourceSec
            val v1 = sorted[i].speed
            val takes = (s1 - s0) / ((v0 + v1) / 2.0)
            if (s <= s1) {
                val x = if (takes > 1e-12) (s - s0) / takes else 0.0
                return at + takes * whenGone(v0, v1, x)
            }
            at += takes
        }
        return at + (s - last.sourceSec) / last.speed
    }

    private fun speedAtSourceSorted(sorted: List<SpeedPoint>, s: Double): Double {
        val first = sorted.first()
        val last = sorted.last()
        if (s <= first.sourceSec) return first.speed
        for (i in 1 until sorted.size) {
            val s0 = sorted[i - 1].sourceSec
            val v0 = sorted[i - 1].speed
            val s1 = sorted[i].sourceSec
            val v1 = sorted[i].speed
            if (s <= s1) {
                val takes = (s1 - s0) / ((v0 + v1) / 2.0)
                val x = if (takes > 1e-12) (s - s0) / takes else 0.0
                return pace(v0, v1, whenGone(v0, v1, x))
            }
        }
        return last.speed
    }

    fun averageSpeed(points: List<SpeedPoint>, inSec: Double, outSec: Double, fallbackSpeed: Double = 1.0): Double {
        val srcDur = (outSec - inSec).coerceAtLeast(0.0)
        if (points.size < 2 || srcDur <= 1e-9) {
            return fallbackSpeed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        }
        val filmDur = sourceToFilmDuration(points, inSec, outSec)
        if (filmDur <= 1e-9) return fallbackSpeed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        return (srcDur / filmDur).coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
    }

    fun speedAtSource(points: List<SpeedPoint>, sourceSec: Double, fallbackSpeed: Double = 1.0): Double {
        if (points.size < 2) return fallbackSpeed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        val sorted = points.sortedBy { it.sourceSec }
        return speedAtSourceSorted(sorted, sourceSec).coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
    }

    fun sourceToFilmDuration(points: List<SpeedPoint>, inSec: Double, outSec: Double): Double {
        if (outSec <= inSec) return 0.0
        if (points.size < 2) return outSec - inSec
        val sorted = points.sortedBy { it.sourceSec }
        return (filmTo(sorted, outSec) - filmTo(sorted, inSec)).coerceAtLeast(0.0)
    }

    /** Maps a source timestamp inside `[inSec, outSec]` to film-offset seconds relative to clip start. */
    fun sourceToFilmOffset(
        sourceSec: Double,
        inSec: Double,
        outSec: Double,
        speed: Double,
        curve: List<SpeedPoint>,
    ): Double {
        val clamped = sourceSec.coerceIn(inSec, outSec)
        return if (curve.size >= 2) {
            val sorted = curve.sortedBy { it.sourceSec }
            (filmTo(sorted, clamped) - filmTo(sorted, inSec)).coerceAtLeast(0.0)
        } else {
            (clamped - inSec) / speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        }
    }

    /** Inverse map: film offset relative to clip start -> source timestamp. */
    fun filmOffsetToSource(
        filmOffsetSec: Double,
        inSec: Double,
        outSec: Double,
        speed: Double,
        curve: List<SpeedPoint>,
    ): Double {
        if (filmOffsetSec <= 0.0) return inSec
        if (curve.size < 2) {
            return (inSec + filmOffsetSec * speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX))
                .coerceIn(inSec, outSec)
        }
        val sorted = curve.sortedBy { it.sourceSec }
        val total = sourceToFilmDuration(sorted, inSec, outSec)
        if (filmOffsetSec >= total) return outSec
        var lo = inSec
        var hi = outSec
        repeat(48) {
            val mid = (lo + hi) * 0.5
            val d = filmTo(sorted, mid) - filmTo(sorted, inSec)
            if (abs(d - filmOffsetSec) < 1e-7) return mid
            if (d < filmOffsetSec) lo = mid else hi = mid
        }
        return (lo + hi) * 0.5
    }

    /**
     * SPEC 0.1: both parts of a clip cut in two keep the same points, each with its own average
     * speed as the `speed` attribute. The points themselves are not re-written.
     */
    fun sliceCurve(points: List<SpeedPoint>, inSec: Double, outSec: Double): List<SpeedPoint> {
        if (points.size < 2 || outSec <= inSec) return emptyList()
        return points.sortedBy { it.sourceSec }
    }
}
