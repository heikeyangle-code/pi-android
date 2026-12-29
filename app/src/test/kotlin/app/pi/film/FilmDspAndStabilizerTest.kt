package app.pi.film

import app.pi.film.audio.FilmAudioDsp
import app.pi.film.audio.FilmAudioPlan
import app.pi.film.audio.VoiceCleanFilter
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmDocParser
import app.pi.film.treat.FilmStabilizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Unit tests ported directly from OpenFilm's upstream test suites:
 * - `packages/openfilm/src/stabilize.test.mjs`
 * - `packages/openfilm/src/sound-effects.test.mjs`
 * - `packages/openfilm/src/color/adjust.mjs`
 */
class FilmDspAndStabilizerTest {

    @Test
    fun stabilizerReadWriteAndSmoothSecondsMatchUpstream() {
        assertEquals("50", FilmStabilizer.steadyName(FilmStabilizer.SteadyConfig(strength = 50, crop = true)))
        assertEquals("7 uncropped", FilmStabilizer.steadyName(FilmStabilizer.SteadyConfig(strength = 7, crop = false)))
        assertEquals(FilmStabilizer.SteadyConfig(50, true), FilmStabilizer.readSteady("50"))
        assertEquals(FilmStabilizer.SteadyConfig(7, false), FilmStabilizer.readSteady("7 uncropped"))
        assertNull(FilmStabilizer.readSteady("0"))
        assertNull(FilmStabilizer.readSteady("101"))
        assertNull(FilmStabilizer.readSteady(""))
        assertTrue(FilmStabilizer.smoothSeconds(1) < 0.1)
        assertTrue(FilmStabilizer.smoothSeconds(100) > 1.5)
    }

    @Test
    fun stabilizerReducesShakeKeepsPanAndCapsZoom() {
        val n = 120
        val w = 640
        val h = 360
        val times = DoubleArray(n) { it / 30.0 }
        // Constant rightward pan + multi-frequency handheld shake (matches stabilize.test.mjs).
        val pathX = DoubleArray(n) { i ->
            val t = times[i]
            (-20.0 / 30.0) * i + 14.0 * sin(t * 7.0) + 9.0 * sin(t * 17.0)
        }
        val pathY = DoubleArray(n) { i ->
            val t = times[i]
            10.0 * sin(t * 11.0) + 6.0 * sin(t * 19.0)
        }
        val pathTurn = DoubleArray(n) { i ->
            val t = times[i]
            0.012 * sin(t * 9.0) + 0.006 * sin(t * 23.0)
        }
        val moves = Array(n) { i ->
            if (i == 0) doubleArrayOf(0.0, 0.0, 0.0)
            else doubleArrayOf(
                (pathX[i] - pathX[i - 1]) / w,
                (pathY[i] - pathY[i - 1]) / h,
                pathTurn[i] - pathTurn[i - 1],
            )
        }
        val motion = FilmStabilizer.MotionData(w, h, times, moves)

        val cropped = FilmStabilizer.steadyPlan(motion, FilmStabilizer.SteadyConfig(strength = 60, crop = true))
        assertTrue("expected zoom > 1, got ${cropped.zoom}", cropped.zoom > 1.0)
        assertTrue("expected zoom <= MAX_ZOOM, got ${cropped.zoom}", cropped.zoom <= FilmStabilizer.MAX_ZOOM + 1e-6)
        assertEquals(1.0, cropped.pad, 1e-6)

        val uncropped = FilmStabilizer.steadyPlan(motion, FilmStabilizer.SteadyConfig(strength = 60, crop = false))
        assertEquals(1.0, uncropped.zoom, 1e-6)
        assertTrue("expected pad > 1, got ${uncropped.pad}", uncropped.pad > 1.0)

        // Resulting stabilized path keeps the pan and substantially reduces frame-to-frame jerk.
        val stabX = DoubleArray(n) { pathX[it] - cropped.xPx[it] }
        val stabY = DoubleArray(n) { pathY[it] - cropped.yPx[it] }
        var jerkBefore = 0.0
        var jerkAfter = 0.0
        for (i in 2 until n) {
            val dx0 = pathX[i] - pathX[i - 1]
            val dx1 = pathX[i - 1] - pathX[i - 2]
            val dy0 = pathY[i] - pathY[i - 1]
            val dy1 = pathY[i - 1] - pathY[i - 2]
            jerkBefore += hypot(dx0 - dx1, dy0 - dy1)

            val sdx0 = stabX[i] - stabX[i - 1]
            val sdx1 = stabX[i - 1] - stabX[i - 2]
            val sdy0 = stabY[i] - stabY[i - 1]
            val sdy1 = stabY[i - 1] - stabY[i - 2]
            jerkAfter += hypot(sdx0 - sdx1, sdy0 - sdy1)
        }
        assertTrue("expected jerk reduction ($jerkBefore -> $jerkAfter)", jerkAfter < jerkBefore * 0.5)
        val avgPan = (stabX[n - 1] - stabX[0]) / (n - 1)
        assertTrue("expected negative pan preserved, got $avgPan", avgPan < -0.4)

        // Still shot stays untouched.
        val still = FilmStabilizer.MotionData(w, h, times, Array(n) { doubleArrayOf(0.0, 0.0, 0.0) })
        val stillPlan = FilmStabilizer.steadyPlan(still, FilmStabilizer.SteadyConfig(strength = 100, crop = true))
        assertTrue(stillPlan.zoom < 1.001)
    }

