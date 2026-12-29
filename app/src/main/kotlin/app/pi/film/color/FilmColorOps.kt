package app.pi.film.color

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** One OpenColorIO color op (fields mirror OpenFilm `color/ctf.mjs` op objects). */
class FilmColorOp(val type: String) {
    var style: String = ""
    var inverse: Boolean = false
    var matrix: DoubleArray? = null
    var offset: DoubleArray? = null
    var minIn: Double? = null
    var maxIn: Double? = null
    var minOut: Double? = null
    var maxOut: Double? = null
    var base: Double = 10.0
    var logParams: Array<DoubleArray>? = null
    var expParams: Array<DoubleArray>? = null
    var slope: DoubleArray? = null
    var power: DoubleArray? = null
    var saturation: Double = 1.0
    var exposure: Double = 0.0
    var contrast: Double = 1.0
    var gamma: Double = 1.0
    var pivot: Double = 0.18
    var logExposureStep: Double = 0.088
    var logMidGray: Double = 0.435
    var primary: FilmColorGrading.PrimaryOp? = null
    var tone: FilmColorGrading.ToneOp? = null
    var rgbCurve: FilmColorGrading.RgbCurveOp? = null
    var hueCurve: FilmColorGrading.HueCurveOp? = null
    var ffParams: DoubleArray? = null
    var lutSize: Int = 0
    var lutValues: FloatArray? = null
    var hueAdjust: Boolean = false
    var halfDomain: Boolean = false
    var interpolation: String = "trilinear"
    var key: FilmColorKey? = null
    var keyedOps: List<FilmColorOp>? = null
    var blend: Double? = null // imported LUT strength (1 = full)
    var blendOps: List<FilmColorOp>? = null
}

data class FilmColorKey(
    val color: DoubleArray,
    val hue: Double = 15.0,
    val saturation: Double = 40.0,
    val brightness: Double = 60.0,
    val soft: Double = 30.0,
    val invert: Boolean = false,
)

data class FilmBakedLut(val size: Int, val lut: FloatArray, val shaper: FilmShaper? = null)
data class FilmShaper(val min: Double, val max: Double)

/** 1:1 port of OpenFilm `color/ops.mjs` + `color/ctf.mjs` + `color/key.mjs`. */
object FilmColorOps {
    private fun f(x: Double): Double = x.toFloat().toDouble()
    private fun max0(x: Double): Double = if (x > 0.0) x else 0.0
    private const val FLT_MIN = 1.1754943508222875e-38
    private fun aboveZero(x: Double): Double = if (x > FLT_MIN) x else FLT_MIN
    private fun clamp01(x: Double): Double = if (x > 0.0) (if (x < 1.0) x else 1.0) else 0.0

    fun compile(ops: List<FilmColorOp>): (DoubleArray) -> Unit {
        val steps = ops.mapNotNull { compileOp(it) }
        return { v -> for (s in steps) s(v) }
    }

    private fun compileOp(op: FilmColorOp): ((DoubleArray) -> Unit)? {
        when (op.type) {
            "matrix" -> {
                val m = op.matrix!!
                val o = op.offset ?: doubleArrayOf(0.0, 0.0, 0.0)
                return { v ->
                    val r = v[0]; val g = v[1]; val b = v[2]
                    v[0] = m[0] * r + m[1] * g + m[2] * b + o[0]
                    v[1] = m[3] * r + m[4] * g + m[5] * b + o[1]
                    v[2] = m[6] * r + m[7] * g + m[8] * b + o[2]
                }
            }
            "range" -> return range(op)
            "log" -> return log(op)
            "exponent" -> return exponent(op)
            "cdl" -> return cdl(op)
            "exposureContrast" -> return exposureContrast(op)
            "gradingPrimary" -> return FilmColorGrading.gradingPrimary(op.primary!!)
            "gradingTone" -> return FilmColorGrading.gradingTone(op.tone!!)
            "gradingRGBCurve" -> return FilmColorGrading.gradingRgbCurve(op.rgbCurve!!)
            "gradingHueCurve" -> return FilmColorGrading.gradingHueCurve(op.hueCurve!!)
            "fixedFunction" -> return FilmColorGrading.fixedFunction(op.style, op.ffParams ?: DoubleArray(0))
            "lut1d" -> return if (op.halfDomain) lut1DHalf(op) else lut1D(op)
            "lut3d" -> return if (op.interpolation == "tetrahedral") lut3DTetrahedral(op) else lut3DTrilinear(op)
            "blend" -> {
                val inner = compile(op.blendOps ?: emptyList())
                val k = (op.blend ?: 1.0).coerceIn(0.0, 1.0)
                val out = DoubleArray(3)
                return { v ->
                    out[0] = v[0]; out[1] = v[1]; out[2] = v[2]
                    inner(out)
                    for (c in 0..2) v[c] += (out[c] - v[c]) * k
                }
            }
            "keyed" -> {
                val inner = compile(op.keyedOps!!)
                val weight = keyWeight(op.key!!)
                val out = DoubleArray(3)
                return { v ->
                    val k = weight(v[0], v[1], v[2])
                    if (k > 0.0) {
                        out[0] = v[0]; out[1] = v[1]; out[2] = v[2]
                        inner(out)
                        for (c in 0..2) v[c] += (out[c] - v[c]) * k
                    }
                }
            }
            else -> throw IllegalArgumentException("unknown color op '${op.type}'")
        }
    }

    private fun range(op: FilmColorOp): (DoubleArray) -> Unit {
        val minIn = op.minIn; val maxIn = op.maxIn; val minOut = op.minOut; val maxOut = op.maxOut
        if (minIn == null) return { v -> for (c in 0..2) v[c] = if (v[c] < maxOut!!) v[c] else maxOut }
        if (maxIn == null) return { v -> for (c in 0..2) v[c] = if (v[c] > minOut!!) v[c] else minOut }
        val scale = (maxOut!! - minOut!!) / (maxIn - minIn)
        val offset = minOut - scale * minIn
        return { v ->
            for (c in 0..2) {
                val t = v[c] * scale + offset
                v[c] = if (t > minOut) (if (t < maxOut) t else maxOut) else minOut
            }
        }
    }

