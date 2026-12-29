package app.pi.film.color

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin ports from OpenFilm `packages/openfilm/src/color/`:
 * - [FilmBSpline]: OpenColorIO 2.6 monotone quadratic B-spline curve fitter & evaluator (`bspline.mjs`)
 * - [FilmColorWheels]: Color-plane puck <-> RGB wheel conversion (`adjust.mjs` `wheelColor`/`wheelAt`)
 * - [FilmColorScopes]: Fast mobile RGB histogram + luma waveform scope computation
 */
object FilmBSpline {
    enum class SplineType { RGB, DIAGONAL, HUE_HUE, PERIODIC_1, PERIODIC_0, HORIZONTAL_1 }

    /** A curve as read from a file: control points and slopes (0 = estimated). */
    data class Curve(
        val points: List<Pair<Double, Double>>,
        val slopes: DoubleArray = DoubleArray(points.size) { 0.0 },
    ) {
        override fun equals(other: Any?): Boolean =
            other is Curve && points == other.points && slopes.contentEquals(other.slopes)

        override fun hashCode(): Int = points.hashCode() * 31 + slopes.contentHashCode()
    }

    /** Fitted curve: knots and per-segment coefficients y = (A t + B) t + C, t = x - knot. */
    data class Fit(
        val knots: DoubleArray,
        val a: DoubleArray,
        val b: DoubleArray,
        val c: DoubleArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Fit && knots.contentEquals(other.knots) && a.contentEquals(other.a) &&
                b.contentEquals(other.b) && c.contentEquals(other.c)

        override fun hashCode(): Int {
            var h = knots.contentHashCode()
            h = h * 31 + a.contentHashCode()
            h = h * 31 + b.contentHashCode()
            h = h * 31 + c.contentHashCode()
            return h
        }
    }

    const val MAX_KNOTS = 120
    const val MAX_COEFS = 360

    /** Math.fround (single precision round-trip), matching OCIO's single-precision fit thresholds. */
    private fun f(x: Double): Double = x.toFloat().toDouble()

    fun validateCurve(curve: Curve, type: SplineType, name: String) {
        val pts = curve.points
        val n = pts.size
        fun fail(msg: String): Nothing = throw IllegalArgumentException("$name curve: $msg")
        if (n < 2) fail("There must be at least 2 control points.")
        if (curve.slopes.size != n) fail("The slopes array must be the same length as the control points.")
        for (i in 1 until n) {
            if (pts[i].first < pts[i - 1].first) {
                fail("Control point at index $i has a x coordinate less than the previous one.")
            }
        }
        if (type == SplineType.HUE_HUE) {
            if (pts[0].first < 0.0) fail("The HUE-HUE spline may not have negative x coordinates.")
            if (pts[n - 1].first > 1.0) fail("The HUE-HUE spline may not have x coordinates greater than one.")
        }
        if (type == SplineType.RGB || type == SplineType.DIAGONAL || type == SplineType.HUE_HUE) {
            var last = if (type == SplineType.HUE_HUE) f(pts[n - 1].second - 1.0) else -Double.MAX_VALUE
            for (i in 0 until n) {
                if (pts[i].second < last) {
                    fail("Control point at index $i has a y coordinate less than the previous one.")
                }
                last = pts[i].second
            }
        }
        if (n == 2 && (type == SplineType.PERIODIC_1 || type == SplineType.PERIODIC_0 || type == SplineType.HUE_HUE)) {
            if (abs(1.0 - f(pts[1].first - pts[0].first)) < 1e-3) {
                fail("The periodic spline x coordinates may not wrap to the same value.")
            }
        }
    }

    fun isIdentityCurve(curve: Curve, type: SplineType): Boolean {
        if (curve.slopes.any { it != 0.0 }) return false
        return when (type) {
            SplineType.RGB, SplineType.DIAGONAL, SplineType.HUE_HUE -> curve.points.all { it.first == it.second }
            SplineType.PERIODIC_0 -> curve.points.all { it.second == 0.0 }
            else -> curve.points.all { it.second == 1.0 }
        }
    }

    fun isIdentity(curve: Curve, type: SplineType): Boolean = isIdentityCurve(curve, type)

