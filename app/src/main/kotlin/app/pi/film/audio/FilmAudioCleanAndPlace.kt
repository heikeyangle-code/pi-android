package app.pi.film.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1:1 pure Kotlin ports of OpenFilm `packages/openfilm/src/sound-effects.mjs`:
 * - [SpectralCleanFilter]: STFT steady-noise reduction & room dereverb (2048/512, 10-stretch min-stats floor)
 * - [PlaceAcoustics]: All 15 room/device acoustics presets (`room`..`wall`), perceptual curves, and echo/drive filter
 */
class SpectralCleanFilter(
    noise: Double = 0.0,
    echo: Double = 0.0,
) {
    private val noiseAmt = noise.coerceIn(0.0, 1.0)
    private val echoAmt = echo.coerceIn(0.0, 1.0)
    private val size = CLEAN_SIZE
    private val hop = CLEAN_HOP
    private val bins = size / 2 + 1
    private val fft = FilmFourier.ofSize(size)
    private val shape = DoubleArray(size) { i -> sin((PI * i) / size) }

    private val round = hop * ceil(size.toDouble() / hop).toInt()
    private val inL = DoubleArray(round)
    private val inR = DoubleArray(round)
    private val outL = DoubleArray(round)
    private val outR = DoubleArray(round)
    private var filled = 0
    private var turn = 0
    private var w = 0
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)

    private val held = CLEAN_AHEAD + 1
    private val res = FloatArray(held * size)
    private val ims = FloatArray(held * size)
    private val kept = CLEAN_AHEAD + ECHO_FROM + ECHO_WINDOWS + 1
    private val power = DoubleArray(kept * bins)
    private val alike = DoubleArray(kept)
    private var alive = 0

    private val lows = DoubleArray(FLOOR_STRETCHES * bins) { Double.POSITIVE_INFINITY }
    private val low = DoubleArray(bins) { Double.POSITIVE_INFINITY }
    private val floor = DoubleArray(bins)
    private val mean = DoubleArray(bins)
    private val tail = DoubleArray(bins)
    private val sum = DoubleArray(bins + 1)
    private val around = DoubleArray(bins + 1)
    private val noises = DoubleArray(bins + 1)
    private val gain = DoubleArray(bins)

    /** Lookahead latency in audio frames (matches OpenFilm `CLEAN_SIZE + CLEAN_AHEAD * CLEAN_HOP`). */
    val latencyFrames: Int = size + CLEAN_AHEAD * hop

    fun reset() {
        inL.fill(0.0); inR.fill(0.0); outL.fill(0.0); outR.fill(0.0)
        filled = 0; turn = 0; w = 0; alive = 0
        res.fill(0f); ims.fill(0f); power.fill(0.0); alike.fill(0.0)
        lows.fill(Double.POSITIVE_INFINITY); low.fill(Double.POSITIVE_INFINITY)
        floor.fill(0.0); mean.fill(0.0); tail.fill(0.0)
        sum.fill(0.0); around.fill(0.0); noises.fill(0.0); gain.fill(1.0)
    }

    fun processStereoInPlace(left: FloatArray, right: FloatArray, length: Int = min(left.size, right.size)) {
        val total = length.coerceIn(0, min(left.size, right.size))
        var i = 0
        while (i < total) {
            val n = min(total - i, hop - filled)
            var j = i
            var wi = w + filled
            while (j < i + n) {
                val l = left[j].toDouble()
                val r = right[j].toDouble()
                left[j] = outL[wi].toFloat()
                right[j] = outR[wi].toFloat()
                outL[wi] = 0.0
                outR[wi] = 0.0
                inL[wi] = l
                inR[wi] = r
                j++
                wi++
            }
            filled += n
            i += n
            if (filled == hop) {
                filled = 0
                turn++
                w = (w + hop) % round
                processWindow()
            }
        }
    }

    private fun sounds(): Boolean {
        val from = (w + round - hop) % round
        var a = 0
        while (a < NOTHING && inL[from + a] == 0.0 && inR[from + a] == 0.0) a++
        var b = 0
        while (b < NOTHING && inL[from + hop - 1 - b] == 0.0 && inR[from + hop - 1 - b] == 0.0) b++
        return a < NOTHING && b < NOTHING
    }

    private fun processWindow() {
        val n = turn
        // Gather windowed frame: left -> re, right -> im.
        var wi = (w + round - size) % round
        for (i in 0 until size) {
            val s = shape[i]
            re[i] = inL[wi] * s
            im[i] = inR[wi] * s
            wi = if (wi + 1 == round) 0 else wi + 1
        }
        fft.forward(re, im)
        val slot = mod(n, held) * size
        val p = mod(n, kept) * bins
        for (k in 0 until size) {
            res[slot + k] = re[k].toFloat()
            ims[slot + k] = im[k].toFloat()
        }
        for (k in 0 until bins) {
            val m = if (k != 0) size - k else 0
            power[p + k] = (re[k] * re[k] + im[k] * im[k] + re[m] * re[m] + im[m] * im[m]) * 0.5
        }
        alive = if (sounds()) alive + 1 else 0
        if (noiseAmt > 0.0) {
            alike[mod(n, kept)] = likeness()
            listen(n)
        }
        val o = n - CLEAN_AHEAD
        weigh(o)
        val back = mod(o, held) * size
        for (k in 0 until bins) {
            val m = if (k != 0) size - k else 0
            val v = gain[k]
            re[k] = res[back + k] * v
            im[k] = ims[back + k] * v
            if (m != k) {
                re[m] = res[back + m] * v
                im[m] = ims[back + m] * v
            }
        }
        fft.inverse(re, im)
        val outGain = 0.5 * 10.0.pow((1.7 * echoAmt) / 20.0)
        var oi = w
        for (i in 0 until size) {
            val g = shape[i] * outGain
            outL[oi] += re[i] * g
            outR[oi] += im[i] * g
            oi = if (oi + 1 == round) 0 else oi + 1
        }
    }

    private fun likeness(): Double {
        var a = 0.0
        var b = 0.0
        var count = 0
        for (k in 1 until bins - 1) {
            val m = size - k
            val lr = re[k] + re[m]; val li = im[k] - im[m]
            val rr = im[k] + im[m]; val ri = re[m] - re[k]
            val each = sqrt((lr * lr + li * li) * (rr * rr + ri * ri))
            if (!(each > 0.0)) continue
            a += (lr * rr + li * ri) / each
            b += (li * rr - lr * ri) / each
            count++
        }
        return if (count > 0) sqrt(a * a + b * b) / count else 1.0
    }

    private fun listen(n: Int) {
        val turnIdx = mod(n, FLOOR_STRETCH)
        if (turnIdx == 0) low.fill(Double.POSITIVE_INFINITY)
        if (alive >= FLOOR_MEAN + size / hop - 1) {
            mean.fill(0.0)
            for (j in 0 until FLOOR_MEAN) {
                val at = mod(n - j, kept) * bins
                for (k in 0 until bins) mean[k] += power[at + k]
            }
            for (k in 0 until bins) if (mean[k] < low[k]) low[k] = mean[k]
        }
        if (turnIdx == FLOOR_STRETCH - 1) {
            val dst = mod(n / FLOOR_STRETCH, FLOOR_STRETCHES) * bins
            System.arraycopy(low, 0, lows, dst, bins)
        }
        System.arraycopy(low, 0, mean, 0, bins)
        var at = 0
        while (at < lows.size) {
            for (k in 0 until bins) if (lows[at + k] < mean[k]) mean[k] = lows[at + k]
            at += bins
        }
        var likeSum = 0.0
        for (j in 0 until FLOOR_MEAN) likeSum += alike[mod(n - j, kept)]
        val up = (FLOOR_UNDER + (FLOOR_UNDER_MONO - FLOOR_UNDER) * (likeSum / FLOOR_MEAN)) / FLOOR_MEAN
        for (k in 0 until bins) mean[k] = if (mean[k] == Double.POSITIVE_INFINITY) 0.0 else mean[k] * up
        floor[0] = mean[0]
        floor[bins - 1] = mean[bins - 1]
        for (k in 1 until bins - 1) floor[k] = (mean[k - 1] + 2.0 * mean[k] + mean[k + 1]) * 0.25
    }

    private fun weigh(o: Int) {
        gain.fill(1.0)
        if (!(noiseAmt > 0.0 || echoAmt > 0.0)) return
        val a2 = mod(o - 2, kept) * bins
        val a1 = mod(o - 1, kept) * bins
        val a0 = mod(o, kept) * bins
        val b1 = mod(o + 1, kept) * bins
        val b2 = mod(o + 2, kept) * bins
        var total = 0.0
        for (k in 0 until bins) {
            total += (power[a2 + k] + 2.0 * power[a1 + k] + 3.0 * power[a0 + k] + 2.0 * power[b1 + k] + power[b2 + k]) / 9.0
            sum[k + 1] = total
        }
        val level = mean
        for (k in 0 until bins) {
            val wide = 1 + (k shr 6)
            val lo = if (k < wide) 0 else k - wide
            val hi = if (k + wide >= bins) bins else k + wide + 1
            level[k] = (sum[hi] - sum[lo]) / (hi - lo)
        }
        if (noiseAmt > 0.0) {
            val over = 1.0 + 1.1 * noiseAmt
            val least = 10.0.pow((-30.0 * noiseAmt) / 20.0)
            around.fill(0.0)
            for (j in -PRESENT..PRESENT) {
                val at = mod(o + j, kept) * bins
                for (k in 0 until bins) around[k + 1] += power[at + k]
            }
            for (k in 0 until bins) {
                around[k + 1] = around[k] + around[k + 1] / (2 * PRESENT + 1)
                noises[k + 1] = noises[k] + floor[k]
            }
            for (k in 0 until bins) {
                val clear = if (level[k] > 0.0) 1.0 - (over * floor[k]) / level[k] else 1.0
                val wide = 4 + (k shr 5)
                val lo = if (k < wide) 0 else k - wide
                val hi = if (k + wide >= bins) bins else k + wide + 1
                val under = noises[hi] - noises[lo]
                val there = if (under > 0.0) ((around[hi] - around[lo]) / under - PRESENT_FROM) / (PRESENT_SURE - PRESENT_FROM) else 1.0
                gain[k] = if (clear > least && there > 0.0) least + (clear - least) * min(1.0, there) else least
            }
        }
        if (echoAmt > 0.0) {
            val share = 0.45 * echoAmt * (1.0 - ECHO_FALL)
            val least = 10.0.pow((-20.0 * echoAmt) / 20.0)
            tail.fill(0.0)
            for (j in ECHO_WINDOWS - 1 downTo 0) {
                val at = mod(o - ECHO_FROM - j, kept) * bins
                for (k in 0 until bins) tail[k] = tail[k] * ECHO_FALL + power[at + k]
            }
            for (k in 0 until bins) {
                val clear = if (level[k] > 0.0) 1.0 - (share * tail[k]) / level[k] else 1.0
                gain[k] *= max(least, clear)
            }
        }
    }

    private fun mod(x: Int, m: Int): Int = ((x % m) + m) % m

    companion object {
        const val CLEAN_SIZE = 2048
        const val CLEAN_HOP = 512
        const val FLOOR_MEAN = 8
        const val FLOOR_STRETCH = 8
        const val FLOOR_STRETCHES = 10
        const val CLEAN_AHEAD = 40
        const val FLOOR_UNDER = 2.34
        const val FLOOR_UNDER_MONO = 3.5
        const val PRESENT = 4
        const val PRESENT_FROM = 1.4
        const val PRESENT_SURE = 2.2
        const val ECHO_FROM = 5
        const val ECHO_WINDOWS = 24
        const val ECHO_FALL = 0.72
        const val NOTHING = 64
    }
}

