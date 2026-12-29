package app.pi.film.color

import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** OCIO 2.6 grading / fixed-function math, 1:1 port of OpenFilm `color/grading.mjs` + `color/fixed-function.mjs`. */
internal object FilmColorGrading {
    private fun f(x: Double): Double = x.toFloat().toDouble()
    private fun clamp(x: Double, lo: Double, hi: Double): Double = if (x > lo) (if (x < hi) x else hi) else lo
    private val LUMA = doubleArrayOf(0.2126, 0.7152, 0.0722)

    /** GradingPrimary RGBM value. */
    data class Rgbm(var r: Double = 0.0, var g: Double = 0.0, var b: Double = 0.0, var m: Double = 0.0) {
        fun copyOf(): Rgbm = Rgbm(r, g, b, m)
        fun sum(c: Int): Double = m + (if (c == 0) r else if (c == 1) g else b)
        fun prod(c: Int): Double = m * (if (c == 0) r else if (c == 1) g else b)
    }

    data class ToneZone(
        var r: Double = 1.0, var g: Double = 1.0, var b: Double = 1.0, var m: Double = 1.0,
        var start: Double = 0.0, var width: Double = 1.0,
    ) {
        fun copyOf(): ToneZone = ToneZone(r, g, b, m, start, width)
    }

    data class PrimaryOp(
        var style: String = "video",
        var inverse: Boolean = false,
        var brightness: Rgbm = Rgbm(),
        var contrast: Rgbm = Rgbm(1.0, 1.0, 1.0, 1.0),
        var gamma: Rgbm = Rgbm(1.0, 1.0, 1.0, 1.0),
        var offset: Rgbm = Rgbm(),
        var exposure: Rgbm = Rgbm(),
        var lift: Rgbm = Rgbm(),
        var gain: Rgbm = Rgbm(1.0, 1.0, 1.0, 1.0),
        var saturation: Double = 1.0,
        var pivot: Double = 0.18,
        var pivotBlack: Double = 0.0,
        var pivotWhite: Double = 1.0,
        var clampBlack: Double = -Double.MAX_VALUE,
        var clampWhite: Double = Double.MAX_VALUE,
    )

    data class ToneOp(
        var style: String = "log",
        var inverse: Boolean = false,
        var blacks: ToneZone = ToneZone(start = 0.4, width = 0.4),
        var shadows: ToneZone = ToneZone(start = 0.5, width = 0.0),
        var midtones: ToneZone = ToneZone(start = 0.4, width = 0.6),
        var highlights: ToneZone = ToneZone(start = 0.3, width = 1.0),
        var whites: ToneZone = ToneZone(start = 0.4, width = 0.5),
        var scontrast: Double = 1.0,
    )

    data class RgbCurveOp(
        var style: String = "log",
        var inverse: Boolean = false,
        var bypassLinToLog: Boolean = false,
        var red: FilmBSpline.Curve,
        var green: FilmBSpline.Curve,
        var blue: FilmBSpline.Curve,
        var master: FilmBSpline.Curve,
    )

    data class HueCurveOp(
        var style: String = "log",
        var inverse: Boolean = false,
        var hsy: Boolean = true,
        var hueHue: FilmBSpline.Curve,
        var hueSat: FilmBSpline.Curve,
        var hueLum: FilmBSpline.Curve,
        var lumSat: FilmBSpline.Curve,
        var satSat: FilmBSpline.Curve,
        var lumLum: FilmBSpline.Curve,
        var satLum: FilmBSpline.Curve,
        var hueFx: FilmBSpline.Curve,
    )

    // -------------------------------------------------------------------------------------------------------------
    // Fixed functions (HSY / HSV / XYZ / PQ / gamut / surround)

    fun fixedFunction(style: String, params: DoubleArray): (DoubleArray) -> Unit {
        return when (style) {
            "GamutComp13Fwd", "GamutComp13Rev" -> gamutComp13(params, style == "GamutComp13Rev")
            "Rec2100SurroundFwd", "Rec2100SurroundRev" -> rec2100Surround(params[0], style == "Rec2100SurroundRev")
            "RGB_TO_HSV" -> ::rgbToHsv
            "HSV_TO_RGB" -> ::hsvToRgb
            "RGB_TO_HSY_LIN" -> { v -> rgbToHsy(v, "linear") }
            "RGB_TO_HSY_LOG" -> { v -> rgbToHsy(v, "log") }
            "RGB_TO_HSY_VID" -> { v -> rgbToHsy(v, "video") }
            "HSY_LIN_TO_RGB" -> { v -> hsyToRgb(v, "linear") }
            "HSY_LOG_TO_RGB" -> { v -> hsyToRgb(v, "log") }
            "HSY_VID_TO_RGB" -> { v -> hsyToRgb(v, "video") }
            "XYZ_TO_xyY" -> ::xyzToXyY
            "xyY_TO_XYZ" -> ::xyYToXyz
            "XYZ_TO_uvY" -> ::xyzToUvY
            "uvY_TO_XYZ" -> ::uvYToXyz
            "XYZ_TO_LUV" -> ::xyzToLuv
            "LUV_TO_XYZ" -> ::luvToXyz
            "Lin_TO_PQ" -> ::linToPq
            "PQ_TO_Lin" -> ::pqToLin
            else -> throw IllegalArgumentException("FixedFunction style '$style' is not supported")
        }
    }