    fun fitCurve(curve: Curve, type: SplineType = SplineType.RGB): Fit? {
        if (curve.points.size < 2 || isIdentityCurve(curve, type)) return null
        return if (type == SplineType.RGB) fitRgbCurve(curve) else fitHueCurve(curve, type)
    }

    private fun fitRgbCurve(curve: Curve): Fit {
        val pts = curve.points
        val slopes = if (curve.slopes.any { it != 0.0 }) curve.slopes.copyOf() else estimateRgbSlopes(pts)
        var fit = fitRgbSpline(pts, slopes)
        if (adjustRgbSlopes(pts, slopes, fit.knots)) fit = fitRgbSpline(pts, slopes)
        return fit
    }

    private fun estimateRgbSlopes(pts: List<Pair<Double, Double>>): DoubleArray {
        val n = pts.size
        val secantSlope = DoubleArray(n - 1)
        val secantLen = DoubleArray(n - 1)
        for (i in 0 until n - 1) {
            val dx = f(pts[i + 1].first - pts[i].first)
            val dy = f(pts[i + 1].second - pts[i].second)
            secantSlope[i] = f(dy / dx)
            secantLen[i] = f(sqrt(f(dx * dx + dy * dy)))
        }
        if (n == 2) return doubleArrayOf(secantSlope[0], secantSlope[0])
        var i = 0
        while (true) {
            var j = i
            var dl = secantLen[i]
            while (j < n - 2 && abs(secantSlope[j + 1] - secantSlope[j]) < f(1e-6)) {
                dl = f(dl + secantLen[j + 1])
                j++
            }
            for (k in i..j) secantLen[k] = dl
            if (j >= n - 3) break
            i = j + 1
        }
        val slopes = DoubleArray(n)
        slopes[0] = 0.0
        for (k in 1 until n - 1) {
            slopes[k] = f(
                f(secantLen[k] * secantSlope[k] + secantLen[k - 1] * secantSlope[k - 1]) /
                    f(secantLen[k] + secantLen[k - 1]),
            )
        }
        slopes[n - 1] = max(f(0.01), f(0.5 * f(3 * secantSlope[n - 2] - slopes[n - 2])))
        slopes[0] = max(f(0.01), f(0.5 * f(3 * secantSlope[0] - slopes[1])))
        return slopes
    }

    private fun fitRgbSpline(pts: List<Pair<Double, Double>>, slopes: DoubleArray): Fit {
        val knots = ArrayList<Double>(pts.size * 2)
        val aList = ArrayList<Double>(pts.size * 2)
        val bList = ArrayList<Double>(pts.size * 2)
        val cList = ArrayList<Double>(pts.size * 2)
        knots.add(pts[0].first)
        for (i in 0 until pts.size - 1) {
            val xi = pts[i].first
            val yi = pts[i].second
            val xi1 = pts[i + 1].first
            val yi1 = pts[i + 1].second
            val dx = f(xi1 - xi)
            val secant = f(f(yi1 - yi) / dx)
            if (abs(f(f(slopes[i] + slopes[i + 1]) - f(2 * secant))) < f(1e-6)) {
                cList.add(yi)
                bList.add(slopes[i])
                aList.add(f(f(0.5 * f(slopes[i + 1] - slopes[i])) / dx))
            } else {
                val aa = f(slopes[i] - secant)
                val bb = f(slopes[i + 1] - secant)
                val ksi = when {
                    f(aa * bb) >= 0.0 -> f(f(xi + xi1) * 0.5)
                    abs(aa) > abs(bb) -> f(xi1 + f(f(aa * dx) / f(slopes[i + 1] - slopes[i])))
                    else -> f(xi + f(f(bb * dx) / f(slopes[i + 1] - slopes[i])))
                }
                val sBar = f(f(f(2 * secant) - slopes[i + 1]) + f(f(f(slopes[i + 1] - slopes[i]) * f(ksi - xi)) / dx))
                val eta = f(f(sBar - slopes[i]) / f(ksi - xi))
                cList.add(yi)
                bList.add(slopes[i])
                aList.add(f(0.5 * eta))
                cList.add(f(yi + f(slopes[i] * f(ksi - xi)) + f(f(0.5 * eta) * f(f(ksi - xi) * f(ksi - xi)))))
                bList.add(sBar)
                aList.add(f(f(0.5 * f(slopes[i + 1] - sBar)) / f(xi1 - ksi)))
                knots.add(ksi)
            }
            knots.add(xi1)
        }
        return Fit(knots.toDoubleArray(), aList.toDoubleArray(), bList.toDoubleArray(), cList.toDoubleArray())
    }

