package app.pi.film.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1:1 pure Kotlin port of OpenFilm `packages/openfilm/src/sound-effects.mjs` core DSP:
 * - Audio EQ Cookbook two-pole biquad filters (`low` 180Hz Q=0.65, `bell` 1100Hz Q=0.55, `high` 5000Hz Q=0.65)
 * - Denormal protection (`NONE = 1e-20`)
 * - Stereo channel routing (`left`, `right`, `mono`, `swap`) and pan `balance` (-1..1)
 *
 * Pure JVM math (zero Android deps) so it can be verified directly in JUnit and wrapped by
 * Media3 `BaseAudioProcessor` for real-time playback and hardware export.
 */
data class BiquadCoeffs(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
)

class BiquadFilterState(private val coeffs: BiquadCoeffs) {
    private var l1 = 0.0
    private var l2 = 0.0
    private var r1 = 0.0
    private var r2 = 0.0

    fun reset() {
        l1 = 0.0; l2 = 0.0; r1 = 0.0; r2 = 0.0
    }

    fun processStereoInPlace(left: FloatArray, right: FloatArray, length: Int = minOf(left.size, right.size)) {
        val b0 = coeffs.b0
        val b1 = coeffs.b1
        val b2 = coeffs.b2
        val a1 = coeffs.a1
        val a2 = coeffs.a2
        var sL1 = l1; var sL2 = l2; var sR1 = r1; var sR2 = r2
        val n = length.coerceIn(0, minOf(left.size, right.size))
        for (i in 0 until n) {
            val xl = left[i].toDouble()
            val xr = right[i].toDouble()
            val yl = b0 * xl + sL1
            val yr = b0 * xr + sR1
            sL1 = b1 * xl - a1 * yl + sL2
            sL2 = b2 * xl - a2 * yl
            sR1 = b1 * xr - a1 * yr + sR2
            sR2 = b2 * xr - a2 * yr
            left[i] = if (yl > NONE || yl < -NONE) yl.toFloat() else 0f
            right[i] = if (yr > NONE || yr < -NONE) yr.toFloat() else 0f
        }
        l1 = if (sL1 * sL1 > 1e-60) sL1 else 0.0
        l2 = if (sL2 * sL2 > 1e-60) sL2 else 0.0
        r1 = if (sR1 * sR1 > 1e-60) sR1 else 0.0
        r2 = if (sR2 * sR2 > 1e-60) sR2 else 0.0
    }

    companion object {
        const val NONE = 1e-20
    }
}

object FilmAudioDsp {

    private const val SQRT1_2 = 0.7071067811865476

    /** Exact port of OpenFilm `twoPoles(rate, { low, high, bell, under, over, db, q })`. */
    fun twoPoles(
        sampleRate: Int,
        freqHz: Double,
        mode: String, // "low" | "high" | "bell" | "under" (lowpass) | "over" (highpass)
        db: Double = 0.0,
        q: Double = SQRT1_2,
    ): BiquadCoeffs {
        val w = (2.0 * PI * freqHz) / sampleRate.coerceAtLeast(8000)
        val c = cos(w)
        val al = sin(w) / (2.0 * q.coerceAtLeast(0.05))
        val a = 10.0.pow(db / 40.0)
        val k = 2.0 * sqrt(a) * al
        val n: DoubleArray = when (mode) {
            "low" -> doubleArrayOf(
                a * (a + 1.0 - (a - 1.0) * c + k),
                2.0 * a * (a - 1.0 - (a + 1.0) * c),
                a * (a + 1.0 - (a - 1.0) * c - k),
                a + 1.0 + (a - 1.0) * c + k,
                -2.0 * (a - 1.0 + (a + 1.0) * c),
                a + 1.0 + (a - 1.0) * c - k,
            )
            "high" -> doubleArrayOf(
                a * (a + 1.0 + (a - 1.0) * c + k),
                -2.0 * a * (a - 1.0 + (a + 1.0) * c),
                a * (a + 1.0 + (a - 1.0) * c - k),
                a + 1.0 - (a - 1.0) * c + k,
                2.0 * (a - 1.0 - (a + 1.0) * c),
                a + 1.0 - (a - 1.0) * c - k,
            )
            "bell" -> doubleArrayOf(
                1.0 + al * a, -2.0 * c, 1.0 - al * a,
                1.0 + al / a, -2.0 * c, 1.0 - al / a,
            )
            "over" -> doubleArrayOf(
                (1.0 + c) * 0.5, -(1.0 + c), (1.0 + c) * 0.5,
                1.0 + al, -2.0 * c, 1.0 - al,
            )
            else -> doubleArrayOf(
                (1.0 - c) * 0.5, 1.0 - c, (1.0 - c) * 0.5,
                1.0 + al, -2.0 * c, 1.0 - al,
            )
        }
        return BiquadCoeffs(n[0] / n[3], n[1] / n[3], n[2] / n[3], n[4] / n[3], n[5] / n[3])
    }

