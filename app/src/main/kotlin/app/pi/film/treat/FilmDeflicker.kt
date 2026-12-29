package app.pi.film.treat

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 1:1 pure Kotlin port of OpenFilm `packages/openfilm/src/treat.mjs` rolling-shutter deflicker:
 * measures horizontal brightness bands across each frame (default 24 bands top-to-bottom),
 * segments sudden real lighting changes / cuts (`sameLight`), computes outlier-resistant
 * middle-half mean gains clamped to `[0.62, 1.6]`, and smooths vertically across neighboring bands.
 *
 * Pure JVM math (zero Android deps), ideal for fixing 50Hz/60Hz LED flicker on phone footage.
 */
object FilmDeflicker {

    const val BANDS = 24
    const val EVEN_REACH = 7
    const val LIGHT_CHANGES = 0.12

    /** Measures mean luminance (0..255) across [BANDS] horizontal strips of an 8-bit grey frame. */
    fun measureBands(grey: ByteArray, width: Int, height: Int, bands: Int = BANDS): FloatArray {
        val out = FloatArray(bands)
        if (width <= 0 || height <= 0 || grey.size < width * height) return out
        for (b in 0 until bands) {
            val y0 = (b * height) / bands
            val y1 = max(y0 + 1, ((b + 1) * height) / bands).coerceAtMost(height)
            var sum = 0L
            var count = 0
            for (y in y0 until y1) {
                val row = y * width
                for (x in 0 until width) {
                    sum += (grey[row + x].toInt() and 0xFF)
                    count++
                }
            }
            out[b] = if (count > 0) sum.toFloat() / count else 0f
        }
        return out
    }

    /**
     * Finds the contiguous frame range `[from, to]` around frame [index] sharing the same base
     * lighting (stopping at sustained illumination jumps > [LIGHT_CHANGES] or cuts).
     * Direct port of `sameLight(bands, i, reach)` in OpenFilm `treat.mjs`.
     */
    fun sameLight(bands: List<FloatArray>, index: Int, reach: Int = EVEN_REACH): IntRange {
        val n = bands.size
        if (n == 0) return 0..0
        val from = max(0, index - reach)
        val to = min(n - 1, index + reach)
        val bandCount = bands[0].size
        var at = -1
        var most = LIGHT_CHANGES
        for (j in (from + 3)..(to - 2)) {
            var apart = 0.0
            var whole = 0.0
            for (b in 0 until bandCount) {
                var before = 0.0
                var after = 0.0
                for (k in from until j) before += bands[k][b]
                for (k in j..to) after += bands[k][b]
                before /= (j - from)
                after /= (to - j + 1)
                apart += abs(after - before)
                whole += (after + before) * 0.5
            }
            if (whole > 0.0 && apart / whole > most) {
                most = apart / whole
                at = j
            }
        }
        return when {
            at < 0 -> from..to
            at <= index -> at..to
            else -> from..(at - 1)
        }
    }

    /**
     * Computes smoothed vertical gain factors per band for frame [index].
     * Direct port of `evenGains(bands, i, reach)` in OpenFilm `treat.mjs`.
     */
    fun evenGains(bands: List<FloatArray>, index: Int, reach: Int = EVEN_REACH): FloatArray {
        val bandCount = bands.firstOrNull()?.size ?: return FloatArray(0)
        val range = sameLight(bands, index, reach)
        val gains = FloatArray(bandCount)
        val mine = bands[index]
        val seen = FloatArray(range.last - range.first + 1)
        for (b in 0 until bandCount) {
            var ptr = 0
            for (j in range) seen[ptr++] = bands[j][b]
            seen.sort()
            val a = seen.size shr 2
            val z = seen.size - a
            var sum = 0.0
            for (k in a until z) sum += seen[k]
            val meanMid = (sum / max(1, z - a)).toFloat()
            val g = (meanMid + 4f) / (mine[b] + 4f)
            gains[b] = if (g > 1.6f || g < 0.62f) 1f else g
        }
        // Smooth vertically so a skipped band does not create a hard horizontal seam.
        val out = FloatArray(bandCount)
        for (b in 0 until bandCount) {
            val prev = gains[max(0, b - 1)]
            val next = gains[min(bandCount - 1, b + 1)]
            out[b] = (prev + 2f * gains[b] + next) * 0.25f
        }
        return out
    }
}