    private fun adjustRgbSlopes(pts: List<Pair<Double, Double>>, slopes: DoubleArray, knots: DoubleArray): Boolean {
        var adjusted = false
        var i = 0
        for (j in knots.indices) {
            if (i >= pts.size - 1) break
            if (pts[i].first == knots[j]) continue
            val ksi = knots[j]
            val xi = pts[i].first
            val yi = pts[i].second
            val xi1 = pts[i + 1].first
            val yi1 = pts[i + 1].second
            val sBar = f(
                f(f(f(2 * f(yi1 - yi)) - f(f(ksi - xi) * slopes[i])) - f(f(xi1 - ksi) * slopes[i + 1])) /
                    f(xi1 - xi),
            )
            if (sBar < 0.0) {
                adjusted = true
                val secant = f(f(yi1 - yi) / f(xi1 - xi))
                val blend = f(f(f(f(ksi - xi) * slopes[i]) + f(f(xi1 - ksi) * slopes[i + 1])) / f(xi1 - xi))
                var aim = f(f(0.01 * 0.5) * f(slopes[i] + slopes[i + 1]))
                if (aim > secant) aim = secant
                val adjust = f(f(f(2 * secant) - aim) / blend)
                slopes[i] = f(slopes[i] * adjust)
                slopes[i + 1] = f(slopes[i + 1] * adjust)
            }
            i++
        }
        return adjusted
    }

    private fun fitHueCurve(curve: Curve, type: SplineType): Fit {
        val periodic = type == SplineType.PERIODIC_1 || type == SplineType.PERIODIC_0 || type == SplineType.HUE_HUE
        val horizontal = type != SplineType.DIAGONAL && type != SplineType.HUE_HUE
        val pts = prepHueCurveData(curve.points, periodic, horizontal)
        val slopes: DoubleArray
        if (curve.slopes.any { it != 0.0 }) {
            val list = curve.slopes.toMutableList()
            if (periodic) {
                list.add(0, list[list.size - 1])
                list.add(list[0])
            }
            slopes = list.toDoubleArray()
        } else {
            slopes = estimateHueSlopes(pts, periodic, horizontal || type == SplineType.HUE_HUE)
        }
        return fitHueSpline(pts, slopes)
    }

    private fun prepHueCurveData(
        points: List<Pair<Double, Double>>,
        periodic: Boolean,
        horizontal: Boolean,
    ): List<Pair<Double, Double>> {
        val n = points.size
        val out = points.map { (x, y) ->
            when {
                periodic && x < 0.0 -> f(x + 1.0) to (if (horizontal) y else f(y + 1.0))
                periodic && x >= 1.0 -> f(x - 1.0) to (if (horizontal) y else f(y - 1.0))
                else -> x to y
            }
        }.toMutableList()
        for (i in 0 until n) {
            var min = i
            for (j in i + 1 until n) if (out[j].first < out[min].first) min = j
            val tmp = out[i]
            out[i] = out[min]
            out[min] = tmp
        }
        val tol = f(2e-3)
        val xSpan = f(out[n - 1].first - out[0].first)
        for (i in 1 until n) {
            if (f(out[i].first - out[i - 1].first) < f(xSpan * tol)) {
                out[i] = f(out[i - 1].first + f(xSpan * tol)) to out[i].second
            }
        }
        if (!horizontal) {
            val ySpan = f(out[n - 1].second - out[0].second)
            for (i in 1 until n) {
                if (f(out[i].second - out[i - 1].second) < f(ySpan * tol)) {
                    out[i] = out[i].first to f(out[i - 1].second + f(ySpan * tol))
                }
            }
        }
        if (periodic) {
            val last = out[n - 1]
            out.add(0, f(last.first - 1.0) to (if (horizontal) last.second else f(last.second - 1.0)))
            val first = out[1]
            out.add(f(first.first + 1.0) to (if (horizontal) first.second else f(first.second + 1.0)))
        }
        return out
    }

