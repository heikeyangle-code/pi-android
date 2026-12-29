package app.pi.film.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 1:1 pure Kotlin port of OpenFilm `packages/openfilm/src/sound-fourier.mjs`.
 *
 * Complex in-place radix-2 Cooley-Tukey FFT for power-of-two sizes >= 4.
 * Supports OpenFilm's stereo packing (left channel in `re`, right channel in `im`)
 * so symmetric real-valued spectral gains process both channels in a single transform.
 */
class FilmFourier(val size: Int) {

    private val cosTable: DoubleArray
    private val sinTable: DoubleArray
    private val turned: IntArray

    init {
        require(size >= 4 && (size and (size - 1)) == 0) { "FFT size must be a power of 2 >= 4, got $size" }
        val half = size shr 1
        cosTable = DoubleArray(half) { i -> cos((2.0 * PI * i) / size) }
        sinTable = DoubleArray(half) { i -> sin((2.0 * PI * i) / size) }
        var bits = 0
        while ((1 shl bits) < size) bits++
        turned = IntArray(size) { i ->
            var r = 0
            for (b in 0 until bits) {
                if ((i and (1 shl b)) != 0) r = r or (1 shl (bits - 1 - b))
            }
            r
        }
    }

    fun forward(re: DoubleArray, im: DoubleArray) {
        val n = size
        for (i in 0 until n) {
            val j = turned[i]
            if (j > i) {
                val a = re[i]; val b = im[i]
                re[i] = re[j]; im[i] = im[j]
                re[j] = a; im[j] = b
            }
        }
        // First two butterfly stages fused (twiddle factors 1 and -i).
        var i = 0
        while (i < n) {
            val ar = re[i] + re[i + 1]; val ai = im[i] + im[i + 1]
            val br = re[i] - re[i + 1]; val bi = im[i] - im[i + 1]
            val cr = re[i + 2] + re[i + 3]; val ci = im[i + 2] + im[i + 3]
            val dr = re[i + 2] - re[i + 3]; val di = im[i + 2] - im[i + 3]
            re[i] = ar + cr; im[i] = ai + ci
            re[i + 1] = br + di; im[i + 1] = bi - dr
            re[i + 2] = ar - cr; im[i + 2] = ai - ci
            re[i + 3] = br - di; im[i + 3] = bi + dr
            i += 4
        }
        var half = 4
        while (half < n) {
            val step = n / (half shl 1)
            var at = 0
            for (k in 0 until half) {
                val c = cosTable[at]
                val s = sinTable[at]
                var idx = k
                while (idx < n) {
                    val j = idx + half
                    val xr = re[j] * c + im[j] * s
                    val xi = im[j] * c - re[j] * s
                    re[j] = re[idx] - xr; im[j] = im[idx] - xi
                    re[idx] += xr; im[idx] += xi
                    idx += half shl 1
                }
                at += step
            }
            half = half shl 1
        }
    }

    fun inverse(re: DoubleArray, im: DoubleArray) {
        // Swapping real and imaginary parts turns forward FFT into inverse FFT.
        forward(im, re)
        val inv = 1.0 / size
        for (i in 0 until size) {
            re[i] *= inv
            im[i] *= inv
        }
    }

    companion object {
        private val cache = HashMap<Int, FilmFourier>()

        @Synchronized
        fun ofSize(size: Int): FilmFourier = cache.getOrPut(size) { FilmFourier(size) }

        fun clearCache() {
            synchronized(this) { cache.clear() }
        }
    }
}