    private fun gamutComp13(params: DoubleArray, inverse: Boolean): (DoubleArray) -> Unit {
        val limC = f(params[0]); val limM = f(params[1]); val limY = f(params[2])
        val thrC = f(params[3]); val thrM = f(params[4]); val thrY = f(params[5])
        val power = f(params[6])
        val invPower = f(1.0 / power)
        fun scaleOf(lim: Double, thr: Double): Double =
            f(f(lim - thr) / f(f(f(f(1.0 - thr) / f(lim - thr)).pow(-power)) - 1.0).pow(invPower))
        val scales = doubleArrayOf(scaleOf(limC, thrC), scaleOf(limM, thrM), scaleOf(limY, thrY))
        val thrs = doubleArrayOf(thrC, thrM, thrY)
        fun compress(dist: Double, thr: Double, scale: Double): Double {
            val nd = f(f(dist - thr) / scale)
            return f(thr + f(f(scale * nd) / f(f(1.0 + f(nd.pow(power))).pow(invPower))))
        }
        fun uncompress(dist: Double, thr: Double, scale: Double): Double {
            if (dist >= f(thr + scale)) return dist
            val p = f(f(f(dist - thr) / scale).pow(power))
            return f(thr + f(scale * f(f(-f(p / f(p - 1.0))).pow(invPower))))
        }
        val curve: (Double, Double, Double) -> Double = if (inverse) ::uncompress else ::compress
        return { v ->
            val ach = f(max(v[0], max(v[1], v[2])))
            for (c in 0..2) {
                if (ach == 0.0) {
                    v[c] = 0.0
                    continue
                }
                val dist = f(f(ach - f(v[c])) / abs(ach))
                if (dist < thrs[c]) continue
                v[c] = ach - curve(dist, thrs[c], scales[c]) * abs(ach)
            }
        }
    }

    private fun rec2100Surround(gamma: Double, inverse: Boolean): (DoubleArray) -> Unit {
        val minLum = if (inverse) f(f(1e-4).pow(f(gamma))) else f(1e-4)
        val exponent = (if (inverse) 1.0 / f(gamma) else f(gamma)) - 1.0
        return { v ->
            val y = max(minLum, abs(0.2627 * v[0] + 0.678 * v[1] + 0.0593 * v[2]))
            val k = y.pow(exponent)
            v[0] *= k; v[1] *= k; v[2] *= k
        }
    }

    private const val SIXTH = 0.16666666666666666
    private val MAX_SAT = f(1.999)

    private fun rgbToHsv(v: DoubleArray) {
        val r = v[0]; val g = v[1]; val b = v[2]
        val mn = min(min(r, g), b)
        val mx = max(max(r, g), b)
        var value = mx
        var sat = 0.0
        var hue = 0.0
        if (mn != mx) {
            val delta = mx - mn
            if (mx != 0.0) sat = delta / mx
            hue = when {
                r == mx -> (g - b) / delta
                g == mx -> 2.0 + (b - r) / delta
                else -> 4.0 + (r - g) / delta
            }
            if (hue < 0.0) hue += 6.0
            hue *= SIXTH
        }
        if (mn < 0.0) value += mn
        if (-mn > mx) sat = (mx - mn) / -mn
        v[0] = hue; v[1] = sat; v[2] = value
    }

    private fun hsvToRgb(v: DoubleArray) {
        val hue = (v[0] - floor(v[0])) * 6.0
        val sat = clamp(v[1], 0.0, MAX_SAT)
        val value = v[2]
        val r = clamp(abs(hue - 3.0) - 1.0, 0.0, 1.0)
        val g = clamp(2.0 - abs(hue - 2.0), 0.0, 1.0)
        val b = clamp(2.0 - abs(hue - 4.0), 0.0, 1.0)
        var mx = value
        var mn = value * (1.0 - sat)
        if (sat > 1.0) {
            mn = (value * (1.0 - sat)) / (2.0 - sat)
            mx = value - mn
        }
        if (value < 0.0) {
            mn = value / (2.0 - sat)
            mx = value - mn
        }
        val delta = mx - mn
        v[0] = r * delta + mn
        v[1] = g * delta + mn
        v[2] = b * delta + mn
    }

    fun rgbToHsy(v: DoubleArray, style: String) {
        val r = v[0]; val g = v[1]; val b = v[2]
        val mn = min(min(r, g), b)
        val mx = max(max(r, g), b)
        val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
        val dist = abs(r - luma) + abs(g - luma) + abs(b - luma)
        val sat: Double
        if (style == "linear") {
            val sum = r + g + b
            val satHi = dist / max(0.07 * dist + 1e-6, 0.15 + sum)
            val satLo = dist * 5.0
            val alpha = clamp((luma - 0.001) / (0.01 - 0.001), 0.0, 1.0)
            sat = (satLo + alpha * (satHi - satLo)) * 1.4
        } else {
            sat = dist * (if (style == "log") 4.0 else 1.25)
        }
        var hue = 0.0
        if (mn != mx) {
            val delta = mx - mn
            hue = when {
                r == mx -> 1.0 + (g - b) / delta
                g == mx -> 3.0 + (b - r) / delta
                else -> 5.0 + (r - g) / delta
            }
            hue *= SIXTH
        }
        v[0] = hue; v[1] = sat; v[2] = luma
    }

    fun hsyToRgb(v: DoubleArray, style: String) {
        var hue = v[0] - 1.0 / 6.0
        var sat = v[1]
        val luma = v[2]
        if (luma < 0.0) hue += 0.5
        hue = (hue - floor(hue)) * 6.0
        var r = clamp(abs(hue - 3.0) - 1.0, 0.0, 1.0)
        var g = clamp(2.0 - abs(hue - 2.0), 0.0, 1.0)
        var b = clamp(2.0 - abs(hue - 4.0), 0.0, 1.0)
        val currY = 0.2126 * r + 0.7152 * g + 0.0722 * b
        r *= luma / currY
        g *= luma / currY
        b *= luma / currY
        val dist = abs(r - luma) + abs(g - luma) + abs(b - luma)
        val gainS: Double
        if (style == "linear") {
            val sum = r + g + b
            val k = 0.15
            val loGain = 5.0
            sat /= 1.4
            val tmp = max(1e-6, -sat * sum + sat * 3.0 * luma + dist)
            val s1 = min((sat * (k + 3.0 * luma)) / tmp, 50.0)
            val s0 = sat / max(1e-10, dist * loGain)
            val alpha = clamp((luma - 0.001) / (0.01 - 0.001), 0.0, 1.0)
            gainS = if (alpha == 1.0) s1 else if (alpha == 0.0) s0 else {
                val a = dist * loGain * (1.0 - alpha) * (sum - 3.0 * luma)
                val bb = dist * loGain * (1.0 - alpha) * (k + 3.0 * luma) + dist * alpha - sat * (sum - 3.0 * luma)
                val c = -sat * (k + 3.0 * luma)
                val discrim = sqrt(bb * bb - 4.0 * a * c)
                val denom = -discrim - bb
                var gs = (2.0 * c) / denom
                if (!(gs >= 0.0)) gs = (2.0 * c) / (denom + discrim * 2.0)
                gs
            }
        } else {
            gainS = sat / max(1e-10, dist * (if (style == "log") 4.0 else 1.25))
        }
        v[0] = luma + gainS * (r - luma)
        v[1] = luma + gainS * (g - luma)
        v[2] = luma + gainS * (b - luma)
    }