    private fun estimateHueSlopes(
        pts: List<Pair<Double, Double>>,
        periodic: Boolean,
        horizontal: Boolean,
    ): DoubleArray {
        val n = pts.size
        val secantSlope = DoubleArray(n - 1)
        val secantLen = DoubleArray(n - 1)
        for (i in 0 until n - 1) {
            val dx = f(pts[i + 1].first - pts[i].first)
            val dy = f(pts[i + 1].second - pts[i].second)
            secantSlope[i] = f(dy / dx)
            secantLen[i] = f(sqrt(f(dx * dx + dy * dy)))
        }
        if (n == 2) return doubleArrayOf(secantSlope[0], secantSlope[0])
        val slopes = DoubleArray(n)
        if (horizontal) {
            for (i in 1 until n - 1) {
                val denom = f(secantSlope[i] + secantSlope[i - 1])
                val d = if (abs(denom) < f(1e-3)) (if (denom < 0.0) f(-1e-3) else f(1e-3)) else denom
                var s = f(f(f(2 * secantSlope[i]) * secantSlope[i - 1]) / d)
                if (f(secantSlope[i] * secantSlope[i - 1]) <= 0.0) s = 0.0
                slopes[i] = s
            }
            slopes[n - 1] = f(0.5 * f(f(3 * secantSlope[n - 2]) - slopes[n - 2]))
            slopes[0] = f(0.5 * f(f(3 * secantSlope[0]) - slopes[1]))
        } else {
            var i = 0
            while (true) {
                var j = i
                var dl = secantLen[i]
                while (j < n - 2 && abs(f(secantSlope[j + 1] - secantSlope[j])) < f(1e-6)) {
                    dl = f(dl + secantLen[j + 1])
                    j++
                }
                for (k in i..j) secantLen[k] = dl
                if (j >= n - 3) break
                i = j + 1
            }
            for (k in 1 until n - 1) {
                slopes[k] = f(
                    f(f(secantLen[k] * secantSlope[k]) + f(secantLen[k - 1] * secantSlope[k - 1])) /
                        f(secantLen[k] + secantLen[k - 1]),
                )
            }
            slopes[n - 1] = max(f(0.01), f(0.5 * f(f(3 * secantSlope[n - 2]) - slopes[n - 2])))
            slopes[0] = max(f(0.01), f(0.5 * f(f(3 * secantSlope[0]) - slopes[1])))
        }
        for (i in 0 until n - 1) {
            var k = f(0.2)
            if (abs(slopes[i]) > abs(slopes[i + 1])) k = f(1 - k)
            val mNearMin = f(slopes[i] + f(k * f(slopes[i + 1] - slopes[i])))
            var scale = 1.0
            if (mNearMin != 0.0) scale = f(f(f(0.75 * 2) * secantSlope[i]) / mNearMin)
            if (scale < 1.0) {
                slopes[i] = f(scale * slopes[i])
                slopes[i + 1] = f(scale * slopes[i + 1])
            }
        }
        if (periodic) {
            slopes[0] = slopes[n - 2]
            slopes[n - 1] = slopes[1]
        }
        return slopes
    }

    private fun calcKsi(i: Int, pts: List<Pair<Double, Double>>, slopes: DoubleArray): Double {
        val x0 = pts[i].first
        val y0 = pts[i].second
        val x1 = pts[i + 1].first
        val y1 = pts[i + 1].second
        val k = f(0.2)
        val dx = f(x1 - x0)
        var secant = f(f(y1 - y0) / dx)
        var m0 = slopes[i]
        var m1 = slopes[i + 1]
        if (secant < 0.0) {
            m0 = -slopes[i]
            m1 = -slopes[i + 1]
            secant = -secant
        }
        val xMid = f(x0 + f(0.5 * dx))
        val leftBnd = f(x0 + f(dx * k))
        val rightBnd = f(x1 - f(dx * k))
        var topBnd = leftBnd
        var bottomBnd = rightBnd
        var mMin = m0
        var mMax = m1
        if (m0 > m1) {
            mMax = m0
            mMin = m1
            topBnd = rightBnd
            bottomBnd = leftBnd
        }
        val dm = f(mMax - mMin)
        val b = f(1 - f(0.5 * k))
        val bHigh = f(mMin + f(b * dm))
        val bLow = f(mMin + f(f(1 - b) * dm))
        val bbb = f(mMax * 4)
        val bb = f(mMax * f(1.1))
        val mRelDiff = f(dm / max(f(0.01), mMax))
        val alpha = max(0.0, min(f(f(mRelDiff - f(0.05)) / f(f(0.75) - f(0.05))), 1.0))
        topBnd = f(xMid + f(alpha * f(topBnd - xMid)))
        bottomBnd = f(xMid + f(alpha * f(bottomBnd - xMid)))
        if (secant >= bbb) return xMid
        if (secant > bb) return f(topBnd + f(f(f(secant - bb) / f(bbb - bb)) * f(xMid - topBnd)))
        if (secant >= bHigh) return topBnd
        if (secant > bLow && bHigh != bLow) {
            return f(bottomBnd + f(f(f(secant - bLow) / f(bHigh - bLow)) * f(topBnd - bottomBnd)))
        }
        return bottomBnd
    }

