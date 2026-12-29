package app.pi.film.treat

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 1:1 pure Kotlin port of OpenFilm `packages/openfilm/src/stabilize.mjs`.
 *
 * Measures frame-to-frame camera motion on downsampled grey frames (SIDE = 192),
 * fits translation + rotation via 12-tile consensus with one outlier rejection pass,
 * smooths the cumulative path using mirrored-boundary Gaussian filtering, and solves
 * minimal crop zoom capped at [MAX_ZOOM] = 1.25.
 */
object FilmStabilizer {

    const val STEADY_VERSION = 1
    const val SIDE = 192
    const val REACH = 8
    const val MAX_ZOOM = 1.25

    data class SteadyConfig(
        val strength: Int, // 1..100
        val crop: Boolean = true,
    )

    data class MotionData(
        val width: Int,
        val height: Int,
        val timesSec: DoubleArray,
        /** Per-frame delta `[dxFractionOfWidth, dyFractionOfHeight, turnRadians]`. */
        val moves: Array<DoubleArray>,
    )

    data class SteadyPlan(
        val zoom: Double,
        val pad: Double,
        val xPx: DoubleArray,
        val yPx: DoubleArray,
        val turnRad: DoubleArray,
    )

    private data class TileMotion(
        val x: Double,
        val y: Double,
        val u: Double,
        val v: Double,
        val weight: Double,
    )

    fun readSteady(name: String?): SteadyConfig? {
        if (name.isNullOrBlank()) return null
        val m = Regex("""^\s*(\d{1,3})(\s+uncropped)?\s*$""").matchEntire(name) ?: return null
        val strength = m.groupValues[1].toIntOrNull() ?: return null
        if (strength !in 1..100) return null
        return SteadyConfig(strength = strength, crop = m.groupValues[2].isEmpty())
    }

    fun steadyName(config: SteadyConfig): String =
        "${config.strength}${if (config.crop) "" else " uncropped"}"

    fun smoothSeconds(strength: Int): Double =
        0.08 + 1.6 * (strength.coerceIn(1, 100) / 100.0).pow(1.6)

    private fun downsampleHalf(src: ByteArray, w: Int, h: Int): ByteArray {
        val hw = w shr 1
        val hh = h shr 1
        val out = ByteArray(hw * hh)
        for (y in 0 until hh) {
            for (x in 0 until hw) {
                val i = 2 * y * w + 2 * x
                val sum = (src[i].toInt() and 0xFF) +
                    (src[i + 1].toInt() and 0xFF) +
                    (src[i + w].toInt() and 0xFF) +
                    (src[i + w + 1].toInt() and 0xFF) + 2
                out[y * hw + x] = (sum shr 2).toByte()
            }
        }
        return out
    }

    private fun unlike(a: ByteArray, b: ByteArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int, dx: Int, dy: Int): Double {
        var sum = 0.0
        for (y in y0 until y1) {
            val ra = y * w
            val rb = (y + dy) * w + dx
            for (x in x0 until x1) {
                sum += abs((a[ra + x].toInt() and 0xFF) - (b[rb + x].toInt() and 0xFF))
            }
        }
        return sum / ((x1 - x0) * (y1 - y0)).coerceAtLeast(1)
    }

    private fun parabolicSubpixel(left: Double, mid: Double, right: Double): Double {
        val d = left - 2.0 * mid + right
        return if (d > 1e-9) ((left - right) / (2.0 * d)).coerceIn(-0.5, 0.5) else 0.0
    }