    /** Exact port of OpenFilm `equalizer({ low, mid, high }, rate)`. */
    fun buildEqualizer(sampleRate: Int, lowDb: Double, midDb: Double, highDb: Double): List<BiquadFilterState> {
        val out = ArrayList<BiquadFilterState>(3)
        if (abs(lowDb) > 1e-4) out.add(BiquadFilterState(twoPoles(sampleRate, 180.0, "low", lowDb.coerceIn(-24.0, 24.0), 0.65)))
        if (abs(midDb) > 1e-4) out.add(BiquadFilterState(twoPoles(sampleRate, 1100.0, "bell", midDb.coerceIn(-24.0, 24.0), 0.55)))
        if (abs(highDb) > 1e-4) out.add(BiquadFilterState(twoPoles(sampleRate, 5000.0, "high", highDb.coerceIn(-24.0, 24.0), 0.65)))
        return out
    }

    /** Exact port of OpenFilm `channels` routing (`left`, `right`, `mono`, `swap`) and `balance` (-1..1). */
    fun applyChannelsAndBalance(
        left: FloatArray,
        right: FloatArray,
        mode: String? = null,
        balance: Double = 0.0,
        length: Int = minOf(left.size, right.size),
    ) {
        val bal = balance.coerceIn(-1.0, 1.0)
        val gainL = if (bal > 0.0) (1.0 - bal).toFloat() else 1f
        val gainR = if (bal < 0.0) (1.0 + bal).toFloat() else 1f
        val n = length.coerceIn(0, minOf(left.size, right.size))
        for (i in 0 until n) {
            val l0 = left[i]
            val r0 = right[i]
            val (l1, r1) = when (mode?.lowercase()) {
                "left" -> l0 to l0
                "right" -> r0 to r0
                "mono" -> {
                    val m = (l0 + r0) * 0.5f
                    m to m
                }
                "swap" -> r0 to l0
                else -> l0 to r0
            }
            left[i] = l1 * gainL
            right[i] = r1 * gainR
        }
    }
}

/**
 * 1:1 pure Kotlin port of OpenFilm `VoiceClean` (`packages/openfilm/src/sound-effects.mjs`):
 * 75 Hz Butterworth high-pass filter removes rumble, followed by a linked stereo soft expander
 * that attenuates room noise between spoken phrases.
 */