    private fun xyzToXyY(v: DoubleArray) {
        val x = v[0]; val y = v[1]; val z = v[2]
        val s = x + y + z
        val d = if (s == 0.0) 0.0 else 1.0 / s
        v[0] = x * d; v[1] = y * d; v[2] = y
    }

    private fun xyYToXyz(v: DoubleArray) {
        val x = v[0]; val y = v[1]; val yy = v[2]
        val d = if (y == 0.0) 0.0 else 1.0 / y
        v[0] = yy * x * d; v[1] = yy; v[2] = yy * (1.0 - x - y) * d
    }

    private fun xyzToUvY(v: DoubleArray) {
        val x = v[0]; val y = v[1]; val z = v[2]
        val s = x + 15.0 * y + 3.0 * z
        val d = if (s == 0.0) 0.0 else 1.0 / s
        v[0] = 4.0 * x * d; v[1] = 9.0 * y * d; v[2] = y
    }

    private fun uvYToXyz(v: DoubleArray) {
        val u = v[0]; val vv = v[1]; val y = v[2]
        val d = if (vv == 0.0) 0.0 else 1.0 / vv
        v[0] = (9.0 / 4.0) * y * u * d
        v[1] = y
        v[2] = (3.0 / 4.0) * y * (4.0 - u - 6.666666666666667 * vv) * d
    }

    private val WHITE_U = f(0.19783001)
    private val WHITE_V = f(0.46831999)

    private fun xyzToLuv(v: DoubleArray) {
        val x = v[0]; val y = v[1]; val z = v[2]
        val s = x + 15.0 * y + 3.0 * z
        val d = if (s == 0.0) 0.0 else 1.0 / s
        val u = 4.0 * x * d
        val vv = 9.0 * y * d
        val l = if (y <= 0.008856451679) 9.0329629629629608 * y else 1.16 * f(y).pow(f(0.333333333)) - 0.16
        v[0] = l; v[1] = 13.0 * l * (u - WHITE_U); v[2] = 13.0 * l * (vv - WHITE_V)
    }

    private fun luvToXyz(v: DoubleArray) {
        val l = v[0]; val us = v[1]; val vs = v[2]
        val d = if (l == 0.0) 0.0 else 0.076923076923076927 / l
        val u = us * d + WHITE_U
        val vv = vs * d + WHITE_V
        val tmp = (l + 0.16) * 0.86206896551724144
        val y = if (l <= 0.08) 0.11070564598794539 * l else tmp * tmp * tmp
        val dd = if (vv == 0.0) 0.0 else 0.25 / vv
        v[0] = 9.0 * y * u * dd; v[1] = y; v[2] = y * (12.0 - 3.0 * u - 20.0 * vv) * dd
    }

    private val PQ_M1 = f((0.25 * 2610) / 4096)
    private val PQ_M2 = f((128.0 * 2523) / 4096)
    private val PQ_C2 = f((32.0 * 2413) / 4096)
    private val PQ_C3 = f((32.0 * 2392) / 4096)
    private val PQ_C1 = f((32.0 * 2392) / 4096 - (32.0 * 2413) / 4096 + 1.0)
    private val PQ_M1_INV = f(1.0 / PQ_M1)
    private val PQ_M2_INV = f(1.0 / PQ_M2)

    private fun linToPq(v: DoubleArray) {
        for (c in 0..2) {
            val y = f(f(abs(f(v[c]) * f(0.01))).pow(PQ_M1))
            val n = f(f(f(PQ_C1 + PQ_C2 * y) / f(1.0 + PQ_C3 * y)).pow(PQ_M2))
            v[c] = if (v[c] < 0.0) -n else n
        }
    }

    private fun pqToLin(v: DoubleArray) {
        for (c in 0..2) {
            val x = f(abs(f(v[c])).pow(PQ_M2_INV))
            val nits = f(f(max(0.0, f(x - PQ_C1)) / f(PQ_C2 - PQ_C3 * x)).pow(PQ_M1_INV))
            v[c] = if (v[c] < 0.0) -100.0 * nits else 100.0 * nits
        }
    }

    // -------------------------------------------------------------------------------------------------------------
    // GradingPrimary