    private fun fitHueSpline(pts: List<Pair<Double, Double>>, slopes: DoubleArray): Fit {
        val knots = ArrayList<Double>(pts.size * 2)
        val aList = ArrayList<Double>(pts.size * 2)
        val bList = ArrayList<Double>(pts.size * 2)
        val cList = ArrayList<Double>(pts.size * 2)
        knots.add(pts[0].first)
        for (i in 0 until pts.size - 1) {
            val x0 = pts[i].first
            val y0 = pts[i].second
            val x1 = pts[i + 1].first
            val y1 = pts[i + 1].second
            val dx = f(x1 - x0)
            val secant = f(f(y1 - y0) / dx)
            if (abs(f(f(slopes[i] + slopes[i + 1]) - f(2 * secant))) <= f(1e-5)) {
                cList.add(y0)
                bList.add(slopes[i])
                aList.add(f(f(0.5 * f(slopes[i + 1] - slopes[i])) / dx))
            } else {
                val ksi = calcKsi(i, pts, slopes)
                val mBar = f(f(f(2 * secant) - slopes[i + 1]) + f(f(f(slopes[i + 1] - slopes[i]) * f(ksi - x0)) / f(x1 - x0)))
                val eta = f(f(mBar - slopes[i]) / f(ksi - x0))
                cList.add(y0)
                bList.add(slopes[i])
                aList.add(f(0.5 * eta))
                cList.add(f(f(y0 + f(slopes[i] * f(ksi - x0))) + f(f(f(0.5 * eta) * f(ksi - x0)) * f(ksi - x0))))
                bList.add(mBar)
                aList.add(f(f(0.5 * f(slopes[i + 1] - mBar)) / f(x1 - ksi)))
                knots.add(ksi)
            }
            knots.add(x1)
        }
        return Fit(knots.toDoubleArray(), aList.toDoubleArray(), bList.toDoubleArray(), cList.toDoubleArray())
    }

    /** A fitted curve at x; the identity curve (null) gives [identity]. Continues linearly outside the knots. */
    fun evalCurve(fit: Fit?, x: Double, identity: Double = x): Double {
        if (fit == null) return identity
        val knots = fit.knots
        val a = fit.a
        val b = fit.b
        val c = fit.c
        val n = a.size
        val last = knots.size - 1
        if (x <= knots[0]) return (x - knots[0]) * b[0] + c[0]
        if (x >= knots[last]) {
            val t = knots[last] - knots[last - 1]
            val slope = 2 * a[n - 1] * t + b[n - 1]
            val offs = (a[n - 1] * t + b[n - 1]) * t + c[n - 1]
            return (x - knots[last]) * slope + offs
        }
        var i = 0
        while (i < last - 1 && !(x < knots[i + 1])) i++
        val t = x - knots[i]
        return (a[i] * t + b[i]) * t + c[i]
    }

    /** The x at which a monotone fitted curve gives y; the identity curve gives y. */
    fun evalCurveRev(fit: Fit?, y: Double): Double {
        if (fit == null) return y
        val knots = fit.knots
        val a = fit.a
        val b = fit.b
        val c = fit.c
        val n = a.size
        val last = knots.size - 1
        val tEnd = knots[last] - knots[last - 1]
        val endY = (a[n - 1] * tEnd + b[n - 1]) * tEnd + c[n - 1]
        if (y <= c[0]) return if (abs(b[0]) < 1e-5) knots[0] else (y - c[0]) / b[0] + knots[0]
        if (y >= endY) {
            val slope = 2 * a[n - 1] * tEnd + b[n - 1]
            return if (abs(slope) < 1e-5) knots[last] else (y - endY) / slope + knots[last]
        }
        var i = 0
        while (i < last - 1 && !(y < c[i + 1])) i++
        val c0 = c[i] - y
        val discrim = sqrt(b[i] * b[i] - 4 * a[i] * c0)
        val denom = discrim + b[i]
        if (abs(denom) < 1e-5) return if (abs(b[i]) < 1e-5) knots[i] else knots[i] - c0 / b[i]
        return knots[i] + (-2 * c0) / denom
    }
}