class VoiceCleanFilter(
    amount: Double,
    sampleRate: Int,
) {
    private val rate = sampleRate.coerceAtLeast(8000).toDouble()
    private var wet = amount.coerceIn(0.0, 1.0)
    private val b: Double
    private val a1: Double
    private val a2: Double
    private val attack: Double
    private val release: Double
    private val smooth: Double
    private var l1 = 0.0
    private var l2 = 0.0
    private var r1 = 0.0
    private var r2 = 0.0
    private var env = 0.0
    private var level = 1.0

    init {
        val k = kotlin.math.tan(PI * 75.0 / rate)
        val sqrt2 = sqrt(2.0)
        b = 1.0 / (1.0 + sqrt2 * k + k * k)
        a1 = 2.0 * (k * k - 1.0) * b
        a2 = (1.0 - sqrt2 * k + k * k) * b
        attack = 1.0 - kotlin.math.exp(-1.0 / (rate * 0.0015))
        release = 1.0 - kotlin.math.exp(-1.0 / (rate * 0.060))
        smooth = 1.0 - kotlin.math.exp(-1.0 / (rate * 0.003))
    }

    fun reset() {
        l1 = 0.0; l2 = 0.0; r1 = 0.0; r2 = 0.0; env = 0.0; level = 1.0
    }

    fun setAmount(amount: Double) {
        wet = amount.coerceIn(0.0, 1.0)
    }

    fun processStereoInPlace(left: FloatArray, right: FloatArray, length: Int = minOf(left.size, right.size)) {
        val n = length.coerceIn(0, minOf(left.size, right.size))
        for (i in 0 until n) {
            val x = left[i].toDouble()
            val y = right[i].toDouble()
            val l = b * x + l1
            val r = b * y + r1
            l1 = -2.0 * b * x - a1 * l + l2
            l2 = b * x - a2 * l
            r1 = -2.0 * b * y - a1 * r + r2
            r2 = b * y - a2 * r
            val peak = maxOf(abs(l), abs(r))
            env += (peak - env) * (if (peak > env) attack else release)
            val t = ((env - 0.002) / 0.016).coerceIn(0.0, 1.0)
            level += (0.20 + 0.80 * t * t * (3.0 - 2.0 * t) - level) * smooth
            left[i] = (x + wet * (level * l - x)).toFloat()
            right[i] = (y + wet * (level * r - y)).toFloat()
        }
    }
}

/**
 * 1:1 pure Kotlin port of OpenFilm `Voice` (`packages/openfilm/src/sound-effects.mjs` lines 460-567):
 * - Tone shaping: HPF `45 + 40*a`, mud cut `270Hz -3.2*a`, clarity `3000Hz +4*a`, air `9000Hz +3.5*a`
 * - Lookahead 5ms-piece RMS auto-leveler (`LEVEL_AROUND=7`, `VOICE_BEFORE=150`, `VOICE_AFTER=20`)
 * - Dynamic sibilance de-esser above `5500Hz`
 */