    private fun log(op: FilmColorOp): (DoubleArray) -> Unit {
        val inverse = op.style in listOf("antiLog10", "antiLog2", "logToLin", "cameraLogToLin")
        val camera = op.style == "cameraLinToLog" || op.style == "cameraLogToLin"
        val log2Base = log2(op.base)
        class Ch(
            val logSlope: Double, val logOffset: Double, val linSlope: Double, val linOffset: Double,
            val linBreak: Double, val linearSlope: Double, val linearOffset: Double, val logBreak: Double,
        )
        val ch = (op.logParams ?: Array(3) { doubleArrayOf(1.0, 0.0, 1.0, 0.0) }).map { p ->
            val logSlope = p[0]; val logOffset = p[1]; val linSlope = p[2]; val linOffset = p[3]
            val linBreak = if (p.size > 4) p[4] else 0.0
            var linearSlope = 0.0; var linearOffset = 0.0; var logBreak = 0.0
            if (camera) {
                linearSlope = if (p.size > 5) p[5] else (logSlope * linSlope) / ((linSlope * linBreak + linOffset) * Math.log(op.base))
                logBreak = (log2(linSlope * linBreak + linOffset) * logSlope) / log2Base + logOffset
                linearOffset = logBreak - linearSlope * linBreak
            }
            Ch(logSlope, logOffset, linSlope, linOffset, linBreak, linearSlope, linearOffset, logBreak)
        }
        if (!inverse) {
            return { v ->
                for (i in 0..2) {
                    val c = ch[i]; val x = v[i]
                    v[i] = if (camera && x < c.linBreak) c.linearSlope * x + c.linearOffset
                    else (log2(aboveZero(x * c.linSlope + c.linOffset)) * c.logSlope) / log2Base + c.logOffset
                }
            }
        }
        return { v ->
            for (i in 0..2) {
                val c = ch[i]; val y = v[i]
                v[i] = if (camera && y < c.logBreak) (y - c.linearOffset) / c.linearSlope
                else (2.0.pow(((y - c.logOffset) * log2Base) / c.logSlope) - c.linOffset) / c.linSlope
            }
        }
    }

    private data class MonCurve(val gamma: Double, val offset: Double, val brk: Double, val slope: Double, val scale: Double)

    private fun monCurve(p: DoubleArray, reverse: Boolean): MonCurve {
        val eps = 1e-6
        val gamma = max(p[0], 1.0 + eps)
        val offset = max(p[1], eps)
        return if (!reverse) {
            MonCurve(
                gamma = f(gamma),
                offset = f(offset / (1.0 + offset)),
                brk = f(offset / (gamma - 1.0)),
                slope = f(((gamma - 1.0) / offset) * ((offset * gamma) / ((gamma - 1.0) * (1.0 + offset))).pow(gamma)),
                scale = f(1.0 / (1.0 + offset)),
            )
        } else {
            MonCurve(
                gamma = f(1.0 / gamma),
                offset = f(offset),
                brk = f(((offset * gamma) / ((gamma - 1.0) * (1.0 + offset))).pow(gamma)),
                slope = f(((gamma - 1.0) / offset).pow(gamma - 1.0) * ((1.0 + offset) / gamma).pow(gamma)),
                scale = f(1.0 + offset),
            )
        }
    }

    private fun exponent(op: FilmColorOp): (DoubleArray) -> Unit {
        val reverse = op.style.endsWith("Rev")
        val mirror = op.style.contains("Mirror")
        val params = op.expParams ?: Array(3) { doubleArrayOf(1.0) }
        if (op.style.startsWith("basic")) {
            val g = DoubleArray(3) { f(if (reverse) 1.0 / params[it][0] else params[it][0]) }
            if (mirror) return { v -> for (c in 0..2) v[c] = (if (v[c] < 0.0) -1.0 else 1.0) * abs(v[c]).pow(g[c]) }
            if (op.style.contains("PassThru")) return { v -> for (c in 0..2) if (v[c] > 0.0) v[c] = v[c].pow(g[c]) }
            return { v -> for (c in 0..2) v[c] = max0(v[c]).pow(g[c]) }
        }
        val k = params.map { monCurve(it, reverse) }
        fun curve(x: Double, p: MonCurve): Double =
            if (reverse) (if (x <= p.brk) x * p.slope else x.pow(p.gamma) * p.scale - p.offset)
            else (if (x <= p.brk) x * p.slope else (x * p.scale + p.offset).pow(p.gamma))
        if (mirror) return { v ->
            for (c in 0..2) v[c] = (if (v[c] < 0.0) -1.0 else 1.0) * curve(abs(v[c]), k[c])
        }
        return { v -> for (c in 0..2) v[c] = curve(v[c], k[c]) }
    }