    @Test
    fun audioDspEqualizerChannelsAndVoiceCleanMatchUpstream() {
        val sr = 48000
        // 0 dB biquad bell is unity via pole-zero cancellation: b0=1, b1=a1, b2=a2.
        val flat = FilmAudioDsp.twoPoles(sr, 1000.0, "bell", db = 0.0, q = 0.707)
        assertEquals(1.0, flat.b0, 1e-6)
        assertEquals(flat.a1, flat.b1, 1e-6)
        assertEquals(flat.a2, flat.b2, 1e-6)

        // High shelf -12 dB attenuates 10 kHz tone.
        val n = 4800
        val hiL = FloatArray(n) { sin(2.0 * PI * 10000.0 * it / sr).toFloat() * 0.5f }
        val hiR = hiL.copyOf()
        val rmsBefore = rms(hiL)
        FilmAudioDsp.buildEqualizer(sr, lowDb = 0.0, midDb = 0.0, highDb = -12.0).forEach {
            it.processStereoInPlace(hiL, hiR)
        }
        val rmsAfter = rms(hiL, start = 1200)
        assertTrue("expected high cut ($rmsBefore -> $rmsAfter)", rmsAfter < rmsBefore * 0.45)

        // Channel routing + balance.
        val l = floatArrayOf(0.8f, 0.4f)
        val r = floatArrayOf(0.2f, 0.6f)
        FilmAudioDsp.applyChannelsAndBalance(l, r, mode = "swap", balance = 0.0)
        assertEquals(0.2f, l[0], 1e-6f)
        assertEquals(0.8f, r[0], 1e-6f)

        val bl = floatArrayOf(1f)
        val br = floatArrayOf(1f)
        FilmAudioDsp.applyChannelsAndBalance(bl, br, mode = null, balance = 0.6)
        assertEquals(0.4f, bl[0], 1e-5f)
        assertEquals(1.0f, br[0], 1e-5f)

        // VoiceClean 75Hz high-pass removes 25Hz rumble while keeping 1kHz speech tone intact.
        val rumbleL = FloatArray(sr / 2) { sin(2.0 * PI * 25.0 * it / sr).toFloat() * 0.4f }
        val rumbleR = rumbleL.copyOf()
        val speechL = FloatArray(sr / 2) { sin(2.0 * PI * 1000.0 * it / sr).toFloat() * 0.4f }
        val speechR = speechL.copyOf()
        val rumbleFilter = VoiceCleanFilter(amount = 1.0, sampleRate = sr)
        val speechFilter = VoiceCleanFilter(amount = 1.0, sampleRate = sr)
        rumbleFilter.processStereoInPlace(rumbleL, rumbleR)
        speechFilter.processStereoInPlace(speechL, speechR)
        assertTrue(rms(rumbleL, start = sr / 4) < rms(speechL, start = sr / 4) * 0.25)

        // Audio plan extracts voiceClean.amount on standalone <audio> clips too.
        val html = """
            <!doctype html>
            <html><head><meta name="viewport" content="width=1920, height=1080"></head>
            <body>
              <section id="vo"><audio id="a1" src="vo.wav#t=0,5" overrides='[{"voiceClean":{"amount":0.65}}]'></audio></section>
            </body></html>
        """.trimIndent()
        val resolved = FilmAudioPlan.resolveClips(FilmDocParser.parse(html))
        assertEquals(0.65, resolved.first().voiceCleanAmount, 1e-6)
    }