/**
 * Exact 120-degree color-wheel puck conversion from OpenFilm `adjust.mjs` (`WHEEL_REACH = 0.3`).
 */
object FilmColorWheels {
    const val WHEEL_REACH = 0.3

    data class WheelValue(val r: Float = 1f, val g: Float = 1f, val b: Float = 1f, val m: Float = 1f)
    data class Puck(val hue: Float, val distance: Float)

    fun toPuck(w: WheelValue): Puck {
        val mean = (w.r + w.g + w.b) / 3.0
        val x = (w.r - mean) - (w.g - mean) * 0.5 - (w.b - mean) * 0.5
        val y = (sqrt(3.0) * 0.5) * ((w.g - mean) - (w.b - mean))
        val far = min(1.0, hypot(x, y) / WHEEL_REACH)
        val hue = if (far > 1e-6) (((atan2(y, x) / (2.0 * PI)) + 1.0) % 1.0) else 0.0
        return Puck(hue.toFloat(), far.toFloat())
    }

    fun fromPuck(base: WheelValue, hue: Float, distance: Float): WheelValue {
        val a = hue * 2.0 * PI
        val d = distance.coerceIn(0f, 1f) * WHEEL_REACH * (2.0 / 3.0)
        val mean = (base.r + base.g + base.b) / 3.0
        val twoPi3 = (2.0 * PI) / 3.0
        fun ch(angle: Double): Float = (mean + cos(angle) * d).coerceIn(0.01, 1.99).toFloat()
        return WheelValue(r = ch(a), g = ch(a - twoPi3), b = ch(a + twoPi3), m = base.m)
    }
}

/**
 * Fast mobile RGB histogram + luma waveform scope data computed from ARGB_8888 pixels.
 */
data class FilmScopeData(
    val histR: IntArray,     // 64 bins
    val histG: IntArray,     // 64 bins
    val histB: IntArray,     // 64 bins
    val histLuma: IntArray,  // 64 bins
    val waveformCols: Int,   // e.g. 48 columns
    val waveformRows: Int,   // e.g. 24 rows
    val waveform: IntArray,  // waveformCols * waveformRows density
    val maxHist: Int,
    val maxWave: Int,
) {
    companion object {
        fun computeFromArgb(pixels: IntArray, width: Int, height: Int, bins: Int = 64, cols: Int = 48, rows: Int = 24): FilmScopeData {
            val hR = IntArray(bins)
            val hG = IntArray(bins)
            val hB = IntArray(bins)
            val hL = IntArray(bins)
            val wf = IntArray(cols * rows)
            if (width <= 0 || height <= 0 || pixels.isEmpty()) {
                return FilmScopeData(hR, hG, hB, hL, cols, rows, wf, 1, 1)
            }
            val stepX = max(1, width / 160)
            val stepY = max(1, height / 90)
            var y = 0
            while (y < height) {
                val rowOff = y * width
                var x = 0
                while (x < width) {
                    val argb = pixels[rowOff + x]
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    val l = ((54 * r + 183 * g + 19 * b) shr 8).coerceIn(0, 255)
                    hR[(r * bins) shr 8]++
                    hG[(g * bins) shr 8]++
                    hB[(b * bins) shr 8]++
                    hL[(l * bins) shr 8]++
                    val col = ((x * cols) / width).coerceIn(0, cols - 1)
                    val wRow = (rows - 1 - ((l * rows) shr 8)).coerceIn(0, rows - 1)
                    wf[wRow * cols + col]++
                    x += stepX
                }
                y += stepY
            }
            val maxH = maxOf(1, hR.max(), hG.max(), hB.max(), hL.max())
            val maxW = max(1, wf.max())
            return FilmScopeData(hR, hG, hB, hL, cols, rows, wf, maxH, maxW)
        }
    }
}
