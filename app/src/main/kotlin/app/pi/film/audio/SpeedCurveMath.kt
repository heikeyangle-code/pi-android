package app.pi.film.audio

import app.pi.film.doc.FilmProtocol
import app.pi.film.doc.SpeedPoint
import kotlin.math.abs

/**
 * Exact piecewise speed-curve math aligned with OpenFilm Protocol 0.1.
 *
 * A curve maps source-file seconds -> playback speed (0.1..100). Between adjacent points
 * `(t0, s0)` and `(t1, s1)` the duration on the film timeline is `(t1 - t0) / ((s0 + s1) / 2)`.
 */
object SpeedCurveMath {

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
        if (points.isEmpty()) return fallbackSpeed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        val sorted = points.sortedBy { it.sourceSec }
        if (sourceSec <= sorted.first().sourceSec) return sorted.first().speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        if (sourceSec >= sorted.last().sourceSec) return sorted.last().speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
        for (i in 0 until sorted.lastIndex) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (sourceSec in a.sourceSec..b.sourceSec) {
                val span = b.sourceSec - a.sourceSec
                if (span <= 1e-9) return b.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                val t = (sourceSec - a.sourceSec) / span
                return (a.speed + (b.speed - a.speed) * t).coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
            }
        }
        return sorted.last().speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
    }

    fun sourceToFilmDuration(points: List<SpeedPoint>, inSec: Double, outSec: Double): Double {
        if (outSec <= inSec) return 0.0
        if (points.size < 2) return outSec - inSec
        val sorted = points.sortedBy { it.sourceSec }
        val knots = ArrayList<Double>(sorted.size + 2)
        knots.add(inSec)
        for (p in sorted) {
            if (p.sourceSec > inSec + 1e-9 && p.sourceSec < outSec - 1e-9) {
                knots.add(p.sourceSec)
            }
        }
        knots.add(outSec)
        var total = 0.0
        for (i in 0 until knots.lastIndex) {
            val t0 = knots[i]
            val t1 = knots[i + 1]
            val s0 = speedAtSource(sorted, t0)
            val s1 = speedAtSource(sorted, t1)
            val avg = ((s0 + s1) * 0.5).coerceAtLeast(FilmProtocol.SPEED_MIN)
            total += (t1 - t0) / avg
        }
        return total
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
            sourceToFilmDuration(curve, inSec, clamped)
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
        // Monotonic binary search over [inSec, outSec].
        var lo = inSec
        var hi = outSec
        val total = sourceToFilmDuration(curve, inSec, outSec)
        if (filmOffsetSec >= total) return outSec
        repeat(40) {
            val mid = (lo + hi) * 0.5
            val d = sourceToFilmDuration(curve, inSec, mid)
            if (abs(d - filmOffsetSec) < 1e-6) return mid
            if (d < filmOffsetSec) lo = mid else hi = mid
        }
        return (lo + hi) * 0.5
    }

    /** Slices a speed curve when trimming/splitting a clip while keeping curve shape intact. */
    fun sliceCurve(points: List<SpeedPoint>, inSec: Double, outSec: Double): List<SpeedPoint> {
        if (points.size < 2 || outSec <= inSec) return emptyList()
        val sorted = points.sortedBy { it.sourceSec }
        val result = ArrayList<SpeedPoint>()
        result.add(SpeedPoint(inSec, speedAtSource(sorted, inSec)))
        for (p in sorted) {
            if (p.sourceSec > inSec + 1e-6 && p.sourceSec < outSec - 1e-6) {
                result.add(p)
            }
        }
        result.add(SpeedPoint(outSec, speedAtSource(sorted, outSec)))
        return result
    }
}