    @Test
    fun colorGradeAcesCctConstantsAndLutRoundTripMatchAdjustMjs() {
        assertEquals(0.4f, FilmColorGrade.WARM_STOPS, 1e-6f)
        assertEquals(0.3f, FilmColorGrade.TINT_STOPS, 1e-6f)
        assertEquals(0.6f, FilmColorGrade.CONTRAST_LOG2, 1e-6f)
        assertEquals(0.5f, FilmColorGrade.FADE_PIVOT, 1e-6f)
        assertEquals(0.6f, FilmColorGrade.FADE_SPAN, 1e-6f)
        assertEquals(0.2f, FilmColorGrade.FADE_SAT, 1e-6f)

        assertEquals(0.06f, FilmColorGrade.vibranceBoost(0.1f), 1e-5f)
        assertEquals(0.09f, FilmColorGrade.vibranceBoost(0.3f), 1e-5f)
        assertEquals(0.04f, FilmColorGrade.vibranceBoost(0.6f), 1e-5f)

        // Identity round-trip through sRGB <-> linear <-> ACEScct.
        val id = FilmColorGrade()
        val px = id.apply(0.42f, 0.61f, 0.25f)
        assertTrue(abs(px[0] - 0.42f) < 1e-3f)
        assertTrue(abs(px[1] - 0.61f) < 1e-3f)
        assertTrue(abs(px[2] - 0.25f) < 1e-3f)

        // Exposure and fade semantics.
        val brighter = FilmColorGrade(exposure = 1.0f).apply(0.3f, 0.3f, 0.3f)
        assertTrue(brighter[0] > 0.35f)
        val faded = FilmColorGrade(fade = 100f).apply(0f, 0f, 0f)
        assertTrue("fade should lift pure black floor, got ${faded[0]}", faded[0] > 0.1f)

        // CSS round-trip preserves brilliance and --of-lut.
        val g = FilmColorGrade(brilliance = 25f, highlights = -15f, lutPath = "luts/kodak.cube", lutStrength = 0.75f)
        val css = g.toCssProperties().entries.joinToString("; ") { "${it.key}: ${it.value}" }
        val parsed = FilmColorGrade.fromCssStyle(css)
        assertEquals(25f, parsed.brilliance, 1e-5f)
        assertEquals(-15f, parsed.highlights, 1e-5f)
        assertEquals("luts/kodak.cube", parsed.lutPath)
        assertEquals(0.75f, parsed.lutStrength, 1e-5f)
    }

    @Test
    fun deflickerBalancesAlternatingFlickerAndStopsAtCut() {
        val frames = List(15) { i ->
            val base = if (i % 2 == 0) 90f else 110f
            FloatArray(app.pi.film.treat.FilmDeflicker.BANDS) { base }
        }
        val gainsEven = app.pi.film.treat.FilmDeflicker.evenGains(frames, 6)
        val gainsOdd = app.pi.film.treat.FilmDeflicker.evenGains(frames, 7)
        assertTrue("darker frame should be brightened, got ${gainsEven[12]}", gainsEven[12] > 1.04f)
        assertTrue("brighter frame should be darkened, got ${gainsOdd[12]}", gainsOdd[12] < 0.96f)

        // Sudden sustained illumination jump splits range at the cut.
        val withCut = List(15) { i ->
            val base = if (i < 7) 60f else 180f
            FloatArray(app.pi.film.treat.FilmDeflicker.BANDS) { base }
        }
        val beforeCut = app.pi.film.treat.FilmDeflicker.sameLight(withCut, 4)
        val afterCut = app.pi.film.treat.FilmDeflicker.sameLight(withCut, 10)
        assertTrue(beforeCut.last <= 6)
        assertTrue(afterCut.first >= 7)
    }