    private fun cdl(op: FilmColorOp): (DoubleArray) -> Unit {
        val clamp = op.style == "Fwd" || op.style == "Rev"
        val reverse = op.style == "Rev" || op.style == "RevNoClamp"
        val slope = op.slope ?: doubleArrayOf(1.0, 1.0, 1.0)
        val offset = op.offset ?: doubleArrayOf(0.0, 0.0, 0.0)
        val power = op.power ?: doubleArrayOf(1.0, 1.0, 1.0)
        val sat = op.saturation
        fun recip(x: Double): Double = 1.0 / max(f(x), f(1e-2))
        fun powStep(v: DoubleArray, p: DoubleArray) {
            for (c in 0..2) {
                v[c] = if (clamp) clamp01(v[c]).pow(p[c]) else if (v[c].isNaN()) 0.0 else if (v[c] < 0.0) v[c] else v[c].pow(p[c])
            }
        }
        fun saturate(v: DoubleArray, s: Double) {
            val luma = 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]
            for (c in 0..2) v[c] = luma + s * (v[c] - luma)
        }
        if (!reverse) {
            return { v ->
                for (c in 0..2) v[c] = v[c] * slope[c] + offset[c]
                powStep(v, power)
                saturate(v, sat)
                if (clamp) for (c in 0..2) v[c] = clamp01(v[c])
            }
        }
        val slopeInv = DoubleArray(3) { recip(slope[it]) }
        val powerInv = DoubleArray(3) { recip(power[it]) }
        val satInv = recip(sat)
        return { v ->
            if (clamp) for (c in 0..2) v[c] = clamp01(v[c])
            saturate(v, satInv)
            powStep(v, powerInv)
            for (c in 0..2) v[c] = (v[c] - offset[c]) * slopeInv[c]
            if (clamp) for (c in 0..2) v[c] = clamp01(v[c])
        }
    }

    private fun exposureContrast(op: FilmColorOp): (DoubleArray) -> Unit {
        val minPivot = 0.001
        val minContrast = 0.001
        val videoOetfPower = 0.54644808743169393
        if (op.style == "log" || op.style == "logRev") {
            val pivot = f(max(0.0, log2(f(max(minPivot, op.pivot)) / 0.18) * op.logExposureStep + op.logMidGray))
            if (op.style == "log") {
                val exposure = f(op.exposure) * f(op.logExposureStep)
                val k = f(max(minContrast, op.contrast * op.gamma))
                val offset = (exposure - pivot) * k + pivot
                return { v -> for (c in 0..2) v[c] = v[c] * k + offset }
            }
            val exposure = f(op.exposure) * f(0.088)
            val kInv = f(max(minContrast, 1.0 / (op.contrast * op.gamma)))
            val negOffset = pivot - pivot * kInv - exposure
            return { v -> for (c in 0..2) v[c] = v[c] * kInv + negOffset }
        }
        val video = op.style == "video" || op.style == "videoRev"
        val k = f(max(minContrast, op.contrast * op.gamma))
        var exposure = 2.0.pow(f(op.exposure))
        var pivot = f(max(minPivot, op.pivot))
        if (video) {
            exposure = exposure.pow(videoOetfPower)
            pivot = pivot.pow(videoOetfPower)
        }
        if (op.style == "linear" || op.style == "video") {
            if (k == 1.0) return { v -> for (c in 0..2) v[c] *= exposure }
            val e = exposure / pivot
            return { v -> for (c in 0..2) v[c] = max0(v[c] * e).pow(k) * pivot }
        }
        if (k == 1.0) return { v -> for (c in 0..2) v[c] /= exposure }
        val kInv = 1.0 / k
        val pOverE = pivot / exposure
        return { v -> for (c in 0..2) v[c] = max0(v[c] / pivot).pow(kInv) * pOverE }
    }

    private fun order3(r: Double, g: Double, b: Double): IntArray {
        val table = intArrayOf(2, 1, 0, 2, 1, 0, 2, 1, 2, 0, 1, 2)
        val i = (if (r > g) 5 else 0) + (if (g > b) 4 else 0) - (if (r > b) 3 else 0) + 3
        return intArrayOf(table[i], table[i + 1], table[i + 2])
    }

    private fun hueAdjusted(lookup: (DoubleArray) -> Unit): (DoubleArray) -> Unit = { v ->
        val ord = order3(v[0], v[1], v[2])
        val mx = ord[0]; val mid = ord[1]; val mn = ord[2]
        val chroma = v[mx] - v[mn]
        val hueFactor = if (chroma == 0.0) 0.0 else (v[mid] - v[mn]) / chroma
        lookup(v)
        v[mid] = hueFactor * (v[mx] - v[mn]) + v[mn]
    }

    private fun lut1D(op: FilmColorOp): (DoubleArray) -> Unit {
        val size = op.lutSize
        val values = op.lutValues!!
        val last = (size - 1).toDouble()
        val lookup: (DoubleArray) -> Unit = { v ->
            for (c in 0..2) {
                var idx = v[c] * last
                idx = if (idx > 0.0) (if (idx < last) idx else last) else 0.0
                val lo = floor(idx).toInt()
                val hi = ceil(idx).toInt()
                val a = values[hi * 3 + c].toDouble()
                v[c] = (values[lo * 3 + c] - a) * (hi - idx) + a
            }
        }
        return if (op.hueAdjust) hueAdjusted(lookup) else lookup
    }

    fun floatToHalf(x: Double): Int {
        val bits = java.lang.Float.floatToRawIntBits(x.toFloat())
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xff
        val mant = bits and 0x7fffff
        if (exp == 0xff) return sign or 0x7c00 or (if (mant != 0) 0x200 else 0)
        val e = exp - 127 + 15
        if (e >= 31) return sign or 0x7c00
        if (e <= 0) {
            if (e < -10) return sign
            val m = mant or 0x800000
            val shift = 14 - e
            var h = m ushr shift
            val rest = m and ((1 shl shift) - 1)
            val halfway = 1 shl (shift - 1)
            if (rest > halfway || (rest == halfway && (h and 1) != 0)) h++
            return sign or h
        }
        var h = (e shl 10) or (mant ushr 13)
        val rest = mant and 0x1fff
        if (rest > 0x1000 || (rest == 0x1000 && (h and 1) != 0)) h++
        return sign or h
    }

    fun halfToFloat(bits: Int): Double {
        val sign = if (bits and 0x8000 != 0) -1.0 else 1.0
        val exp = (bits ushr 10) and 0x1f
        val mant = bits and 0x3ff
        if (exp == 0) return sign * mant * 2.0.pow(-24.0)
        if (exp == 31) return if (mant != 0) Double.NaN else sign * Double.POSITIVE_INFINITY
        return sign * (1.0 + mant / 1024.0) * 2.0.pow((exp - 15).toDouble())
    }

    private fun lut1DHalf(op: FilmColorOp): (DoubleArray) -> Unit {
        val values = op.lutValues!!
        fun lookup1(xIn: Double, c: Int): Double {
            var x = f(xIn)
            var bits = floatToHalf(x)
            if ((bits and 0x7fff) == 0x7c00) {
                bits = (bits and 0x8000) or 0x7bff
                x = halfToFloat(bits)
            }
            var a: Int
            var b: Int
            if (abs(halfToFloat(bits)) > abs(x)) {
                b = bits
                a = bits - 1
            } else {
                a = bits
                b = bits + 1
                if ((b and 0x7fff) == 0x7c00) {
                    b = (b and 0x8000) or 0x7bff
                    x = halfToFloat(b)
                }
            }
            val fa = halfToFloat(a)
            var frac = (x - fa) / (halfToFloat(b) - fa)
            if (frac.isNaN()) frac = 0.0
            val vb = values[b * 3 + c].toDouble()
            return (values[a * 3 + c] - vb) * (1.0 - frac) + vb
        }
        val lookup: (DoubleArray) -> Unit = { v ->
            for (c in 0..2) v[c] = lookup1(v[c], c)
        }
        return if (op.hueAdjust) hueAdjusted(lookup) else lookup
    }

    private fun clampIndex(x: Double, last: Double): Double = if (x > 0.0) (if (x < last) x else last) else 0.0

    private fun lut3DTrilinear(op: FilmColorOp): (DoubleArray) -> Unit {
        val size = op.lutSize
        val values = op.lutValues!!
        val last = (size - 1).toDouble()
        val n2 = size * size
        return { v ->
            val ir = clampIndex(v[0] * last, last)
            val ig = clampIndex(v[1] * last, last)
            val ib = clampIndex(v[2] * last, last)
            val r0 = floor(ir).toInt(); val g0 = floor(ig).toInt(); val b0 = floor(ib).toInt()
            val r1 = ceil(ir).toInt(); val g1 = ceil(ig).toInt(); val b1 = ceil(ib).toInt()
            val dr = ir - r0; val dg = ig - g0; val db = ib - b0
            for (c in 0..2) {
                fun at(r: Int, g: Int, b: Int): Double = values[3 * (r * n2 + g * size + b) + c].toDouble()
                val g00 = at(r0, g0, b0) * (1 - db) + at(r0, g0, b1) * db
                val g01 = at(r0, g1, b0) * (1 - db) + at(r0, g1, b1) * db
                val g10 = at(r1, g0, b0) * (1 - db) + at(r1, g0, b1) * db
                val g11 = at(r1, g1, b0) * (1 - db) + at(r1, g1, b1) * db
                val r0v = g00 * (1 - dg) + g01 * dg
                val r1v = g10 * (1 - dg) + g11 * dg
                v[c] = r0v * (1 - dr) + r1v * dr
            }
        }
    }

    private fun tetrahedral(
        values: FloatArray,
        size: Int,
        index: (Int, Int, Int) -> Int,
        r: Double,
        g: Double,
        b: Double,
        out: DoubleArray,
    ) {
        val last = (size - 1).toDouble()
        val ir = clampIndex(r * last, last)
        val ig = clampIndex(g * last, last)
        val ib = clampIndex(b * last, last)
        val r0 = floor(ir).toInt(); val g0 = floor(ig).toInt(); val b0 = floor(ib).toInt()
        val r1 = ceil(ir).toInt(); val g1 = ceil(ig).toInt(); val b1 = ceil(ib).toInt()
        val fx = ir - r0; val fy = ig - g0; val fz = ib - b0
        val n000 = index(r0, g0, b0)
        val n111 = index(r1, g1, b1)
        val n1: Int; val n2: Int; val w0: Double; val w1: Double; val w2: Double; val w3: Double
        if (fx > fy) {
            if (fy > fz) {
                n1 = index(r1, g0, b0); n2 = index(r1, g1, b0)
                w0 = 1 - fx; w1 = fx - fy; w2 = fy - fz; w3 = fz
            } else if (fx > fz) {
                n1 = index(r1, g0, b0); n2 = index(r1, g0, b1)
                w0 = 1 - fx; w1 = fx - fz; w2 = fz - fy; w3 = fy
            } else {
                n1 = index(r0, g0, b1); n2 = index(r1, g0, b1)
                w0 = 1 - fz; w1 = fz - fx; w2 = fx - fy; w3 = fy
            }
        } else if (fz > fy) {
            n1 = index(r0, g0, b1); n2 = index(r0, g1, b1)
            w0 = 1 - fz; w1 = fz - fy; w2 = fy - fx; w3 = fx
        } else if (fz > fx) {
            n1 = index(r0, g1, b0); n2 = index(r0, g1, b1)
            w0 = 1 - fy; w1 = fy - fz; w2 = fz - fx; w3 = fx
        } else {
            n1 = index(r0, g1, b0); n2 = index(r1, g1, b0)
            w0 = 1 - fy; w1 = fy - fx; w2 = fx - fz; w3 = fz
        }
        for (c in 0..2) {
            out[c] = w0 * values[n000 + c] + w1 * values[n1 + c] + w2 * values[n2 + c] + w3 * values[n111 + c]
        }
    }

    private fun lut3DTetrahedral(op: FilmColorOp): (DoubleArray) -> Unit {
        val size = op.lutSize
        val values = op.lutValues!!
        val n2 = size * size
        val out = DoubleArray(3)
        return { v ->
            tetrahedral(values, size, { r, g, b -> 3 * (r * n2 + g * size + b) }, v[0], v[1], v[2], out)
            v[0] = out[0]; v[1] = out[1]; v[2] = out[2]
        }
    }

    // -------------------------------------------------------------------------------------------------------------
    // Keyed ops (key.mjs)

    fun keyWeight(key: FilmColorKey): (Double, Double, Double) -> Double {
        fun parts(r: Double, g: Double, b: Double): DoubleArray {
            val x = (2 * r - g - b) / 2
            val y = (sqrt(3.0) * (g - b)) / 2
            return doubleArrayOf(
                kotlin.math.atan2(y, x),
                kotlin.math.hypot(x, y),
                0.2126 * r + 0.7152 * g + 0.0722 * b,
            )
        }
        val its = parts(key.color[0], key.color[1], key.color[2])
        val soft = max(0.035, (key.soft / 100.0) * 0.5)
        val hued = key.hue < 100.0 && its[1] > 0.02
        fun smooth(k: Double): Double {
            val t = if (k < 0) 0.0 else if (k > 1) 1.0 else k
            return t * t * (3 - 2 * t)
        }
        fun by(far: Double, range: Double): Double = if (range >= 100.0) 1.0 else 1.0 - smooth((far - range / 100.0) / soft)
        return { r, g, b ->
            val p = parts(r, g, b)
            var k = by(abs(p[1] - its[1]) / 0.3, key.saturation) * by(abs(p[2] - its[2]) / 0.5, key.brightness)
            if (hued && k > 0.0) {
                val turn = abs(p[0] - its[0])
                val far = min(turn, 2 * Math.PI - turn) / Math.PI
                k *= by(far, key.hue) * smooth(p[1] / (0.35 * its[1]))
            }
            if (key.invert) 1.0 - k else k
        }
    }

    // -------------------------------------------------------------------------------------------------------------
    // Bake / shaper

    val DEFAULT_SHAPER = FilmShaper(0.18 * 2.0.pow(-8.0), 0.18 * 2.0.pow(6.0))

    fun shaperEncode(s: FilmShaper, x: Double): Double {
        val lo = log2(s.min)
        val t = (log2(if (x > s.min) (if (x < s.max) x else s.max) else s.min) - lo) / (log2(s.max) - lo)
        return t
    }

    fun shaperDecode(s: FilmShaper, t: Double): Double = 2.0.pow(log2(s.min) + t * (log2(s.max) - log2(s.min)))

    fun bake(ops: List<FilmColorOp>, size: Int = 65, shaper: FilmShaper? = null): FilmBakedLut {
        require(size in 2..129) { "bake: size $size is not 2 to 129" }
        if (shaper != null) require(shaper.min > 0 && shaper.max > shaper.min) { "bake: the shaper needs 0 < min < max" }
        val run = compile(ops)
        val axis = DoubleArray(size) { i ->
            if (shaper != null) shaperDecode(shaper, i.toDouble() / (size - 1)) else i.toDouble() / (size - 1)
        }
        val lut = FloatArray(size * size * size * 3)
        val out = DoubleArray(3)
        var k = 0
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    out[0] = axis[r]; out[1] = axis[g]; out[2] = axis[b]
                    run(out)
                    lut[k++] = out[0].toFloat()
                    lut[k++] = out[1].toFloat()
                    lut[k++] = out[2].toFloat()
                }
            }
        }
        return FilmBakedLut(size, lut, shaper)
    }

    fun sampleBaked(baked: FilmBakedLut, r: Double, g: Double, b: Double, out: DoubleArray) {
        var rr = r; var gg = g; var bb = b
        baked.shaper?.let { s ->
            rr = shaperEncode(s, rr); gg = shaperEncode(s, gg); bb = shaperEncode(s, bb)
        }
        val size = baked.size
        tetrahedral(baked.lut, size, { ri, gi, bi -> 3 * (ri + size * (gi + size * bi)) }, rr, gg, bb, out)
    }

    // -------------------------------------------------------------------------------------------------------------
    // CSS `--color-*` adjust layer ops (adjust.mjs) — builds the same OCIO ops OpenFilm writes into looks/shot-<id>.ctf

    val ADJUST_KEYS = listOf(
        "temperature", "tint", "exposure", "contrast", "highlights", "shadows", "whites", "blacks",
        "brilliance", "saturation", "vibrance", "fade",
    )
    private val ADJUST_RANGE = mapOf(
        "temperature" to (-100.0 to 100.0), "tint" to (-100.0 to 100.0), "exposure" to (-4.0 to 4.0),
        "contrast" to (-100.0 to 100.0), "highlights" to (-100.0 to 100.0), "shadows" to (-100.0 to 100.0),
        "whites" to (-100.0 to 100.0), "blacks" to (-100.0 to 100.0), "brilliance" to (-100.0 to 100.0),
        "saturation" to (-100.0 to 100.0), "vibrance" to (-100.0 to 100.0), "fade" to (0.0 to 100.0),
    )
    val HSL_COLORS = listOf("red", "orange", "yellow", "green", "cyan", "blue", "purple", "magenta")
    val HSL_AT = mapOf(
        "red" to 0.2, "orange" to 0.28, "yellow" to 0.335, "green" to 0.42,
        "cyan" to 0.675, "blue" to 0.83, "purple" to 0.91, "magenta" to 0.972,
    )
    private val ZONES = listOf("shadows", "midtones", "highlights")
    private val PRIMARY_ZONES = listOf("lift", "gamma", "gain")
    private val TONE_KEYS = mapOf(
        "highlights" to "highlights", "shadows" to "shadows", "whites" to "whites",
        "blacks" to "blacks", "brilliance" to "midtones",
    )
    private val TONE_SPAN = mapOf(
        "highlights" to 0.8, "shadows" to 0.8, "whites" to 0.9, "blacks" to 0.9, "midtones" to 0.4,
    )
    private val PER_STOP = 1023.0 / 6.25 / 17.52
    private const val WARM_STOPS = 0.4
    private const val TINT_STOPS = 0.3
    private const val CONTRAST_LOG2 = 0.6
    private val VIBRANCE = listOf(0.1 to 0.06, 0.3 to 0.09, 0.6 to 0.04)
    private const val FADE_PIVOT = 0.5
    private const val FADE_SPAN = 0.6
    private const val FADE_SAT = 0.2
    private const val HSL_LUM = 0.6
    private const val HSL_TOWARD = 0.45
    private const val HSL_TURN = 0.06
    private val SATURATION_AT = mapOf("shadows" to 0.25, "midtones" to 0.42, "highlights" to 0.55)
    private const val PRIMARY_BLACK = 0.07290553
    private const val PRIMARY_WHITE = 0.65
    private val PRIMARY_PUSH = mapOf("lift" to (0.25 to 0.2), "gamma" to (1.25 to 0.86), "gain" to (0.3 to 0.25))

    private fun round(v: Double, k: Double = 1000.0): Double = Math.round(v * k) / k
    private fun within(v: Double, lo: Double, hi: Double): Double = min(hi, max(lo, v))

    /** Parsed `--color-*` values for one layer: key = part name (e.g. "exposure", "red-hue", "curve", "lift"). */
    class ColorNow {
        val values = HashMap<String, DoubleArray>()
        fun get(name: String): DoubleArray? = values[name]
        fun isEmpty(): Boolean = values.isEmpty()
    }

    private fun declarations(style: String?): List<Pair<String, String>> {
        if (style.isNullOrBlank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        var from = 0
        var quote = '\u0000'
        var depth = 0
        fun take(to: Int) {
            val part = style.substring(from, to)
            val idx = part.indexOf(':')
            if (idx < 0) {
                if (part.trim().isNotEmpty()) out.add(part.trim().lowercase() to "")
            } else {
                out.add(part.substring(0, idx).trim().lowercase() to part.substring(idx + 1).trim())
            }
        }
        var i = 0
        while (i < style.length) {
            val ch = style[i]
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000'
            } else if (ch == '"' || ch == '\'') {
                quote = ch
            } else if (ch == '(') {
                depth++
            } else if (ch == ')') {
                depth = max(0, depth - 1)
            } else if (ch == ';' && depth == 0) {
                take(i)
                from = i + 1
            }
            i++
        }
        take(style.length)
        return out
    }

    /** Parts for `layer` (1 = no suffix, n>1 = `-n` suffix): name -> values. */
    fun colorNow(style: String?, layer: Int = 1): ColorNow {
        val now = ColorNow()
        val suffix = if (layer <= 1) "" else "-$layer"
        val props = declarations(style)
        val byName = HashMap<String, String>()
        for ((prop, value) in props) {
            if (!prop.startsWith("--color-")) continue
            val name = prop.removePrefix("--color-")
            if (suffix.isEmpty()) {
                if (Regex("-\\d+$").containsMatchIn(name)) continue
                byName[name] = value
            } else if (name.endsWith(suffix)) {
                byName[name.removeSuffix(suffix)] = value
            }
        }
        val nums = { v: String -> v.trim().split(Regex("\\s+")).mapNotNull { it.toDoubleOrNull() } }
        for ((name, raw) in byName) {
            val arr = nums(raw)
            if (arr.isEmpty()) continue
            when {
                name in ADJUST_KEYS || name == "filter" || name == "lut" -> now.values[name] = doubleArrayOf(arr[0])
                name in PRIMARY_ZONES -> if (arr.size == 4) now.values[name] = arr.toDoubleArray()
                name in listOf("wheel-shadows", "wheel-midtones", "wheel-highlights") -> if (arr.size == 3) now.values[name] = arr.toDoubleArray()
                name.startsWith("saturation-") -> now.values[name] = doubleArrayOf(arr[0])
                name == "curve" || name.startsWith("curve-") -> now.values[name] = arr.toDoubleArray()
                name.startsWith("red-") || name.startsWith("orange-") || name.startsWith("yellow-") ||
                    name.startsWith("green-") || name.startsWith("cyan-") || name.startsWith("blue-") ||
                    name.startsWith("purple-") || name.startsWith("magenta-") -> now.values[name] = doubleArrayOf(arr[0])
            }
        }
        return now
    }

    private fun hslGap(i: Int, dir: Int): Double {
        val n = HSL_COLORS.size
        val a = HSL_AT.getValue(HSL_COLORS[i])
        val b = HSL_AT.getValue(HSL_COLORS[(i + dir + n) % n])
        return min(HSL_TURN, HSL_TOWARD * ((((b - a) * dir) % 1.0 + 1.0) % 1.0))
    }

    /** Builds the layer's managed ops from CSS numbers exactly as adjust.mjs `withAdjust`/`withWheels`/etc. write them. */
    fun buildLayerOps(now: ColorNow): List<FilmColorOp> {
        val ops = ArrayList<FilmColorOp>()
        // sliders: adjust (GradingPrimary log)
        val sliders = ADJUST_KEYS.associateWith { key ->
            within(now.get(key)?.get(0) ?: 0.0, ADJUST_RANGE.getValue(key).first, ADJUST_RANGE.getValue(key).second)
        }
        val warm = sliders.getValue("temperature") / 100.0 * WARM_STOPS * PER_STOP
        val green = -sliders.getValue("tint") / 100.0 * TINT_STOPS * PER_STOP
        val expM = round(sliders.getValue("exposure") * PER_STOP, 1e5)
        val contrastM = round(2.0.pow(sliders.getValue("contrast") / 100.0 * CONTRAST_LOG2), 1e5)
        val sat = round(1.0 + sliders.getValue("saturation") / 100.0, 1e5)
        val plainPrimary = sliders.getValue("temperature") == 0.0 && sliders.getValue("tint") == 0.0 &&
            sliders.getValue("exposure") == 0.0 && sliders.getValue("contrast") == 0.0 && sliders.getValue("saturation") == 0.0
        if (!plainPrimary) {
            val op = FilmColorOp("gradingPrimary")
            op.style = "log"; op.inverse = false
            op.primary = FilmColorGrading.PrimaryOp(
                style = "log", inverse = false,
                brightness = FilmColorGrading.Rgbm(round(warm, 1e5), round(green, 1e5), round(-warm, 1e5), expM),
                contrast = FilmColorGrading.Rgbm(1.0, 1.0, 1.0, contrastM),
                gamma = FilmColorGrading.Rgbm(1.0, 1.0, 1.0, 1.0),
                saturation = sat, pivot = -0.2, pivotBlack = 0.0, pivotWhite = 1.0,
                clampBlack = -Double.MAX_VALUE, clampWhite = Double.MAX_VALUE,
            )
            ops.add(op)
        }
        // primary wheels (GradingPrimary video)
        val primarySet = PRIMARY_ZONES.filter { now.get(it) != null }
        if (primarySet.isNotEmpty()) {
            val push = { z: String, v: Double, k: Double ->
                val d = (within(v, 0.01, 1.99) - 1.0) * k
                round(if (z == "lift") d else if (z == "gamma") 2.0.pow(d) else 1.0 + d, 1e6)
            }
            val lift = now.get("lift") ?: doubleArrayOf(1.0, 1.0, 1.0, 1.0)
            val gamma = now.get("gamma") ?: doubleArrayOf(1.0, 1.0, 1.0, 1.0)
            val gain = now.get("gain") ?: doubleArrayOf(1.0, 1.0, 1.0, 1.0)
            fun rgbmOf(z: String, a: DoubleArray): FilmColorGrading.Rgbm {
                val (each, all) = PRIMARY_PUSH.getValue(z)
                return FilmColorGrading.Rgbm(
                    push(z, a[0], each), push(z, a[1], each), push(z, a[2], each), push(z, a[3], all),
                )
            }
            val op = FilmColorOp("gradingPrimary")
            op.style = "video"; op.inverse = false
            op.primary = FilmColorGrading.PrimaryOp(
                style = "video", inverse = false,
                lift = rgbmOf("lift", lift), gamma = rgbmOf("gamma", gamma), gain = rgbmOf("gain", gain),
                pivotBlack = PRIMARY_BLACK, pivotWhite = PRIMARY_WHITE,
                clampBlack = -Double.MAX_VALUE, clampWhite = Double.MAX_VALUE,
            )
            ops.add(op)
        }
        // tone: adjust-tone (GradingTone log) — sliders' zone masters + wheels
        val toneOp = FilmColorGrading.ToneOp(style = "log")
        var toneChanged = false
        for ((key, zone) in TONE_KEYS) {
            if (now.get(key) != null || now.get("wheel-$zone") != null) toneChanged = true
        }
        if (toneChanged) {
            val zoneRef = { z: String -> when (z) {
                "blacks" -> toneOp.blacks; "shadows" -> toneOp.shadows; "midtones" -> toneOp.midtones
                "highlights" -> toneOp.highlights; else -> toneOp.whites
            } }
            for ((key, zone) in TONE_KEYS) {
                val z = zoneRef(zone)
                if (now.get(key) != null) z.m = round(1.0 + sliders.getValue(key) / 100.0 * TONE_SPAN.getValue(zone), 1e5)
                val wheel = now.get("wheel-$zone")
                if (wheel != null) {
                    val lim = when (zone) {
                        "blacks", "midtones", "whites" -> 0.1 to 1.9
                        else -> 0.2 to 1.8
                    }
                    z.r = round(within(wheel[0], lim.first, lim.second), 1e5)
                    z.g = round(within(wheel[1], lim.first, lim.second), 1e5)
                    z.b = round(within(wheel[2], lim.first, lim.second), 1e5)
                }
            }
            val op = FilmColorOp("gradingTone")
            op.style = "log"; op.inverse = false; op.tone = toneOp
            ops.add(op)
        }
        // curves: GradingRGBCurve (log)
        val curveKeys = listOf("curve", "curve-red", "curve-green", "curve-blue").filter { now.get(it) != null }
        if (curveKeys.isNotEmpty()) {
            fun pairs(list: DoubleArray): List<Pair<Double, Double>> {
                val out = ArrayList<Pair<Double, Double>>()
                var i = 0
                while (i + 1 < list.size) { out.add(list[i] to list[i + 1]); i += 2 }
                for (j in 1 until out.size) {
                    out[j] = max(out[j - 1].first, out[j].first) to max(out[j - 1].second, out[j].second)
                }
                return out
            }
            fun curveOf(list: DoubleArray): FilmBSpline.Curve {
                val pts = pairs(list).map { (x, y) -> round(x, 1e5) to round(y, 1e5) }
                return FilmBSpline.Curve(pts)
            }
            val id = listOf(0.0 to 0.0, 1.0 to 1.0)
            val op = FilmColorOp("gradingRGBCurve")
            op.style = "log"; op.inverse = false; op.rgbCurve = FilmColorGrading.RgbCurveOp(
                style = "log", inverse = false, bypassLinToLog = false,
                red = now.get("curve-red")?.let { curveOf(it) } ?: FilmBSpline.Curve(id),
                green = now.get("curve-green")?.let { curveOf(it) } ?: FilmBSpline.Curve(id),
                blue = now.get("curve-blue")?.let { curveOf(it) } ?: FilmBSpline.Curve(id),
                master = now.get("curve")?.let { curveOf(it) } ?: FilmBSpline.Curve(id),
            )
            ops.add(op)
        }
        // HSL: GradingHueCurve with one point per color
        val hslColors = HSL_COLORS.filter { c ->
            now.get("$c-hue") != null || now.get("$c-saturation") != null || now.get("$c-lightness") != null
        }
        if (hslColors.isNotEmpty()) {
            fun band(c: String): Triple<Double, Double, Double> = Triple(
                now.get("$c-hue")?.get(0) ?: 0.0,
                now.get("$c-saturation")?.get(0) ?: 0.0,
                now.get("$c-lightness")?.get(0) ?: 0.0,
            )
            val anyHue = HSL_COLORS.any { (now.get("$it-hue")?.get(0) ?: 0.0) != 0.0 }
            val anySat = HSL_COLORS.any { (now.get("$it-saturation")?.get(0) ?: 0.0) != 0.0 }
            val anyLum = HSL_COLORS.any { (now.get("$it-lightness")?.get(0) ?: 0.0) != 0.0 }
            val sixths = listOf(0.0, 1.0 / 6.0, 2.0 / 6.0, 0.5, 4.0 / 6.0, 5.0 / 6.0)
            val hueHuePts = HSL_COLORS.mapIndexed { i, c ->
                val b = band(c)
                val x = HSL_AT.getValue(c)
                x to round(x + within(b.first, -100.0, 100.0) / 100.0 * hslGap(i, if (b.first < 0) -1 else 1), 1e5)
            }
            val hueSatPts = HSL_COLORS.map { c ->
                val b = band(c)
                HSL_AT.getValue(c) to round(1.0 + within(b.second, -100.0, 100.0) / 100.0, 1e5)
            }
            val hueLumPts = HSL_COLORS.map { c ->
                val b = band(c)
                HSL_AT.getValue(c) to round(1.0 + within(b.third, -100.0, 100.0) / 100.0 * HSL_LUM, 1e5)
            }
            val op = FilmColorOp("gradingHueCurve")
            op.style = "log"; op.inverse = false; op.hueCurve = FilmColorGrading.HueCurveOp(
                style = "log", inverse = false, hsy = true,
                hueHue = if (anyHue) FilmBSpline.Curve(hueHuePts) else FilmBSpline.Curve(sixths.map { it to it }),
                hueSat = if (anySat) FilmBSpline.Curve(hueSatPts) else FilmBSpline.Curve(sixths.map { it to 1.0 }),
                hueLum = if (anyLum) FilmBSpline.Curve(hueLumPts) else FilmBSpline.Curve(sixths.map { it to 1.0 }),
                lumSat = FilmBSpline.Curve(listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)),
                satSat = FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)),
                lumLum = FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)),
                satLum = FilmBSpline.Curve(listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)),
                hueFx = FilmBSpline.Curve(sixths.map { it to 0.0 }),
            )
            ops.add(op)
        }
        // zone saturation: GradingHueCurve lumSat
        if (ZONES.any { now.get("saturation-$it") != null }) {
            val vals = ZONES.associateWith { z -> within(now.get("saturation-$z")?.get(0) ?: 0.0, -100.0, 100.0) }
            fun y(z: String): Double = round(1.0 + vals.getValue(z) / 100.0, 1e5)
            val pts = listOf(
                0.0 to y("shadows"),
                SATURATION_AT.getValue("shadows") to y("shadows"),
                SATURATION_AT.getValue("midtones") to y("midtones"),
                SATURATION_AT.getValue("highlights") to y("highlights"),
                1.0 to y("highlights"),
            )
            val sixths = listOf(0.0, 1.0 / 6.0, 2.0 / 6.0, 0.5, 4.0 / 6.0, 5.0 / 6.0)
            val op = FilmColorOp("gradingHueCurve")
            op.style = "log"; op.inverse = false; op.hueCurve = FilmColorGrading.HueCurveOp(
                style = "log", inverse = false, hsy = true,
                hueHue = FilmBSpline.Curve(sixths.map { it to it }),
                hueSat = FilmBSpline.Curve(sixths.map { it to 1.0 }),
                hueLum = FilmBSpline.Curve(sixths.map { it to 1.0 }),
                lumSat = FilmBSpline.Curve(pts),
                satSat = FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)),
                lumLum = FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)),
                satLum = FilmBSpline.Curve(listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)),
                hueFx = FilmBSpline.Curve(sixths.map { it to 0.0 }),
            )
            ops.add(op)
        }
        // vibrance: GradingHueCurve satSat
        val vib = now.get("vibrance")?.get(0) ?: 0.0
        if (vib != 0.0) {
            val a = within(vib, -100.0, 100.0) / 100.0
            val pts = ArrayList<Pair<Double, Double>>()
            pts.add(0.0 to 0.0)
            for ((x, d) in VIBRANCE) pts.add(x to round(x + d * a, 1e5))
            pts.add(1.0 to 1.0)
            val sixths = listOf(0.0, 1.0 / 6.0, 2.0 / 6.0, 0.5, 4.0 / 6.0, 5.0 / 6.0)
            val op = FilmColorOp("gradingHueCurve")
            op.style = "log"; op.inverse = false; op.hueCurve = FilmColorGrading.HueCurveOp(
                style = "log", inverse = false, hsy = true,
                hueHue = FilmBSpline.Curve(sixths.map { it to it }),
                hueSat = FilmBSpline.Curve(sixths.map { it to 1.0 }),
                hueLum = FilmBSpline.Curve(sixths.map { it to 1.0 }),
                lumSat = FilmBSpline.Curve(listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)),
                satSat = FilmBSpline.Curve(pts),
                lumLum = FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)),
                satLum = FilmBSpline.Curve(listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)),
                hueFx = FilmBSpline.Curve(sixths.map { it to 0.0 }),
            )
            ops.add(op)
        }
        // fade: CDL
        val fade = within(now.get("fade")?.get(0) ?: 0.0, 0.0, 100.0)
        if (fade != 0.0) {
            val k = round(fade / 100.0 * FADE_SPAN, 1e5)
            val slope = round(1.0 - k, 1e5)
            val offset = round(FADE_PIVOT * k, 1e5)
            val op = FilmColorOp("cdl")
            op.style = "Fwd"
            op.slope = doubleArrayOf(slope, slope, slope)
            op.offset = doubleArrayOf(offset, offset, offset)
            op.power = doubleArrayOf(1.0, 1.0, 1.0)
            op.saturation = round(1.0 - FADE_SAT * fade / 100.0, 1e5)
            ops.add(op)
        }
        return ops
    }

    /** moving.mjs `softened`: a library filter's op at strength k. */
    fun softenOp(op: FilmColorOp, k: Double): FilmColorOp {
        fun between(a: Double, b: Double, kk: Double): Double = a + (b - a) * kk
        return when (op.type) {
            "matrix" -> {
                val copy = FilmColorOp("matrix")
                copy.matrix = DoubleArray(9) { i ->
                    between(if (i % 4 == 0) 1.0 else 0.0, op.matrix!![i], k)
                }
                copy.offset = DoubleArray(3) { op.offset!![it] * k }
                copy
            }
            "cdl" -> {
                val copy = FilmColorOp("cdl")
                copy.style = op.style
                copy.slope = DoubleArray(3) { between(1.0, op.slope!![it], k) }
                copy.offset = DoubleArray(3) { op.offset!![it] * k }
                copy.power = DoubleArray(3) { between(1.0, op.power!![it], k) }
                copy.saturation = between(1.0, op.saturation, k)
                copy
            }
            "lut1d" -> {
                val copy = FilmColorOp("lut1d")
                copy.lutSize = op.lutSize; copy.halfDomain = op.halfDomain; copy.hueAdjust = op.hueAdjust
                val n = op.lutSize
                val vals = op.lutValues!!
                copy.lutValues = FloatArray(vals.size) { i ->
                    val base = if (vals.size == n * 3) floor(i / 3.0) / (n - 1) else 0.0
                    between(base, vals[i].toDouble(), k).toFloat()
                }
                copy
            }
            else -> op
        }
    }
}
