package app.pi.film.audio

import androidx.media3.common.C
import androidx.media3.common.audio.SpeedProvider
import app.pi.film.doc.FilmProtocol
import app.pi.film.doc.SpeedPoint

/**
 * Media3 [SpeedProvider] backed by the exact OpenFilm speed-curve math.
 *
 * `timeUs` is source-relative media time (0 = clip in point). Media3 treats speed as piecewise
 * constant between `getNextSpeedChangeTimeUs` boundaries, so smooth stretches are exposed as fine
 * 20 ms steps while jumping exactly at curve knots.
 */
object FilmSpeedProvider {
    fun build(
        points: List<SpeedPoint>,
        inSec: Double,
        outSec: Double,
        fallbackSpeed: Double,
        stepMs: Long = 20L,
    ): SpeedProvider {
        val base = fallbackSpeed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX).toFloat()
        if (points.size < 2) {
            return object : SpeedProvider {
                override fun getSpeed(timeUs: Long): Float = base
                override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
            }
        }
        val sorted = points.sortedBy { it.sourceSec }
        val stepUs = (stepMs.coerceAtLeast(1L) * 1000L)
        val endRelUs = ((outSec - inSec).coerceAtLeast(0.0) * 1_000_000.0).toLong()
        val knotRelUs = sorted.map { ((it.sourceSec - inSec) * 1_000_000.0).toLong() }
            .filter { it > 0L && it < endRelUs }
            .distinct()
            .sorted()

        fun speedAtRelUs(relUs: Long): Float {
            val srcSec = inSec + relUs / 1_000_000.0
            return SpeedCurveMath.speedAtSource(sorted, srcSec, fallbackSpeed)
                .coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                .toFloat()
        }

        return object : SpeedProvider {
            override fun getSpeed(timeUs: Long): Float = speedAtRelUs(timeUs.coerceAtLeast(0L))

            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
                val t = timeUs.coerceAtLeast(0L)
                if (t >= endRelUs) return C.TIME_UNSET
                val gridNext = ((t / stepUs) + 1L) * stepUs
                val nextKnot = knotRelUs.firstOrNull { it > t } ?: Long.MAX_VALUE
                val next = minOf(gridNext, nextKnot, endRelUs)
                return if (next > t) next else C.TIME_UNSET
            }
        }
    }
}