/**
 * Exact acoustics table & lightweight real-time filter ported from OpenFilm `PLACES_BY_NAME`
 * (`packages/openfilm/src/sound-effects.mjs` lines 1077-1188).
 */
object PlaceAcoustics {

    data class EchoTap(val ms: Double, val level: Double, val dim: Double, val side: Double)

    data class PlacePreset(
        val ring: Double = 0.0,
        val startMs: Double = 0.0,
        val fromHz: Double = 100.0,
        val toHz: Double = 8000.0,
        val dull: Double = 1.0,
        val mostDb: Double = 0.0,
        val echoes: List<EchoTap> = emptyList(),
        val through: List<Pair<Double, Double>>? = null,
        val drive: Double = 0.0,
        val loudDb: Double = 0.0,
    )

    val PRESETS: Map<String, PlacePreset> = linkedMapOf(
        "room" to PlacePreset(0.4, 3.0, 160.0, 8000.0, 1.4, -3.0, listOf(EchoTap(7.0, 0.5, 0.1, -0.5), EchoTap(11.0, 0.42, 0.15, 0.6), EchoTap(17.0, 0.34, 0.2, 0.2), EchoTap(23.0, 0.26, 0.2, -0.7))),
        "bathroom" to PlacePreset(0.9, 2.0, 220.0, 14000.0, 0.7, 0.0, listOf(EchoTap(4.0, 0.6, 0.0, 0.5), EchoTap(6.5, 0.55, 0.0, -0.6), EchoTap(9.5, 0.5, 0.05, 0.3), EchoTap(13.0, 0.4, 0.05, -0.2))),
        "corridor" to PlacePreset(0.8, 9.0, 200.0, 7500.0, 1.2, -1.0, listOf(EchoTap(14.0, 0.6, 0.1, -0.8), EchoTap(28.0, 0.5, 0.15, 0.8), EchoTap(43.0, 0.4, 0.2, -0.7), EchoTap(57.0, 0.3, 0.25, 0.7), EchoTap(72.0, 0.22, 0.3, -0.5))),
        "hall" to PlacePreset(1.6, 22.0, 140.0, 7500.0, 1.8, 0.0, listOf(EchoTap(24.0, 0.3, 0.2, -0.7), EchoTap(33.0, 0.28, 0.2, 0.7), EchoTap(47.0, 0.22, 0.3, 0.3), EchoTap(61.0, 0.18, 0.3, -0.4))),
        "church" to PlacePreset(2.6, 35.0, 120.0, 6000.0, 2.0, 2.0, listOf(EchoTap(41.0, 0.25, 0.3, 0.6), EchoTap(58.0, 0.22, 0.3, -0.6))),
        "cave" to PlacePreset(1.4, 30.0, 100.0, 3800.0, 1.6, 1.0, listOf(EchoTap(110.0, 1.0, 0.45, -0.5), EchoTap(235.0, 0.65, 0.6, 0.6), EchoTap(370.0, 0.4, 0.7, -0.3), EchoTap(520.0, 0.25, 0.8, 0.4))),
        "valley" to PlacePreset(0.0, 0.0, 200.0, 6000.0, 1.0, -1.0, listOf(EchoTap(330.0, 0.62, 0.35, 0.35), EchoTap(660.0, 0.36, 0.55, -0.45), EchoTap(990.0, 0.2, 0.7, 0.5))),
        "stadium" to PlacePreset(1.2, 60.0, 220.0, 5000.0, 1.5, 0.0, listOf(EchoTap(85.0, 0.9, 0.25, -0.4), EchoTap(170.0, 0.75, 0.35, 0.5), EchoTap(290.0, 0.5, 0.5, -0.6), EchoTap(430.0, 0.3, 0.6, 0.6))),
        "phone" to PlacePreset(through = listOf(150.0 to -60.0, 300.0 to -9.0, 420.0 to 0.0, 1200.0 to 1.0, 2400.0 to 5.0, 3200.0 to 1.0, 3500.0 to -12.0, 4000.0 to -60.0), drive = 2.2, loudDb = 1.4),
        "intercom" to PlacePreset(through = listOf(250.0 to -60.0, 420.0 to -10.0, 650.0 to 0.0, 1400.0 to 5.0, 2300.0 to 4.0, 2800.0 to -8.0, 3400.0 to -60.0), drive = 4.0, loudDb = 3.2),
        "radio" to PlacePreset(ring = 0.18, startMs = 2.0, fromHz = 300.0, toHz = 4000.0, dull = 1.0, mostDb = -14.0, through = listOf(100.0 to -50.0, 230.0 to -8.0, 420.0 to 0.0, 1500.0 to 3.0, 3000.0 to 4.0, 4400.0 to -3.0, 5200.0 to -24.0, 6500.0 to -60.0), drive = 1.6, loudDb = 1.2),
        "megaphone" to PlacePreset(mostDb = -11.0, echoes = listOf(EchoTap(95.0, 0.22, 0.4, 0.5), EchoTap(180.0, 0.12, 0.6, -0.5)), through = listOf(250.0 to -60.0, 450.0 to -10.0, 800.0 to 2.0, 1300.0 to 7.0, 2000.0 to 3.0, 2800.0 to 7.0, 3800.0 to 0.0, 5000.0 to -18.0, 7000.0 to -60.0), drive = 5.0, loudDb = 3.2),
        "announcement" to PlacePreset(ring = 1.5, startMs = 40.0, fromHz = 300.0, toHz = 4500.0, dull = 1.5, mostDb = -4.0, echoes = listOf(EchoTap(120.0, 0.5, 0.35, -0.6), EchoTap(240.0, 0.3, 0.5, 0.6), EchoTap(380.0, 0.18, 0.6, -0.3)), through = listOf(120.0 to -50.0, 260.0 to -9.0, 450.0 to 0.0, 1000.0 to 3.0, 2500.0 to 4.0, 4000.0 to 0.0, 5500.0 to -16.0, 8000.0 to -60.0), drive = 1.8, loudDb = 1.4),
        "underwater" to PlacePreset(ring = 0.5, startMs = 4.0, fromHz = 60.0, toHz = 700.0, dull = 0.6, mostDb = -6.0, through = listOf(30.0 to -20.0, 90.0 to 0.0, 230.0 to 5.0, 380.0 to 0.0, 600.0 to -12.0, 1000.0 to -26.0, 2500.0 to -48.0, 6000.0 to -70.0)),
        "wall" to PlacePreset(ring = 0.3, startMs = 5.0, fromHz = 60.0, toHz = 900.0, dull = 1.0, mostDb = -8.0, through = listOf(30.0 to -6.0, 80.0 to 1.0, 180.0 to 2.0, 320.0 to -3.0, 600.0 to -14.0, 1200.0 to -27.0, 3000.0 to -46.0, 8000.0 to -70.0)),
    )