class VoiceEnhanceFilter(
    amount: Double,
    sampleRate: Int,
) {
    private val a = amount.coerceIn(0.0, 1.0)
    private val toneFilters = listOf(
        BiquadFilterState(FilmAudioDsp.twoPoles(sampleRate, 45.0 + 40.0 * a, "over")),
        BiquadFilterState(FilmAudioDsp.twoPoles(sampleRate, 270.0, "bell", db = -3.2 * a, q = 0.9)),
        BiquadFilterState(FilmAudioDsp.twoPoles(sampleRate, 3000.0, "bell", db = 4.0 * a, q = 0.7)),
        BiquadFilterState(FilmAudioDsp.twoPoles(sampleRate, 9000.0, "high", db = 3.5 * a, q = 0.7)),
    )
    private val hissFilter = BiquadFilterState(FilmAudioDsp.twoPoles(sampleRate, 5500.0, "over"))
    private val pieceSize = (sampleRate * 0.005).toInt().coerceAtLeast(32)
    private val ahead = VOICE_AFTER + 1
    /** Lookahead latency in audio frames (matches OpenFilm `(ahead + 1) * PIECE`). */
    val latencyFrames: Int = (ahead + 1) * pieceSize
    private val held = ahead + 2
    private val kept = VOICE_BEFORE + VOICE_AFTER + 2
    private val lBuf = FloatArray(held * pieceSize)
    private val rBuf = FloatArray(held * pieceSize)
    private val hlBuf = FloatArray(held * pieceSize)
    private val hrBuf = FloatArray(held * pieceSize)
    private val level = DoubleArray(kept)
    private val high = DoubleArray(kept)
    private val tmpL = FloatArray(pieceSize)
    private val tmpR = FloatArray(pieceSize)
    private val tmpHl = FloatArray(pieceSize)
    private val tmpHr = FloatArray(pieceSize)
    private var filled = 0
    private var turn = 0
    private var g0 = 1.0
    private var g1 = 1.0
    private var h0 = 1.0
    private var h1 = 1.0

    fun reset() {
        toneFilters.forEach { it.reset() }
        hissFilter.reset()
        lBuf.fill(0f); rBuf.fill(0f); hlBuf.fill(0f); hrBuf.fill(0f)
        level.fill(0.0); high.fill(0.0)
        filled = 0; turn = 0; g0 = 1.0; g1 = 1.0; h0 = 1.0; h1 = 1.0
    }

    fun processStereoInPlace(left: FloatArray, right: FloatArray, length: Int = minOf(left.size, right.size)) {
        val total = length.coerceIn(0, minOf(left.size, right.size))
        var i = 0
        while (i < total) {
            val n = minOf(total - i, pieceSize - filled)
            val at = mod(turn, held) * pieceSize + filled
            for (k in 0 until n) {
                tmpL[k] = left[i + k]
                tmpR[k] = right[i + k]
            }
            for (f in toneFilters) f.processStereoInPlace(tmpL, tmpR, length = n)
            for (k in 0 until n) {
                lBuf[at + k] = tmpL[k]
                rBuf[at + k] = tmpR[k]
                tmpHl[k] = tmpL[k]
                tmpHr[k] = tmpR[k]
            }
            hissFilter.processStereoInPlace(tmpHl, tmpHr, length = n)
            for (k in 0 until n) {
                hlBuf[at + k] = tmpHl[k]
                hrBuf[at + k] = tmpHr[k]
            }

            val fromBase = mod(turn - ahead - 1, held) * pieceSize + filled
            for (k in 0 until n) {
                val u = (filled + k).toDouble() / pieceSize
                val g = g0 + (g1 - g0) * u
                val h = 1.0 - (h0 + (h1 - h0) * u)
                val idx = fromBase + k
                left[i + k] = ((lBuf[idx] - hlBuf[idx] * h) * g).toFloat()
                right[i + k] = ((rBuf[idx] - hrBuf[idx] * h) * g).toFloat()
            }
            filled += n
            i += n
            if (filled == pieceSize) {
                updatePieceGains()
                filled = 0
                turn++
            }
        }
    }

    private fun updatePieceGains() {
        val at = mod(turn, held) * pieceSize
        var p = 0.0
        var q = 0.0
        for (i in at until at + pieceSize) {
            val l = lBuf[i].toDouble(); val r = rBuf[i].toDouble()
            val hl = hlBuf[i].toDouble(); val hr = hrBuf[i].toDouble()
            p += l * l + r * r
            q += hl * hl + hr * hr
        }
        level[mod(turn, kept)] = p / (2.0 * pieceSize)
        high[mod(turn, kept)] = q / (2.0 * pieceSize)
        g0 = g1
        h0 = h1
        val o = turn - ahead + 1
        var sum = 0.0
        var count = 0
        for (j in (o - VOICE_BEFORE)..turn) {
            val v = level[mod(j, kept)]
            if (v > 1e-9) { sum += v; count++ }
        }
        val gate = if (count > 0) (sum / count) * 0.1 else 0.0
        sum = 0.0; count = 0
        for (j in (o - VOICE_BEFORE)..turn) {
            val v = level[mod(j, kept)]
            if (v > 1e-9 && v >= gate) { sum += v; count++ }
        }
        val voice = if (count > 0) sum / count else 0.0
        var now = 0.0
        var hiss = 0.0
        var weight = 0.0
        for (j in -LEVEL_AROUND..LEVEL_AROUND) {
            val w = (LEVEL_AROUND + 1 - kotlin.math.abs(j)).toDouble()
            now += w * level[mod(o + j, kept)]
            weight += w
            if (j in -2..2) hiss += high[mod(o + j, kept)] / 5.0
        }
        now /= weight
        g1 = 1.0
        h1 = 1.0
        if (voice > 0.0 && now > 0.0) {
            val over = now / (voice * 0.25)
            val down = if (over > 1.0) over.pow(-0.25 * a) else 1.0
            g1 = down * 10.0.pow((4.1 * a) / 20.0)
            val sharp = hiss / (voice * 0.1)
            if (sharp > 1.0) h1 = maxOf(0.35, sharp.pow(-0.4 * a))
        }
    }

    private fun mod(x: Int, m: Int): Int = ((x % m) + m) % m

    companion object {
        const val LEVEL_AROUND = 7
        const val VOICE_BEFORE = 150
        const val VOICE_AFTER = 20
    }
}