    fun gradingPrimary(op: PrimaryOp): ((DoubleArray) -> Unit)? {
        val inverse = op.inverse
        val clampBlack = op.clampBlack
        val clampWhite = op.clampWhite
        val sat = op.saturation
        val satInv = 1.0 / (if (sat != 0.0) sat else 1.0)
        val clampsNothing = clampBlack == -Double.MAX_VALUE && clampWhite == Double.MAX_VALUE
        fun clampAll(v: DoubleArray) {
            for (c in 0..2) v[c] = min(max(v[c], clampBlack), clampWhite)
        }
        val pivotBlack = op.pivotBlack
        val range = op.pivotWhite - op.pivotBlack
        fun gamma(v: DoubleArray, g: Rgbm) {
            for (c in 0..2) {
                val d = v[c] - pivotBlack
                val gc = if (c == 0) g.r else if (c == 1) g.g else g.b
                v[c] = (abs(d) / range).pow(gc) * (if (d < 0.0) -range else range) + pivotBlack
            }
        }
        fun contrast(v: DoubleArray, k: Rgbm, pivot: Double) {
            for (c in 0..2) {
                val kc = if (c == 0) k.r else if (c == 1) k.g else k.b
                v[c] = (v[c] - pivot) * kc + pivot
            }
        }
        fun saturate(v: DoubleArray, s: Double) {
            if (s == 1.0) return
            val luma = LUMA[0] * v[0] + LUMA[1] * v[1] + LUMA[2] * v[2]
            for (c in 0..2) v[c] = luma + s * (v[c] - luma)
        }
        if (op.style == "log") {
            val brightness = DoubleArray(3) { (op.brightness.sum(it) * 6.25) / 1023.0 }
            val k = DoubleArray(3) { op.contrast.prod(it) }
            val g = DoubleArray(3) { op.gamma.prod(it) }
            val pivot = 0.5 + op.pivot * 0.5
            val kInv = DoubleArray(3) { 1.0 / (if (k[it] == 0.0) 1.0 else k[it]) }
            val gFwd = DoubleArray(3) { 1.0 / g[it] }
            val gammaIdentity = (if (inverse) g else gFwd).all { f(it) == 1.0 }
            val contrastIdentity = (if (inverse) kInv else k).all { f(it) == 1.0 }
            if (sat == 1.0 && clampsNothing && gammaIdentity && contrastIdentity && brightness.all { it == 0.0 }) return null
            if (!inverse) {
                return { v ->
                    for (c in 0..2) v[c] += brightness[c]
                    contrast(v, op.contrast, pivot)
                    if (!gammaIdentity) gamma(v, Rgbm(gFwd[0], gFwd[1], gFwd[2], 1.0))
                    saturate(v, sat)
                    clampAll(v)
                }
            }
            return { v ->
                clampAll(v)
                saturate(v, satInv)
                if (!gammaIdentity) gamma(v, op.gamma)
                contrast(v, Rgbm(kInv[0], kInv[1], kInv[2], 1.0), pivot)
                for (c in 0..2) v[c] -= brightness[c]
            }
        }
        if (op.style == "linear") {
            val offset = DoubleArray(3) { op.offset.sum(it) }
            val exposure = DoubleArray(3) { 2.0.pow(op.exposure.sum(it)) }
            val k = DoubleArray(3) { op.contrast.prod(it) }
            val pivot = 0.18 * 2.0.pow(op.pivot)
            val kInv = DoubleArray(3) { 1.0 / k[it] }
            val contrastIdentity = (if (inverse) kInv else k).all { f(it) == 1.0 }
            if (sat == 1.0 && clampsNothing && contrastIdentity && exposure.all { it == 1.0 } && offset.all { it == 0.0 }) return null
            fun linContrast(v: DoubleArray, p: DoubleArray) {
                for (c in 0..2) {
                    val x = v[c]
                    v[c] = abs(x / pivot).pow(p[c]) * (if (x < 0.0) -pivot else pivot)
                }
            }
            if (!inverse) {
                return { v ->
                    for (c in 0..2) v[c] = (v[c] + offset[c]) * exposure[c]
                    if (!contrastIdentity) linContrast(v, k)
                    saturate(v, sat)
                    clampAll(v)
                }
            }
            return { v ->
                clampAll(v)
                saturate(v, satInv)
                if (!contrastIdentity) linContrast(v, kInv)
                for (c in 0..2) v[c] = v[c] / exposure[c] - offset[c]
            }
        }
        // video
        val offset = DoubleArray(3) { op.offset.sum(it) + op.lift.sum(it) }
        val gain = DoubleArray(3) { op.gain.prod(it).let { gv -> if (gv == 0.0) 1.0 else gv } }
        val lift = DoubleArray(3) { op.lift.sum(it) }
        val g = DoubleArray(3) { op.gamma.prod(it) }
        val gFwd = DoubleArray(3) { 1.0 / g[it] }
        val slopeFwd = DoubleArray(3) { i ->
            val den = op.pivotWhite / gain[i] + lift[i] - op.pivotBlack
            range / (if (den == 0.0) 1.0 else den)
        }
        val slopeInv = DoubleArray(3) { i -> (op.pivotWhite / gain[i] + (lift[i] - op.pivotBlack)) / range }
        val slope = if (inverse) slopeInv else slopeFwd
        val gammaIdentity = (if (inverse) g else gFwd).all { f(it) == 1.0 }
        if (sat == 1.0 && clampsNothing && gammaIdentity && slope.all { f(it) == 1.0 } && offset.all { it == 0.0 }) return null
        if (!inverse) {
            return { v ->
                for (c in 0..2) v[c] += offset[c]
                contrast(v, Rgbm(slopeFwd[0], slopeFwd[1], slopeFwd[2], 1.0), pivotBlack)
                if (!gammaIdentity) gamma(v, Rgbm(gFwd[0], gFwd[1], gFwd[2], 1.0))
                saturate(v, sat)
                clampAll(v)
            }
        }
        return { v ->
            clampAll(v)
            saturate(v, satInv)
            if (!gammaIdentity) gamma(v, op.gamma)
            contrast(v, Rgbm(slopeInv[0], slopeInv[1], slopeInv[2], 1.0), pivotBlack)
            for (c in 0..2) v[c] -= offset[c]
        }
    }

    // -------------------------------------------------------------------------------------------------------------
    // GradingTone

    const val LL_XBRK = 0.0041318374739483946
    const val LL_SHIFT = -0.000157849851665374
    val LL_M = 1.0 / f(0.18 + LL_SHIFT)
    const val LL_GAIN = 363.034608563
    const val LL_OFFS = -7.0
    const val LL_YBRK = -5.5
    val LL_SHIFT018 = f(0.18 + LL_SHIFT)

