package app.pi.film.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 1:1 Kotlin port of OpenFilm `plugins/sound/server/restoration.mjs` (local dialogue repair at 48 kHz):
 * [recoverPeaks] (cubic Hermite clipped-peak reconstruction), [windFilter] (state-variable high-pass with
 * fourth-order Butterworth rumble detection) and [roomFilter] (five-band late-reflection attenuation).
 * No latency or buffered output; samples stay floating point.
 */
class FilmRestoration(
    wind: Double = 0.0,
    declip: Double = 0.0,
    room: Double = 0.0,
) {
    private val repair = amount(declip)
    private val rumble: ((FloatArray, FloatArray) -> Unit)? = if (amount(wind) != 0.0) windFilter(amount(wind)) else null
    private val reflections: ((FloatArray, FloatArray) -> Unit)? = if (amount(room) != 0.0) roomFilter(amount(room)) else null

    fun process(left: FloatArray, right: FloatArray) {
        require(left.size == right.size) { "The audio channels must have the same number of samples." }
        if (repair != 0.0) {
            recoverPeaks(left, repair)
            if (right !== left) recoverPeaks(right, repair)
        }
        rumble?.invoke(left, right)
        reflections?.invoke(left, right)
    }

    companion object {
        private const val RATE = 48_000.0
        private val SQRT2 = sqrt(2.0)

        private fun amount(value: Double): Double =
            if (value.isFinite()) min(1.0, max(0.0, value)) else 0.0

        private fun follow(seconds: Double): Double = 1.0 - exp(-1.0 / (RATE * seconds))

        private fun knee(x: Double): Double = when {
            x <= 0.0 -> 0.0
            x >= 1.0 -> 1.0
            else -> x * x * (3.0 - 2.0 * x)
        }

        private fun recoverPeaks(x: FloatArray, wet: Double) {
            var i = 3
            while (i + 3 < x.size) {
                val level = abs(x[i].toDouble())
                if (level < 0.12 || abs(x[i].toDouble() - x[i - 1].toDouble()) <= 1e-6) {
                    i++
                    continue
                }
                var end = i + 1
                while (end < x.size && abs(x[end].toDouble() - x[i].toDouble()) <= 1e-6) end++
                if (end + 2 >= x.size) break
                val count = end - i
                val start = i
                i = end - 1
                if (count < (if (level >= 0.9999) 2 else 3) || count > RATE * 0.005) {
                    i++
                    continue
                }
                val sign = sign(x[start].toDouble())
                val a = sign * x[start - 1].toDouble()
                val b = sign * x[end].toDouble()
                if (a >= level || b >= level || a <= 0.0 || b <= 0.0) {
                    i++
                    continue
                }
                val up = 1.5 * a + sign * (0.5 * x[start - 3].toDouble() - 2.0 * x[start - 2].toDouble())
                val down = 1.5 * b + sign * (0.5 * x[end + 2].toDouble() - 2.0 * x[end + 1].toDouble())
                if (up <= 0.0 || down <= 0.0 || up > down * 8 || down > up * 8 ||
                    level - a > up * 1.25 || level - b > down * 1.25
                ) {
                    i++
                    continue
                }
                val width = count + 1
                val estimate = width * max(up, down) / 4.0
                val scale = wet * min(1.0, min(0.6 * level, 0.5) / estimate)
                for (j in 1 until width) {
                    val t = j.toDouble() / width
                    val u = 1.0 - t
                    val curve = a + (b - a) * t * t * (3.0 - 2.0 * t) + width * t * u * (u * up + t * down)
                    if (curve > level) {
                        x[start + j - 1] = (x[start + j - 1].toDouble() + sign * scale * (curve - level)).toFloat()
                    }
                }
                i++
            }
        }

        private class LowPass(hz: Double, q: Double) {
            private val k = tan(PI * hz / RATE)
            private val norm = 1.0 / (1.0 + k / q + k * k)
            private val b0 = k * k * norm
            private val b1 = 2.0 * b0
            private val a1 = 2.0 * (k * k - 1.0) * norm
            private val a2 = (1.0 - k / q + k * k) * norm
            private var z1 = 0.0
            private var z2 = 0.0

            fun run(x: Double): Double {
                val y = b0 * x + z1
                z1 = b1 * x - a1 * y + z2
                z2 = b0 * x - a2 * y
                return y
            }
        }

        private class HighPass {
            private var s1 = 0.0
            private var s2 = 0.0

            fun run(x: Double, g: Double, norm: Double): Double {
                val high = (x - (SQRT2 + g) * s1 - s2) * norm
                val band = g * high + s1
                s1 += 2.0 * g * high
                s2 += 2.0 * g * band
                return high
            }
        }

        private fun windFilter(wet: Double): (FloatArray, FloatArray) -> Unit {
            val lowL = LowPass(65.0, 0.541196)
            val lowR = LowPass(65.0, 0.541196)
            val subL = LowPass(65.0, 1.306563)
            val subR = LowPass(65.0, 1.306563)
            val highL = HighPass()
            val highR = HighPass()
            val window = follow(0.025)
            val attack = follow(0.018)
            val release = follow(0.15)
            var low = 0.0
            var total = 0.0
            var mix = 0.0
            return { left, right ->
                for (i in 0 until left.size) {
                    val l = left[i].toDouble()
                    val r = right[i].toDouble()
                    val x = subL.run(lowL.run(l))
                    val y = subR.run(lowR.run(r))
                    low += window * (x * x + y * y - low)
                    total += window * (l * l + r * r - total)
                    val target = wet * knee((low / (total + 1e-5) - 0.06) / 0.24)
                    mix += (target - mix) * (if (target > mix) attack else release)
                    val g = PI * max(10.0, 105.0 * mix) / RATE
                    val norm = 1.0 / (1.0 + SQRT2 * g + g * g)
                    val blend = knee(mix * 10.5)
                    left[i] = (l + blend * (highL.run(l, g, norm) - l)).toFloat()
                    right[i] = (r + blend * (highR.run(r, g, norm) - r)).toFloat()
                }
            }
        }

        private class RoomBand(hz: Double) {
            val coefficient: Double = 1.0 - exp(-2.0 * PI * hz / RATE)
            var l = 0.0
            var r = 0.0
            var fast = 0.0
            var body = 0.0
            var memory = 0.0
            var cut = 0.0
        }

        private fun roomFilter(wet: Double): (FloatArray, FloatArray) -> Unit {
            val bands = listOf(240.0, 650.0, 1750.0, 4800.0, Double.POSITIVE_INFINITY).map { RoomBand(it) }
            val fast = follow(0.004)
            val body = follow(0.022)
            val decay = follow(0.15)
            val reduce = follow(0.014)
            val recover = follow(0.001)
            return { left, right ->
                for (i in 0 until left.size) {
                    val l = left[i].toDouble()
                    val r = right[i].toDouble()
                    var loL = 0.0
                    var loR = 0.0
                    var outL = l
                    var outR = r
                    for (band in bands) {
                        band.l += band.coefficient * (l - band.l)
                        band.r += band.coefficient * (r - band.r)
                        val x = band.l - loL
                        val y = band.r - loR
                        loL = band.l
                        loR = band.r
                        band.fast += fast * (x * x + y * y - band.fast)
                        band.body += body * (band.fast - band.body)
                        val onset = knee((band.fast - band.body * 1.75) / (band.body * 0.8 + 1e-9))
                        band.memory = max(band.body, band.memory * (1.0 - decay))
                        band.memory += onset * recover * (band.body - band.memory)
                        val tail = knee((0.48 * band.memory - band.fast) / (0.43 * band.memory + 1e-10))
                        val target = 0.56 * wet * tail * (1.0 - onset)
                        band.cut += (target - band.cut) * (if (target > band.cut) reduce else recover)
                        outL -= band.cut * x
                        outR -= band.cut * y
                    }
                    left[i] = outL.toFloat()
                    right[i] = outR.toFloat()
                }
            }
        }
    }
}