    @Test
    fun ctfParserReadsDesktopOpenFilmAdjustOps() {
        val perStop = FilmColorGrade.PER_STOP
        val ctf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ProcessList version="2.5" id="shot-1">
              <GradingPrimary name="adjust" style="Log" inBitDepth="32f" outBitDepth="32f">
                <Brightness rgb="${0.2f * perStop} 0 ${-0.2f * perStop}" master="${1.0f * perStop}"/>
                <Contrast rgb="1 1 1" master="1.23114"/>
                <Saturation>1.25</Saturation>
              </GradingPrimary>
              <GradingTone name="adjust-tone" style="Log" inBitDepth="32f" outBitDepth="32f">
                <Highlights rgb="1 1 1" master="1.2"/>
                <Midtones rgb="1 1 1" master="1.1"/>
              </GradingTone>
              <ASC_CDL name="adjust-fade" inBitDepth="32f" outBitDepth="32f">
                <SOPNode><Slope>0.7 0.7 0.7</Slope><Offset>0.15 0.15 0.15</Offset><Power>1 1 1</Power></SOPNode>
              </ASC_CDL>
            </ProcessList>
        """.trimIndent()
        val g = app.pi.film.color.FilmCtfParser.parseAdjustGrade(ctf)
        assertEquals(1.0f, g.exposure, 0.05f)
        assertEquals(50.0f, g.temperature, 1.0f)
        assertEquals(25.0f, g.saturation, 0.5f)
        assertEquals(25.0f, g.highlights, 0.5f)
        assertEquals(25.0f, g.brilliance, 0.5f)
        assertEquals(50.0f, g.fade, 0.5f)
    }

    @Test
    fun voiceEnhanceFilterProcessesChunkedAudioSmoothly() {
        val sr = 48000
        val enhancer = app.pi.film.audio.VoiceEnhanceFilter(amount = 0.8, sampleRate = sr)
        val total = sr // 1 second
        val left = FloatArray(total) { sin(2.0 * PI * 1200.0 * it / sr).toFloat() * 0.25f }
        val right = left.copyOf()
        // Process in irregular chunk sizes to verify ring-buffer continuity.
        var pos = 0
        val chunks = intArrayOf(137, 512, 333, 1024)
        var cIdx = 0
        while (pos < total) {
            val len = minOf(chunks[cIdx % chunks.size], total - pos)
            val lChunk = left.copyOfRange(pos, pos + len)
            val rChunk = right.copyOfRange(pos, pos + len)
            enhancer.processStereoInPlace(lChunk, rChunk, length = len)
            System.arraycopy(lChunk, 0, left, pos, len)
            System.arraycopy(rChunk, 0, right, pos, len)
            pos += len
            cIdx++
        }
        val tailRms = rms(left, start = sr / 2)
        assertTrue("expected audible voice output, got $tailRms", tailRms > 0.08)
        assertTrue("expected finite samples", left.all { it.isFinite() })
    }

    @Test
    fun fourierSpectralCleanAndPlaceAcousticsMatchUpstream() {
        // Stereo FFT round-trip preserves left (re) and right (im).
        val n = 64
        val re = DoubleArray(n) { sin(2.0 * PI * 3.0 * it / n) }
        val im = DoubleArray(n) { kotlin.math.cos(2.0 * PI * 5.0 * it / n) }
        val origRe = re.copyOf()
        val origIm = im.copyOf()
        val fft = app.pi.film.audio.FilmFourier.ofSize(n)
        fft.forward(re, im)
        fft.inverse(re, im)
        for (i in 0 until n) {
            assertEquals(origRe[i], re[i], 1e-10)
            assertEquals(origIm[i], im[i], 1e-10)
        }

        // All 15 OpenFilm acoustic presets exist.
        assertEquals(15, app.pi.film.audio.PlaceAcoustics.PRESETS.size)
        assertEquals(0.0, app.pi.film.audio.PlaceAcoustics.along(listOf(420.0 to 0.0, 2400.0 to 5.0), 420.0), 1e-6)
        assertEquals(1.0, app.pi.film.audio.PlaceAcoustics.bent(10.0), 1e-6)
        assertEquals(-1.0, app.pi.film.audio.PlaceAcoustics.bent(-10.0), 1e-6)

        // PlaceFilter phone attenuates 80Hz rumble compared to 1500Hz midband.
        val sr = 48000
        val loL = FloatArray(sr / 2) { sin(2.0 * PI * 80.0 * it / sr).toFloat() * 0.3f }
        val loR = loL.copyOf()
        val midL = FloatArray(sr / 2) { sin(2.0 * PI * 1500.0 * it / sr).toFloat() * 0.3f }
        val midR = midL.copyOf()
        app.pi.film.audio.PlaceFilter("phone", 1.0, sr).processStereoInPlace(loL, loR)
        app.pi.film.audio.PlaceFilter("phone", 1.0, sr).processStereoInPlace(midL, midR)
        assertTrue("phone should attenuate 80Hz vs 1.5kHz", rms(loL, start = sr / 4) < rms(midL, start = sr / 4) * 0.4)

        // SpectralCleanFilter runs cleanly across chunks & keeps steady noise output finite and attenuated.
        val clean = app.pi.film.audio.SpectralCleanFilter(noise = 0.8, echo = 0.4)
        assertEquals(2048 + 40 * 512, clean.latencyFrames)
        assertEquals(22 * 240, app.pi.film.audio.VoiceEnhanceFilter(0.5, 48000).latencyFrames)
        var rng = 42
        fun nextRand(): Float {
            rng = rng * 1664525 + 1013904223
            return ((rng ushr 16) and 0xFFFF) / 32768f - 1f
        }
        val noiseBufL = FloatArray(sr * 2) { nextRand() * 0.05f }
        val noiseBufR = noiseBufL.copyOf()
        val inRms = rms(noiseBufL, start = sr)
        clean.processStereoInPlace(noiseBufL, noiseBufR)
        assertTrue(noiseBufL.all { it.isFinite() })
        val outRms = rms(noiseBufL, start = sr)
        assertTrue("expected steady noise reduction ($inRms -> $outRms)", outRms < inRms)
    }

    @Test
    fun bsplineColorWheelsAndScopesWorkAccurately() {
        val identity = app.pi.film.color.FilmBSpline.Curve(listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0))
        assertTrue(app.pi.film.color.FilmBSpline.isIdentity(identity, app.pi.film.color.FilmBSpline.SplineType.RGB))

        val sCurve = app.pi.film.color.FilmBSpline.Curve(listOf(0.0 to 0.0, 0.25 to 0.18, 0.75 to 0.82, 1.0 to 1.0))
        val fit = app.pi.film.color.FilmBSpline.fitCurve(sCurve, app.pi.film.color.FilmBSpline.SplineType.RGB)
        assertTrue(fit != null)
        assertEquals(0.0, app.pi.film.color.FilmBSpline.evalCurve(fit, 0.0), 1e-4)
        assertEquals(0.18, app.pi.film.color.FilmBSpline.evalCurve(fit, 0.25), 1e-3)
        assertEquals(0.5, app.pi.film.color.FilmBSpline.evalCurve(fit, 0.5), 0.02)
        assertEquals(0.82, app.pi.film.color.FilmBSpline.evalCurve(fit, 0.75), 1e-3)
        assertEquals(1.0, app.pi.film.color.FilmBSpline.evalCurve(fit, 1.0), 1e-4)

        // Color wheel puck round-trip.
        val wheel = app.pi.film.color.FilmColorWheels.fromPuck(
            app.pi.film.color.FilmColorWheels.WheelValue(1f, 1f, 1f, 1f),
            hue = 0.25f,
            distance = 0.5f,
        )
        val puck = app.pi.film.color.FilmColorWheels.toPuck(wheel)
        assertEquals(0.25f, puck.hue, 0.02f)
        assertEquals(0.5f, puck.distance, 0.02f)

        // Scopes compute valid histogram & waveform densities.
        val px = IntArray(40 * 20) { 0xFFFF8040.toInt() }
        val scope = app.pi.film.color.FilmScopeData.computeFromArgb(px, 40, 20)
        assertTrue(scope.histR.sum() == scope.histG.sum())
        assertTrue(scope.maxWave > 0)
    }

    private fun rms(buf: FloatArray, start: Int = 0): Double {
        var sum = 0.0
        var count = 0
        for (i in start until buf.size) {
            sum += buf[i].toDouble() * buf[i].toDouble()
            count++
        }
        return if (count > 0) sqrt(sum / count) else 0.0
    }
}