    fun linToLog(x: Double): Double = if (x < f(LL_XBRK)) x * f(LL_GAIN) + LL_OFFS else log2((x + f(LL_SHIFT)) * LL_M)
    fun logToLin(y: Double): Double = if (y < LL_YBRK) (y - LL_OFFS) / f(LL_GAIN) else 2.0.pow(y) * LL_SHIFT018 - f(LL_SHIFT)

    private fun channelValue(z: ToneZone, ch: Int): Double = when (ch) {
        0 -> z.r; 1 -> z.g; 2 -> z.b; else -> z.m
    }

    private fun fauxCubicFwd(t: Double, x0: Double, x2: Double, y0: Double, y2: Double, m0: Double, m2: Double, x1: Double): Double {
        val y1 = (0.5 / (x2 - x1 + (x1 - x0))) * ((2 * y0 + m0 * (x1 - x0)) * (x2 - x1) + (2 * y2 - m2 * (x2 - x1)) * (x1 - x0))
        val tL = (t - x0) / (x1 - x0)
        val tR = (t - x1) / (x2 - x1)
        val fL = y0 * (1 - tL * tL) + y1 * tL * tL + m0 * (1 - tL) * tL * (x1 - x0)
        val fR = y1 * (1 - tR) * (1 - tR) + y2 * (2 - tR) * tR + m2 * (tR - 1) * tR * (x2 - x1)
        var res = if (t < x1) fL else fR
        if (t < x0) res = y0 + (t - x0) * m0
        if (t > x2) res = y2 + (t - x2) * m2
        return res
    }

    private fun fauxCubicRev(t: Double, x0: Double, x2: Double, y0: Double, y2: Double, m0: Double, m2: Double, x1: Double): Double {
        val y1 = (0.5 / (x2 - x1 + (x1 - x0))) * ((2 * y0 + m0 * (x1 - x0)) * (x2 - x1) + (2 * y2 - m2 * (x2 - x1)) * (x1 - x0))
        val cL = y0 - t
        val bL = m0 * (x1 - x0)
        val aL = y1 - y0 - m0 * (x1 - x0)
        val outL = ((2 * cL) / (-sqrt(bL * bL - 4 * aL * cL) - bL)) * (x1 - x0) + x0
        val cR = y1 - t
        val bR = 2 * y2 - 2 * y1 - m2 * (x2 - x1)
        val aR = y1 - y2 + m2 * (x2 - x1)
        val outR = ((2 * cR) / (-sqrt(bR * bR - 4 * aR * cR) - bR)) * (x2 - x1) + x1
        var res = if (t < y1) outL else outR
        if (t < y0) res = x0 + (t - y0) / m0
        if (t > y2) res = x2 + (t - y2) / m2
        return res
    }

    private fun highlightFwdEval(t: Double, start: Double, pivot: Double, value: Double): Double {
        val x1 = start + (pivot - start) * 0.5
        val v = 2 - value
        if (v <= 1) return fauxCubicFwd(t, start, pivot, start, pivot, 1.0, if (v < 0.01) 0.01 else v, x1)
        val vv = 2 - v
        return fauxCubicRev(t, start, pivot, start, pivot, 1.0, if (vv < 0.01) 0.01 else vv, x1)
    }

    private fun shadowFwdEval(t: Double, start: Double, pivot: Double, value: Double): Double {
        val x1 = start + (pivot - start) * 0.5
        if (value <= 1) return fauxCubicFwd(t, start, pivot, start, pivot, if (value < 0.01) 0.01 else value, 1.0, x1)
        val v = 2 - value
        return fauxCubicRev(t, start, pivot, start, pivot, if (v < 0.01) 0.01 else v, 1.0, x1)
    }

    private fun midsCurve(op: ToneOp, ch: Int, top: Double, bottom: Double): ((Double) -> Double)? {
        var adj = clamp(f(channelValue(op.midtones, ch)), f(0.01), f(1.99))
        if (adj == 1.0) return null
        val halo = f(0.4)
        val x0 = bottom
        val x5 = top
        val width = clamp(f(op.midtones.width), f(0.01), f(f(x5 - x0) * f(0.95)))
        val center = clamp(f(op.midtones.start), f(x0 + f(width * f(0.51))), f(x5 - f(width * f(0.51))))
        val x1 = f(center - f(width * 0.5))
        val x4 = f(x1 + width)
        val x2 = f(x1 + f(f(x4 - x1) * 0.25))
        val x3 = f(x1 + f(f(x4 - x1) * 0.75))
        val y0 = x0
        val m0 = 1.0
        val m5 = 1.0
        adj = f(f(adj - 1) * f(1 - f(0.1)))
        val m2 = f(1 + adj)
        val m3 = f(1 - adj)
        var m1 = f(1 + f(adj * halo))
        var m4 = f(1 - f(adj * halo))
        if (center <= f(f(x5 + x0) * 0.5)) {
            val area = f((x1 - x0) * (m1 - m0) * 0.5 + (x2 - x1) * (m1 - m0 + (m2 - m1) * 0.5) + (center - x2) * (m2 - m0) * 0.5)
            m4 = f((-0.5 * (x5 - x4) * m5 + (x4 - x3) * (0.5 * m3 - m5) + (x3 - center) * (m3 - m5) * 0.5 + area) / (-0.5 * (x5 - x3)))
        } else {
            val area = f((x5 - x4) * (m4 - m5) * 0.5 + (x4 - x3) * (m4 - m5 + (m3 - m4) * 0.5) + (x3 - center) * (m3 - m5) * 0.5)
            m1 = f((-0.5 * (x1 - x0) * m0 + (x2 - x1) * (0.5 * m2 - m0) + (center - x2) * (m2 - m0) * 0.5 + area) / (-0.5 * (x2 - x0)))
        }
        val y1 = f(y0 + (m0 + m1) * (x1 - x0) * 0.5)
        val y2 = f(y1 + (m1 + m2) * (x2 - x1) * 0.5)
        val y3 = f(y2 + (m2 + m3) * (x3 - x2) * 0.5)
        val y4 = f(y3 + (m3 + m4) * (x4 - x3) * 0.5)
        val y5 = f(y4 + (m4 + m5) * (x5 - x4) * 0.5)
        fun piece(t: Double, xa: Double, xb: Double, ya: Double, ma: Double, mb: Double): Double {
            val u = (t - xa) / (xb - xa)
            return u * (xb - xa) * (u * 0.5 * (mb - ma) + ma) + ya
        }
        return { t ->
            when {
                t < x0 -> y0 + (t - x0) * m0
                t > x5 -> y5 + (t - x5) * m5
                t > x4 -> piece(t, x4, x5, y4, m4, m5)
                t > x3 -> piece(t, x3, x4, y3, m3, m4)
                t > x2 -> piece(t, x2, x3, y2, m2, m3)
                t < x1 -> piece(t, x0, x1, y0, m0, m1)
                else -> piece(t, x1, x2, y1, m1, m2)
            }
        }
    }