    /** Log-frequency piecewise linear curve evaluator (`along` in OpenFilm). */
    fun along(points: List<Pair<Double, Double>>, freqHz: Double): Double {
        if (freqHz <= points.first().first) return points.first().second
        for (i in 1 until points.size) {
            val (f0, d0) = points[i - 1]
            val (f1, d1) = points[i]
            if (freqHz <= f1) return d0 + (d1 - d0) * (ln(freqHz / f0) / ln(f1 / f0))
        }
        return points.last().second
    }

    /** Soft saturator (`bent` in OpenFilm). */
    fun bent(x: Double): Double {
        if (x > 3.0) return 1.0
        if (x < -3.0) return -1.0
        val s = x * x
        return (x * (27.0 + s)) / (27.0 + 9.0 * s)
    }
}

/**
 * Lightweight real-time place/device filter driven by OpenFilm's [PlaceAcoustics.PRESETS]:
 * applies device band-limiting biquads (when `through != null`), soft saturation `drive`,
 * and exact stereo early-reflection echo taps with wet/dry energy preservation.
 */
class PlaceFilter(
    placeName: String,
    amount: Double,
    sampleRate: Int,
) {
    private val preset = PlaceAcoustics.PRESETS[placeName.lowercase()]
    private val a = amount.coerceIn(0.0, 1.0)
    private val device = preset?.through != null
    private val bandFilters: List<BiquadFilterState>
    private val delayBufL: FloatArray
    private val delayBufR: FloatArray
    private val tapDelays: IntArray
    private val tapGainsL: FloatArray
    private val tapGainsR: FloatArray
    private var cursor = 0
    private val dry: Double
    private val wetScale: Double
    private val drive: Double
    private val loud: Double

    init {
        if (preset == null || a <= 1e-4) {
            bandFilters = emptyList()
            delayBufL = FloatArray(1); delayBufR = FloatArray(1)
            tapDelays = IntArray(0); tapGainsL = FloatArray(0); tapGainsR = FloatArray(0)
            dry = 1.0; wetScale = 0.0; drive = 0.0; loud = 1.0
        } else {
            val sr = sampleRate.coerceAtLeast(8000)
            bandFilters = if (device) {
                val through = preset.through.orEmpty()
                val hpHz = through.firstOrNull { it.second >= -12.0 }?.first ?: preset.fromHz.coerceAtLeast(180.0)
                val lpHz = through.lastOrNull { it.second >= -12.0 }?.first ?: (preset.toHz * 0.65)
                listOf(
                    BiquadFilterState(FilmAudioDsp.twoPoles(sr, hpHz.coerceIn(60.0, 2000.0), "over", q = 0.707)),
                    BiquadFilterState(FilmAudioDsp.twoPoles(sr, lpHz.coerceIn(400.0, sr * 0.45), "under", q = 0.707)),
                )
            } else emptyList()
            val maxMs = preset.echoes.maxOfOrNull { it.ms } ?: (preset.ring * 150.0)
            val bufLen = max(64, ((maxMs / 1000.0) * sr).roundToInt() + 16)
            delayBufL = FloatArray(bufLen)
            delayBufR = FloatArray(bufLen)
            val taps = if (preset.echoes.isNotEmpty()) {
                preset.echoes
            } else if (preset.ring > 0.0) {
                listOf(PlaceAcoustics.EchoTap(preset.startMs + 35.0, 0.32, 0.3, -0.4), PlaceAcoustics.EchoTap(preset.startMs + 85.0, 0.22, 0.4, 0.4))
            } else emptyList()
            tapDelays = IntArray(taps.size) { ((taps[it].ms / 1000.0) * sr).roundToInt().coerceIn(1, bufLen - 1) }
            tapGainsL = FloatArray(taps.size) {
                val side = taps[it].side
                val gl = if (side > 0.0) 1.0 - side else 1.0
                (taps[it].level * gl).toFloat()
            }
            tapGainsR = FloatArray(taps.size) {
                val side = taps[it].side
                val gr = if (side < 0.0) 1.0 + side else 1.0
                (taps[it].level * gr).toFloat()
            }
            val wet = 10.0.pow(preset.mostDb / 20.0) * a
            val together = 1.0 / sqrt(1.0 + wet * wet)
            dry = if (device) 1.0 - a else together
            wetScale = wet * together
            drive = preset.drive * a
            loud = 10.0.pow((preset.loudDb * a) / 20.0)
        }
    }

    fun reset() {
        bandFilters.forEach { it.reset() }
        delayBufL.fill(0f); delayBufR.fill(0f)
        cursor = 0
    }

    fun processStereoInPlace(left: FloatArray, right: FloatArray, length: Int = min(left.size, right.size)) {
        if (preset == null || a <= 1e-4) return
        val n = length.coerceIn(0, min(left.size, right.size))
        val bufLen = delayBufL.size
        // Run band-limiting device filter on a temporary copy when blending dry+wet.
        val procL = if (device) left.copyOfRange(0, n) else left
        val procR = if (device) right.copyOfRange(0, n) else right
        if (device) {
            for (f in bandFilters) f.processStereoInPlace(procL, procR, length = n)
        }
        for (i in 0 until n) {
            val inL = procL[i]
            val inR = procR[i]
            var echoL = 0f
            var echoR = 0f
            for (t in tapDelays.indices) {
                val idx = (cursor + bufLen - tapDelays[t]) % bufLen
                echoL += delayBufL[idx] * tapGainsL[t]
                echoR += delayBufR[idx] * tapGainsR[t]
            }
            delayBufL[cursor] = inL + echoL * 0.25f
            delayBufR[cursor] = inR + echoR * 0.25f
            cursor = if (cursor + 1 == bufLen) 0 else cursor + 1

            var outL = if (device) left[i] * dry + inL * a + echoL * wetScale else inL * dry + echoL * wetScale
            var outR = if (device) right[i] * dry + inR * a + echoR * wetScale else inR * dry + echoR * wetScale
            if (drive > 0.0) {
                outL = PlaceAcoustics.bent(outL * drive) / drive
                outR = PlaceAcoustics.bent(outR * drive) / drive
            }
            left[i] = (outL * loud).toFloat()
            right[i] = (outR * loud).toFloat()
        }
    }
}