    /** Estimates `[dxFraction, dyFraction, turnRadians]` from grey frame [a] to [b]. */
    fun moveBetween(a: ByteArray, b: ByteArray, w: Int, h: Int): DoubleArray {
        val hw = w shr 1
        val hh = h shr 1
        if (hw <= 2 * REACH + 2 || hh <= 2 * REACH + 2) return doubleArrayOf(0.0, 0.0, 0.0)
        val ha = downsampleHalf(a, w, h)
        val hb = downsampleHalf(b, w, h)
        var best = Double.POSITIVE_INFINITY
        var gx = 0
        var gy = 0
        for (dy in -REACH..REACH) {
            for (dx in -REACH..REACH) {
                val d = unlike(ha, hb, hw, REACH, hw - REACH, REACH, hh - REACH, dx, dy)
                if (d < best) {
                    best = d
                    gx = dx
                    gy = dy
                }
            }
        }
        if (best > 40.0) return doubleArrayOf(0.0, 0.0, 0.0)

        val cx = 2 * gx
        val cy = 2 * gy
        val edge = 2 * REACH + 4
        val cols = if (w >= h) 4 else 3
        val rows = if (w >= h) 3 else 4
        val bw = (w - 2 * edge) / cols
        val bh = (h - 2 * edge) / rows
        if (bw <= 4 || bh <= 4) return doubleArrayOf(gx * 2.0 / w, gy * 2.0 / h, 0.0)

        val parts = ArrayList<TileMotion>(12)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x0 = edge + c * bw
                val y0 = edge + r * bh
                val x1 = x0 + bw
                val y1 = y0 + bh
                val seen = Array(7) { DoubleArray(7) }
                var low = Double.POSITIVE_INFINITY
                var ux = 0
                var uy = 0
                for (dy in -3..3) {
                    for (dx in -3..3) {
                        val sx = x0 + cx + dx
                        val sy = y0 + cy + dy
                        val d = if (sx < 0 || sy < 0 || sx + bw > w || sy + bh > h) {
                            Double.POSITIVE_INFINITY
                        } else {
                            unlike(a, b, w, x0, x1, y0, y1, cx + dx, cy + dy)
                        }
                        seen[dy + 3][dx + 3] = d
                        if (d < low) {
                            low = d
                            ux = dx
                            uy = dy
                        }
                    }
                }
                if (abs(ux) == 3 || abs(uy) == 3 || !low.isFinite()) continue
                fun at(dx: Int, dy: Int): Double = seen[dy + 3][dx + 3]
                val curve = min(at(ux - 1, uy) + at(ux + 1, uy), at(ux, uy - 1) + at(ux, uy + 1)) - 2.0 * low
                if (curve < 0.5 || !curve.isFinite()) continue
                parts.add(
                    TileMotion(
                        x = (x0 + x1) * 0.5 - w * 0.5,
                        y = (y0 + y1) * 0.5 - h * 0.5,
                        u = cx + ux + parabolicSubpixel(at(ux - 1, uy), low, at(ux + 1, uy)),
                        v = cy + uy + parabolicSubpixel(at(ux, uy - 1), low, at(ux, uy + 1)),
                        weight = curve,
                    ),
                )
            }
        }
        if (parts.size < 3) return doubleArrayOf(gx * 2.0 / w, gy * 2.0 / h, 0.0)

        fun fit(ps: List<TileMotion>): Triple<Double, Double, Double> {
            var sw = 0.0; var su = 0.0; var sv = 0.0; var sx = 0.0; var sy = 0.0
            for (p in ps) {
                sw += p.weight; su += p.weight * p.u; sv += p.weight * p.v; sx += p.weight * p.x; sy += p.weight * p.y
            }
            val mx = sx / sw; val my = sy / sw; val mu = su / sw; val mv = sv / sw
            var num = 0.0; var den = 0.0
            for (p in ps) {
                val x = p.x - mx; val y = p.y - my; val u = p.u - mu; val v = p.v - mv
                num += p.weight * (x * v - y * u)
                den += p.weight * (x * x + y * y)
            }
            val turn = if (den > 0.0) num / den else 0.0
            return Triple(mu + turn * my, mv - turn * mx, turn)
        }

        var m = fit(parts)
        val near = parts.filter { p ->
            hypot(p.u - (m.first - m.third * p.y), p.v - (m.second + m.third * p.x)) < 1.5
        }
        if (near.size >= 3 && near.size < parts.size) m = fit(near)
        return doubleArrayOf(m.first / w, m.second / h, m.third)
    }

    /** Mirrored-boundary Gaussian smoothing (preserves pan velocity at clip ends). */
    fun smooth(values: DoubleArray, sigma: Double): DoubleArray {
        if (!(sigma > 0.01) || values.isEmpty()) return values.copyOf()
        val reach = ceil(3.0 * sigma).toInt()
        val weights = DoubleArray(2 * reach + 1) { idx ->
            val k = idx - reach
            exp(-(k * k) / (2.0 * sigma * sigma))
        }
        val n = values.size
        fun at(i: Int): Double = when {
            n == 1 -> values[0]
            i < 0 -> 2.0 * values[0] - values[min(n - 1, -i)]
            i >= n -> 2.0 * values[n - 1] - values[max(0, 2 * (n - 1) - i)]
            else -> values[i]
        }
        return DoubleArray(n) { i ->
            var s = 0.0
            var sw = 0.0
            for (k in -reach..reach) {
                val wt = weights[k + reach]
                s += wt * at(i + k)
                sw += wt
            }
            s / sw
        }
    }

    /** Computes per-frame stabilization correction and zoom/pad factors matching OpenFilm `steadyPlan`. */
    fun steadyPlan(motion: MotionData, steady: SteadyConfig): SteadyPlan {
        val w = motion.width.toDouble()
        val h = motion.height.toDouble()
        val n = motion.moves.size
        if (n == 0) return SteadyPlan(1.0, 1.0, DoubleArray(0), DoubleArray(0), DoubleArray(0))

        val gaps = ArrayList<Double>(max(0, motion.timesSec.size - 1))
        for (i in 1 until motion.timesSec.size) {
            val g = motion.timesSec[i] - motion.timesSec[i - 1]
            if (g > 0.0) gaps.add(g)
        }
        gaps.sort()
        val frameDur = if (gaps.isNotEmpty()) gaps[gaps.size shr 1] else 1.0 / 30.0
        val sigma = smoothSeconds(steady.strength) / frameDur

        val pathX = DoubleArray(n)
        val pathY = DoubleArray(n)
        val pathT = DoubleArray(n)
        for (i in 1 until n) {
            pathX[i] = pathX[i - 1] + motion.moves[i][0] * w
            pathY[i] = pathY[i - 1] + motion.moves[i][1] * h
            pathT[i] = pathT[i - 1] + motion.moves[i][2]
        }
        val evenX = smooth(pathX, sigma)
        val evenY = smooth(pathY, sigma)
        val evenT = smooth(pathT, sigma)
        val x = DoubleArray(n) { pathX[it] - evenX[it] }
        val y = DoubleArray(n) { pathY[it] - evenY[it] }
        val turn = DoubleArray(n) { pathT[it] - evenT[it] }

        fun fits(i: Int, z: Double, f: Double): Boolean {
            val ox = x[i] * f
            val oy = y[i] * f
            val c = cos(turn[i] * f)
            val s = sin(turn[i] * f)
            val corners = arrayOf(-1.0 to -1.0, 1.0 to -1.0, -1.0 to 1.0, 1.0 to 1.0)
            for ((sx, sy) in corners) {
                val qx = (sx * w) / (2.0 * z) + ox
                val qy = (sy * h) / (2.0 * z) + oy
                if (abs(c * qx - s * qy) > w * 0.5 + 1e-6 || abs(s * qx + c * qy) > h * 0.5 + 1e-6) {
                    return false
                }
            }
            return true
        }

        fun need(i: Int, f: Double = 1.0): Double {
            if (fits(i, 1.0, f)) return 1.0
            if (!fits(i, 4.0, f)) return Double.POSITIVE_INFINITY
            var lo = 1.0
            var hi = 4.0
            repeat(30) {
                val mid = (lo + hi) * 0.5
                if (fits(i, mid, f)) hi = mid else lo = mid
            }
            return hi
        }

        if (steady.crop) {
            for (i in 0 until n) {
                if (need(i) <= MAX_ZOOM) continue
                var lo = 0.0
                var hi = 1.0
                repeat(20) {
                    val mid = (lo + hi) * 0.5
                    if (need(i, mid) <= MAX_ZOOM) lo = mid else hi = mid
                }
                x[i] *= lo
                y[i] *= lo
                turn[i] *= lo
            }
        }

        var zoom = 1.0
        var pad = 1.0
        if (steady.crop) {
            for (i in 0 until n) zoom = max(zoom, need(i))
        } else {
            for (i in 0 until n) {
                val spread = abs(sin(turn[i])) * (w + h) * 0.5
                pad = max(pad, max(1.0 + 2.0 * (abs(x[i]) + spread) / w, 1.0 + 2.0 * (abs(y[i]) + spread) / h))
            }
        }
        return SteadyPlan(zoom = zoom, pad = pad, xPx = x, yPx = y, turnRad = turn)
    }

    /** Convenience angle converter for GLSL shaders / matrices. */
    fun radToDeg(rad: Double): Double = rad * 180.0 / PI
}