    private fun highlightShadowCurve(op: ToneOp, ch: Int, isShadow: Boolean, start: Double, pivot: Double): ((Double) -> Double)? {
        var v = f(channelValue(if (isShadow) op.shadows else op.highlights, ch))
        if (!isShadow) v = f(2 - v)
        if (v == 1.0) return null
        val x0 = if (isShadow) pivot else start
        val x2 = if (isShadow) start else pivot
        val y0 = x0
        val y2 = x2
        val x1 = f(x0 + f(f(x2 - x0) * 0.5))
        val soft = if (v < 1) max(f(0.01), v) else max(f(0.01), f(2 - v))
        val m0 = if (isShadow) soft else 1.0
        val m2 = if (isShadow) 1.0 else soft
        val y1 = f((0.5 / (x2 - x0)) * ((2 * y0 + m0 * (x1 - x0)) * (x2 - x1) + (2 * y2 - m2 * (x2 - x1)) * (x1 - x0)))
        if (v < 1) {
            return { t ->
                when {
                    t < x0 -> (t - x0) * m0 + y0
                    !(t < x2) -> (t - x2) * m2 + y2
                    t < x1 -> {
                        val tL = (t - x0) / (x1 - x0)
                        y0 * (1 - tL * tL) + y1 * tL * tL + m0 * (1 - tL) * tL * (x1 - x0)
                    }
                    else -> {
                        val tR = (t - x1) / (x2 - x1)
                        y1 * (1 - tR) * (1 - tR) + y2 * (2 - tR) * tR + m2 * (tR - 1) * tR * (x2 - x1)
                    }
                }
            }
        }
        val bL = m0 * (x1 - x0)
        val aL = y1 - y0 - m0 * (x1 - x0)
        val bR = 2 * y2 - 2 * y1 - m2 * (x2 - x1)
        val aR = y1 - y2 + m2 * (x2 - x1)
        return { t ->
            when {
                t < y0 -> (t - y0) / m0 + x0
                !(t < y2) -> (t - y2) / m2 + x2
                t < y1 -> {
                    val c = y0 - t
                    ((-2 * c) / (sqrt(bL * bL - 4 * aL * c) + bL)) * (x1 - x0) + x0
                }
                else -> {
                    val c = y1 - t
                    ((-2 * c) / (sqrt(bR * bR - 4 * aR * c) + bR)) * (x2 - x1) + x1
                }
            }
        }
    }

    private fun whiteBlackCurve(op: ToneOp, ch: Int, isBlack: Boolean, start: Double, width: Double): ((Double) -> Double)? {
        val v = f(channelValue(if (isBlack) op.blacks else op.whites, ch))
        val x0 = if (isBlack) f(start - width) else start
        val x1 = if (isBlack) start else f(x0 + width)
        val mtest = if (isBlack) f(2 - v) else v
        if (mtest < 1) {
            val m0: Double
            val m1: Double
            val y0: Double
            val y1: Double
            if (!isBlack) {
                m0 = 1.0
                m1 = max(f(0.01), v)
                y0 = x0
                y1 = f(y0 + (m0 + m1) * (x1 - x0) * 0.5)
            } else {
                m0 = max(f(0.01), f(2 - v))
                m1 = 1.0
                y1 = x1
                y0 = f(y1 - (m0 + m1) * (x1 - x0) * 0.5)
            }
            return { t ->
                when {
                    t < x0 -> y0 + (t - x0) * m0
                    !(t < x1) -> y1 + (t - x1) * m1
                    else -> {
                        val u = (t - x0) / (x1 - x0)
                        u * (x1 - x0) * (u * 0.5 * (m1 - m0) + m0) + y0
                    }
                }
            }
        }
        if (!(mtest > 1)) return null
        val m0 = if (isBlack) max(f(0.01), v) else 1.0
        val m1 = if (isBlack) 1.0 else max(f(0.01), f(2 - v))
        val y1 = x1
        val y0 = if (isBlack) f(y1 - (m0 + m1) * (x1 - x0) * 0.5) else x0
        val gain = f((m0 + m1) * 0.5)
        val a = f(0.5 * (m1 - m0) * (x1 - x0))
        val b = f(m0 * (x1 - x0))
        val newY1 = f((x1 - x0) / gain + x0)
        val xd = f(x0 + (x1 - x0) * f(0.99))
        val md = f(1.0 / f(m0 + ((xd - x0) * (m1 - m0)) / (x1 - x0)))
        val aa = f((0.5 * (1.0 / m1 - md)) / (x1 - xd))
        val bb = f(1.0 / m1 - 2 * aa * x1)
        val cc = f(newY1 - bb * x1 - aa * x1 * x1)
        return { tin ->
            val t = if (isBlack) (tin - x1) * gain + x1 else (tin - x0) * gain + x0
            val c = y0 - t
            var res = if (t < y0) x0 + (t - y0) / m0 else ((-2 * c) / (sqrt(b * b - 4 * a * c) + b)) * (x1 - x0) + x0
            if (!isBlack) {
                res = (res - x0) / gain + x0
                val u = (t - x0) / gain + x0
                if (!(u < x1)) res = (aa * u + bb) * u + cc
                res
            } else {
                if (!(t < y1)) res = x1 + (t - y1) / m1
                (res - x1) / gain + x1
            }
        }
    }

