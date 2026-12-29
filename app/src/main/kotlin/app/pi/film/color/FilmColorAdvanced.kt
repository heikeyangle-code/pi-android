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

    data class Curve(
        val points: List<Pair<Float, Float>>,
        val slopes: FloatArray = FloatArray(points.size) { 0f },
    )

    data class Fit(
        val knots: FloatArray,
        val a: FloatArray,
        val b: FloatArray,
        val c: FloatArray,
    )

    fun isIdentity(curve: Curve, type: SplineType): Boolean {
        if (curve.slopes.any { it != 0f }) return false
        return when (type) {
            SplineType.RGB, SplineType.DIAGONAL, SplineType.HUE_HUE -> curve.points.all { it.first == it.second }
            SplineType.PERIODIC_0 -> curve.points.all { it.second == 0f }
            else -> curve.points.all { it.second == 1f }
        }
    }

    fun fitCurve(curve: Curve, type: SplineType = SplineType.RGB): Fit? {
        if (curve.points.size < 2 || isIdentity(curve, type)) return null
        return if (type == SplineType.RGB) fitRgbCurve(curve) else fitPeriodicOrDiagCurve(curve, type)
    }

    private fun fitRgbCurve(curve: Curve): Fit {
        val pts = curve.points
        val slopes = if (curve.slopes.any { it != 0f }) curve.slopes.copyOf() else estimateRgbSlopes(pts)
        var fit = fitRgbSpline(pts, slopes)
        if (adjustRgbSlopes(pts, slopes, fit.knots)) {
            fit = fitRgbSpline(pts, slopes)
        }
        return fit
    }

    private fun estimateRgbSlopes(pts: List<Pair<Float, Float>>): FloatArray {
        val n = pts.size
        val secantSlope = FloatArray(n - 1)
        val secantLen = FloatArray(n - 1)
        for (i in 0 until n - 1) {
            val dx = (pts[i + 1].first - pts[i].first).coerceAtLeast(1e-6f)
            val dy = pts[i + 1].second - pts[i].second
            secantSlope[i] = dy / dx
            secantLen[i] = sqrt(dx * dx + dy * dy)
        }
        if (n == 2) return floatArrayOf(secantSlope[0], secantSlope[0])
        var i = 0
        while (true) {
            var j = i
            var dl = secantLen[i]
            while (j < n - 2 && abs(secantSlope[j + 1] - secantSlope[j]) < 1e-6f) {
                dl += secantLen[j + 1]
                j++
            }
            for (k in i..j) secantLen[k] = dl
            if (j >= n - 3) break
            i = j + 1
        }
        val slopes = FloatArray(n)
        for (k in 1 until n - 1) {
            slopes[k] = (secantLen[k] * secantSlope[k] + secantLen[k - 1] * secantSlope[k - 1]) /
                (secantLen[k] + secantLen[k - 1]).coerceAtLeast(1e-6f)
        }
        slopes[n - 1] = max(0.01f, 0.5f * (3f * secantSlope[n - 2] - slopes[n - 2]))
        slopes[0] = max(0.01f, 0.5f * (3f * secantSlope[0] - slopes[1]))
        return slopes
    }

    private fun fitRgbSpline(pts: List<Pair<Float, Float>>, slopes: FloatArray): Fit {
        val knots = ArrayList<Float>(pts.size * 2)
        val aList = ArrayList<Float>(pts.size * 2)
        val bList = ArrayList<Float>(pts.size * 2)
        val cList = ArrayList<Float>(pts.size * 2)
        knots.add(pts[0].first)
        for (i in 0 until pts.size - 1) {
            val (xi, yi) = pts[i]
            val (xi1, yi1) = pts[i + 1]
            val dx = (xi1 - xi).coerceAtLeast(1e-6f)
            val secant = (yi1 - yi) / dx
            if (abs((slopes[i] + slopes[i + 1]) - 2f * secant) < 1e-6f) {
                cList.add(yi); bList.add(slopes[i]); aList.add(0.5f * (slopes[i + 1] - slopes[i]) / dx)
            } else {
                val aa = slopes[i] - secant
                val bb = slopes[i + 1] - secant
                val ksi = when {
                    aa * bb >= 0f -> (xi + xi1) * 0.5f
                    abs(aa) > abs(bb) -> xi1 + (aa * dx) / (slopes[i + 1] - slopes[i])
                    else -> xi + (bb * dx) / (slopes[i + 1] - slopes[i])
                }.coerceIn(xi + 1e-5f, xi1 - 1e-5f)
                val sBar = (2f * secant - slopes[i + 1]) + ((slopes[i + 1] - slopes[i]) * (ksi - xi)) / dx
                val eta = (sBar - slopes[i]) / (ksi - xi)
                cList.add(yi); bList.add(slopes[i]); aList.add(0.5f * eta)
                val d = ksi - xi
                cList.add(yi + slopes[i] * d + 0.5f * eta * d * d)
                bList.add(sBar)
                aList.add(0.5f * (slopes[i + 1] - sBar) / (xi1 - ksi))
                knots.add(ksi)
            }
            knots.add(xi1)
        }
        return Fit(knots.toFloatArray(), aList.toFloatArray(), bList.toFloatArray(), cList.toFloatArray())
    }

    private fun adjustRgbSlopes(pts: List<Pair<Float, Float>>, slopes: FloatArray, knots: FloatArray): Boolean {
        var adjusted = false
        var i = 0
        for (k in knots) {
            if (i >= pts.size - 1) break
            if (pts[i].first == k) continue
            val (xi, yi) = pts[i]
            val (xi1, yi1) = pts[i + 1]
            val dx = (xi1 - xi).coerceAtLeast(1e-6f)
            val sBar = (2f * (yi1 - yi) - (k - xi) * slopes[i] - (xi1 - k) * slopes[i + 1]) / dx
            if (sBar < 0f) {
                adjusted = true
                val secant = (yi1 - yi) / dx
                val blend = ((k - xi) * slopes[i] + (xi1 - k) * slopes[i + 1]) / dx
                val aim = min(secant, 0.005f * (slopes[i] + slopes[i + 1]))
                if (abs(blend) > 1e-6f) {
                    val adj = (2f * secant - aim) / blend
                    slopes[i] *= adj
                    slopes[i + 1] *= adj
                }
            }
            i++
        }
        return adjusted
    }

    private fun fitPeriodicOrDiagCurve(curve: Curve, type: SplineType): Fit {
        val sorted = curve.points.sortedBy { it.first }
        val slopes = if (curve.slopes.any { it != 0f }) curve.slopes.copyOf() else estimateRgbSlopes(sorted)
        if (type == SplineType.PERIODIC_1 || type == SplineType.PERIODIC_0 || type == SplineType.HUE_HUE) {
            val periodicPts = ArrayList<Pair<Float, Float>>(sorted.size + 2)
            val last = sorted.last()
            val first = sorted.first()
            periodicPts.add((last.first - 1f) to if (type == SplineType.HUE_HUE) last.second - 1f else last.second)
            periodicPts.addAll(sorted)
            periodicPts.add((first.first + 1f) to if (type == SplineType.HUE_HUE) first.second + 1f else first.second)
            val extSlopes = FloatArray(periodicPts.size)
            extSlopes[0] = slopes.last()
            slopes.copyInto(extSlopes, 1)
            extSlopes[extSlopes.lastIndex] = slopes.first()
            return fitRgbSpline(periodicPts, extSlopes)
        }
        return fitRgbSpline(sorted, slopes)
    }

    fun evalCurve(fit: Fit?, x: Double, identity: Double = x): Double {
        if (fit == null) return identity
        val knots = fit.knots; val a = fit.a; val b = fit.b; val c = fit.c
        val n = a.size
        val last = knots.size - 1
        if (x <= knots[0]) return (x - knots[0]) * b[0] + c[0]
        if (x >= knots[last]) {
            val t = (knots[last] - knots[last - 1]).toDouble()
            val slope = 2.0 * a[n - 1] * t + b[n - 1]
            val offs = (a[n - 1] * t + b[n - 1]) * t + c[n - 1]
            return (x - knots[last]) * slope + offs
        }
        var i = 0
        while (i < last - 1 && x >= knots[i + 1]) i++
        val t = x - knots[i]
        return (a[i] * t + b[i]) * t + c[i]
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