    private fun sContrastCurve(scontrast: Double, topSC: Double, bottom: Double, pivot: Double): ((Double) -> Double)? {
        val sc = f(scontrast)
        if (sc == 1.0) return null
        val k = if (sc > 1) f(1.0 / f(1.8125 - 0.8125 * min(sc, f(1.99)))) else f(0.28125 + 0.71875 * max(sc, f(0.01)))
        var tx1: Double; var tx2: Double; val ty1: Double; val ty2: Double; val tm3: Double
        run {
            val x3 = topSC
            val y3 = topSC
            val y0 = f(pivot + (y3 - pivot) * 0.25)
            val m0 = k
            val x0 = f(pivot + (y0 - pivot) / m0)
            val minWidth = f((x3 - x0) * f(0.3))
            var m3 = f(1.0 / m0)
            val center = f((y3 - y0 - m3 * x3 + m0 * x0) / (m0 - m3))
            var x1 = x0
            var x2 = f(2 * center - x1)
            if (x2 > x3) {
                x2 = x3
                x1 = f(2 * center - x2)
            } else if (x2 - x1 < minWidth) {
                x2 = f(x1 + minWidth)
                val newCenter = f((x2 + x1) * 0.5)
                m3 = f((y3 - y0 + m0 * x0 - newCenter * m0) / (x3 - newCenter))
            }
            tx1 = x1; tx2 = x2; ty1 = y0; tm3 = m3
            ty2 = f(ty1 + (m0 + m3) * (x2 - x1) * 0.5)
        }
        var bx1: Double; val bx2: Double; val by1: Double; val bm0: Double
        run {
            val x0 = bottom
            val y0 = bottom
            val y3 = f(pivot - (pivot - y0) * 0.25)
            val m3 = k
            val x3 = f(pivot - (pivot - y3) / m3)
            val minWidth = f((x3 - x0) * f(0.3))
            var m0 = f(1.0 / m3)
            val center = f((y3 - y0 - m3 * x3 + m0 * x0) / (m0 - m3))
            var x2 = x3
            var x1 = f(2 * center - x2)
            if (x1 < x0) {
                x1 = x0
                x2 = f(2 * center - x1)
            } else if (x2 - x1 < minWidth) {
                x1 = f(x2 - minWidth)
                val newCenter = f((x2 + x1) * 0.5)
                m0 = f((y3 - y0 - m3 * x3 + newCenter * m3) / (newCenter - x0))
            }
            bx1 = x1; bx2 = x2; bm0 = m0
            by1 = f(y3 - (m0 + m3) * (x2 - x1) * 0.5)
        }
        return { t ->
            var out = (t - pivot) * k + pivot
            if (!(t < tx1)) {
                val u = (t - tx1) / (tx2 - tx1)
                out = u * (tx2 - tx1) * (u * 0.5 * (tm3 - k) + k) + ty1
            }
            if (!(t < tx2)) out = ty2 + (t - tx2) * tm3
            if (t < bx2) {
                val u = (t - bx1) / (bx2 - bx1)
                out = u * (bx2 - bx1) * (u * 0.5 * (k - bm0) + bm0) + by1
            }
            if (t < bx1) out = by1 + (t - bx1) * bm0
            out
        }
    }

    fun gradingTone(op: ToneOp): ((DoubleArray) -> Unit)? {
        if (op.inverse) throw IllegalArgumentException("GradingTone: the inverse style '${op.style}Rev' is not supported")
        val zones = listOf(op.blacks, op.shadows, op.midtones, op.highlights, op.whites)
        val identity = zones.all { z -> z.r == 1.0 && z.g == 1.0 && z.b == 1.0 && z.m == 1.0 } && op.scontrast == 1.0
        if (identity) return null
        val (top, topSC, bottom, pivot) = when (op.style) {
            "linear" -> ToneRange(7.5, 6.5, -5.5, 0.0)
            "video" -> ToneRange(1.0, 1.0, 0.0, f(0.4))
            else -> ToneRange(1.0, 1.0, 0.0, f(0.4))
        }
        val hiPivot = op.highlights.width
        val hiStart = if (op.highlights.start > hiPivot - 0.01) hiPivot - 0.01 else op.highlights.start
        val whitesStart = highlightFwdEval(op.whites.start, hiStart, hiPivot, op.highlights.m)
        val whitesWidth = highlightFwdEval(op.whites.start + op.whites.width, hiStart, hiPivot, op.highlights.m) - whitesStart
        val shPivot = op.shadows.width
        val shStart = if (op.shadows.start < shPivot + 0.01) shPivot + 0.01 else op.shadows.start
        val blacksStart = shadowFwdEval(op.blacks.start, shPivot, shStart, op.shadows.m)
        val blacksWidth = blacksStart - shadowFwdEval(op.blacks.start - op.blacks.width, shPivot, shStart, op.shadows.m)
        val stages = arrayOf(
            Array(4) { ch -> midsCurve(op, ch, top, bottom) },
            Array(4) { ch -> highlightShadowCurve(op, ch, false, f(hiStart), f(hiPivot)) },
            Array(4) { ch -> whiteBlackCurve(op, ch, false, f(whitesStart), f(whitesWidth)) },
            Array(4) { ch -> highlightShadowCurve(op, ch, true, f(shStart), f(shPivot)) },
            Array(4) { ch -> whiteBlackCurve(op, ch, true, f(blacksStart), f(blacksWidth)) },
        )
        val sc = sContrastCurve(op.scontrast, topSC, bottom, pivot)
        val linear = op.style == "linear"
        return { v ->
            if (linear) for (c in 0..2) v[c] = linToLog(v[c])
            for (curves in stages) {
                for (c in 0..2) {
                    val own = curves[c]
                    if (own != null) v[c] = own(v[c])
                }
                val master = curves[3]
                if (master != null) for (c in 0..2) v[c] = master(v[c])
            }
            if (sc != null) for (c in 0..2) v[c] = sc(v[c])
            for (c in 0..2) v[c] = min(if (linear) logToLin(v[c]) else v[c], 65504.0)
        }
    }

    private data class ToneRange(val top: Double, val topSC: Double, val bottom: Double, val pivot: Double)

    // -------------------------------------------------------------------------------------------------------------
    // GradingRGBCurve

    private fun checkSize(fits: List<FilmBSpline.Fit?>, what: String) {
        var knots = 0
        var coefs = 0
        for (fit in fits) {
            if (fit == null) continue
            knots += fit.knots.size
            coefs += fit.a.size * 3
        }
        if (knots > FilmBSpline.MAX_KNOTS || coefs > FilmBSpline.MAX_COEFS) {
            throw IllegalArgumentException("$what: maximum number of control points reached")
        }
    }

    fun gradingRgbCurve(op: RgbCurveOp): ((DoubleArray) -> Unit)? {
        val r = FilmBSpline.fitCurve(op.red, FilmBSpline.SplineType.RGB)
        val g = FilmBSpline.fitCurve(op.green, FilmBSpline.SplineType.RGB)
        val b = FilmBSpline.fitCurve(op.blue, FilmBSpline.SplineType.RGB)
        val m = FilmBSpline.fitCurve(op.master, FilmBSpline.SplineType.RGB)
        checkSize(listOf(r, g, b, m), "RGB curve")
        if (r == null && g == null && b == null && m == null) return null
        val linear = op.style == "linear" && !op.bypassLinToLog
        val own = arrayOf(r, g, b)
        if (!op.inverse) {
            return { v ->
                for (c in 0..2) {
                    val x = if (linear) linToLog(v[c]) else v[c]
                    val y0 = FilmBSpline.evalCurve(own[c], x, x)
                    val y = FilmBSpline.evalCurve(m, y0, y0)
                    v[c] = if (linear) logToLin(y) else y
                }
            }
        }
        return { v ->
            for (c in 0..2) {
                val y = if (linear) linToLog(v[c]) else v[c]
                val x = FilmBSpline.evalCurveRev(own[c], FilmBSpline.evalCurveRev(m, y))
                v[c] = if (linear) logToLin(x) else x
            }
        }
    }

    // -------------------------------------------------------------------------------------------------------------
    // GradingHueCurve

    private val HUE_SPLINE = mapOf(
        "hueHue" to FilmBSpline.SplineType.HUE_HUE,
        "hueSat" to FilmBSpline.SplineType.PERIODIC_1,
        "hueLum" to FilmBSpline.SplineType.PERIODIC_1,
        "lumSat" to FilmBSpline.SplineType.HORIZONTAL_1,
        "satSat" to FilmBSpline.SplineType.DIAGONAL,
        "lumLum" to FilmBSpline.SplineType.DIAGONAL,
        "satLum" to FilmBSpline.SplineType.HORIZONTAL_1,
        "hueFx" to FilmBSpline.SplineType.PERIODIC_0,
    )

    fun gradingHueCurve(op: HueCurveOp): ((DoubleArray) -> Unit)? {
        if (op.inverse) throw IllegalArgumentException("GradingHueCurve: the inverse style '${op.style}Rev' is not supported")
        val curves = mapOf(
            "hueHue" to op.hueHue, "hueSat" to op.hueSat, "hueLum" to op.hueLum, "lumSat" to op.lumSat,
            "satSat" to op.satSat, "lumLum" to op.lumLum, "satLum" to op.satLum, "hueFx" to op.hueFx,
        )
        val fit = curves.mapValues { (name, curve) -> FilmBSpline.fitCurve(curve, HUE_SPLINE.getValue(name)) }
        checkSize(fit.values.toList(), "Hue curve")
        if (fit.values.all { it == null }) return null
        val style = op.style
        val isLog = style == "log"
        val linear = style == "linear"
        return { v ->
            if (op.hsy) rgbToHsy(v, style)
            if (linear) v[2] = linToLog(v[2])
            val hueSatGain = max(0.0, FilmBSpline.evalCurve(fit["hueSat"], v[0], 1.0))
            var hueLumGain = max(0.0, FilmBSpline.evalCurve(fit["hueLum"], v[0], 1.0))
            v[0] = FilmBSpline.evalCurve(fit["hueHue"], v[0], v[0])
            v[1] = max(0.0, FilmBSpline.evalCurve(fit["satSat"], v[1], v[1]))
            val lumSatGain = max(0.0, FilmBSpline.evalCurve(fit["lumSat"], v[2], 1.0))
            v[1] *= lumSatGain * hueSatGain
            val satLumGain = max(0.0, FilmBSpline.evalCurve(fit["satLum"], v[1], 1.0))
            v[2] = FilmBSpline.evalCurve(fit["lumLum"], v[2], v[2])
            if (linear) v[2] = logToLin(v[2])
            hueLumGain = 1.0 - (1.0 - hueLumGain) * min(v[1], 1.0)
            v[2] = if (isLog) v[2] + (hueLumGain + satLumGain - 2.0) * 0.1 else v[2] * hueLumGain * satLumGain
            v[0] -= floor(v[0])
            v[0] += FilmBSpline.evalCurve(fit["hueFx"], v[0], 0.0)
            if (op.hsy) hsyToRgb(v, style)
        }
    }
}
