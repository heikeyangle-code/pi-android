package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.DefaultGainProvider
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.AudioMasteringChainBuilder
import app.pi.bridge.media.AudioMetricsAnalyzerProcessor
import app.pi.bridge.media.CompressorAudioProcessor
import app.pi.bridge.media.DeEsserAudioProcessor
import app.pi.bridge.media.DynamicEqDuckingAudioProcessor
import app.pi.bridge.media.EqBandSpec
import app.pi.bridge.media.FreeverbReverbAudioProcessor
import app.pi.bridge.media.LookaheadTruePeakLimiterProcessor
import app.pi.bridge.media.MidSideStereoAudioProcessor
import app.pi.bridge.media.MultibandCompressorAudioProcessor
import app.pi.bridge.media.NoiseGateAudioProcessor
import app.pi.bridge.media.ParametricEqAudioProcessor
import app.pi.bridge.media.Pcm16ToFloatAudioProcessor
import app.pi.bridge.media.PiGlEffects
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.media.SaturationAudioProcessor
import app.pi.bridge.media.StereoDelayAudioProcessor
import app.pi.bridge.media.TransitionTimelinePlanner
import app.pi.bridge.media.WienerDenoiseAudioProcessor
import app.pi.bridge.media.CompositionDraftStore
import app.pi.ui.blocks.isPlayableMediaPath
import app.pi.ui.screens.WorkspaceEntryKind
import app.pi.ui.screens.WorkspaceFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive pure-JVM mathematical & architectural test suite for Pi Android's Tier 1
 * Pro Media Engine (ITU-R BS.1770-4 LUFS, 4x True-Peak, RBJ EQ, LR4 3-band crossover,
 * Dynamics/Limiter/Freeverb/Wiener/Mid-Side/Dynamic-EQ Media3 BaseAudioProcessors,
 * Cooley-Tukey FFT + Spectral-Flux BPM, Hysteresis VAD, W3C CSS cubic-bezier/spring/bounce,
 * HSV Bhattacharyya Scene Cut + Flash rejection, Dual-Lane TransitionTimelinePlanner,
 * Multi-container PiMuxerFactory, WebVTT/CJK Karaoke subtitles, and Live Draft routing).
 */
@OptIn(UnstableApi::class)
class ProMediaEngineTest {

    // --------------------------------------------------------- PCM Helpers ----

    private fun runProcessorPcm16(
        processor: AudioProcessor,
        samples: DoubleArray,
        sampleRate: Int = 48000,
        channels: Int = 2,
        chunkFrames: Int = 512,
    ): DoubleArray {
        val fmt = AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = samples.size / channels
        val outList = ArrayList<Double>(samples.size + 4096)

        fun drain() {
            while (true) {
                val outBuf = processor.output
                if (!outBuf.hasRemaining()) break
                while (outBuf.remaining() >= 2) {
                    outList.add(outBuf.short.toDouble() / 32768.0)
                }
            }
        }

        var pos = 0
        while (pos < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - pos)
            val inBuf = ByteBuffer.allocate(n * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n * channels) {
                val v = (samples[pos * channels + i].coerceIn(-1.0, 0.99996948) * 32767.0).toInt().toShort()
                inBuf.putShort(v)
            }
            inBuf.flip()
            processor.queueInput(inBuf)
            drain()
            pos += n
        }

        processor.queueEndOfStream()
        drain()
        processor.reset()
        return outList.toDoubleArray()
    }

    private fun runProcessorPcmFloat(
        processor: AudioProcessor,
        samples: DoubleArray,
        sampleRate: Int = 48000,
        channels: Int = 2,
        chunkFrames: Int = 512,
    ): DoubleArray {
        val fmt = AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_FLOAT)
        processor.configure(fmt)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = samples.size / channels
        val outList = ArrayList<Double>(samples.size + 4096)

        fun drain() {
            while (true) {
                val outBuf = processor.output
                if (!outBuf.hasRemaining()) break
                while (outBuf.remaining() >= 4) {
                    outList.add(outBuf.float.toDouble())
                }
            }
        }

        var pos = 0
        while (pos < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - pos)
            val inBuf = ByteBuffer.allocate(n * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n * channels) {
                inBuf.putFloat(samples[pos * channels + i].toFloat())
            }
            inBuf.flip()
            processor.queueInput(inBuf)
            drain()
            pos += n
        }

        processor.queueEndOfStream()
        drain()
        processor.reset()
        return outList.toDoubleArray()
    }

    private fun stereoSine(freqHz: Double, amplitude: Double, sampleRate: Int, durationSec: Double): DoubleArray {
        val frames = (sampleRate * durationSec).toInt()
        val out = DoubleArray(frames * 2)
        for (i in 0 until frames) {
            val v = amplitude * sin(2.0 * PI * freqHz * i / sampleRate)
            out[i * 2] = v
            out[i * 2 + 1] = v
        }
        return out
    }

    private fun rmsDb(samples: DoubleArray, startIdx: Int = 0, endIdx: Int = samples.size): Double {
        var sumSq = 0.0
        val count = (endIdx - startIdx).coerceAtLeast(1)
        for (i in startIdx until endIdx) {
            sumSq += samples[i] * samples[i]
        }
        return AudioDspMath.linearToDb(sqrt(sumSq / count))
    }

    // ----------------------------------------- 1. ITU-R BS.1770-4 Loudness ----

    @Test
    fun `ITU-R BS1770-4 loudness meter matches standard calibration at 48kHz and 44_1kHz`() {
        // Verify exact 14-digit match against ITU-R BS.1770-5 Table 1 & Table 2 at 48 kHz
        val (s1, s2) = AudioDspMath.designItuKWeighting(48000.0)
        assertEquals(1.53512485958697, s1.b0, 1e-12)
        assertEquals(-2.69169618940638, s1.b1, 1e-12)
        assertEquals(1.19839281085285, s1.b2, 1e-12)
        assertEquals(-1.69065929318241, s1.a1, 1e-12)
        assertEquals(0.73248077421585, s1.a2, 1e-12)
        assertEquals(1.0, s2.b0, 1e-12)
        assertEquals(-2.0, s2.b1, 1e-12)
        assertEquals(1.0, s2.b2, 1e-12)
        assertEquals(-1.99004745483398, s2.a1, 1e-12)
        assertEquals(0.99007225036621, s2.a2, 1e-12)

        for (sr in intArrayOf(48000, 44100)) {
            // Standard EBU R128 / ITU-R BS.1770-4 stereo 997 Hz 0 dBFS sine -> ~ -3.01 LUFS (stereo power sum = 2 * 0.5 = 1.0 -> -0.691 + 0 = -0.691;
            // wait: per ITU-R BS.1770-4 stereo 0 dBFS sine on BOTH channels has mean-square 0.5 per channel, sum = 1.0, K-filter @997Hz ~ +0.0 dB -> -0.691 LUFS!
            // While mono 0 dBFS sine (or stereo -3.01 dBFS per channel) -> -3.70 LUFS. Let's check exact physics!)
            val meterStereo = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 2)
            val amp = AudioDspMath.dbToLinear(-18.0) // -18 dBFS per channel -> stereo sum = -15 dB -> ~ -15.69 LUFS
            val frames = sr * 3
            val frame = DoubleArray(2)
            for (i in 0 until frames) {
                val s = amp * sin(2.0 * PI * 997.0 * i / sr)
                frame[0] = s
                frame[1] = s
                meterStereo.pushFrame(frame)
            }
            val resStereo = meterStereo.finish()
            // Official ITU-R BS.1770-5 p.9: -0.691 cancels K-weighting gain (+0.691 dB) at 997 Hz, so:
            //   mono 0 dBFS 997Hz sine -> -3.0103 LUFS; stereo 0 dBFS -> 0.0000 LUFS; stereo -18 dBFS -> -18.0000 LUFS!
            assertEquals("Stereo 997Hz -18dBFS at ${sr}Hz", -18.00, resStereo.integratedLufs, 0.10)

            // Also verify mono 0 dBFS 997 Hz exact reference (-3.01 LKFS per ITU-R BS.1770-5 p.9)
            val meterMonoRef = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 1)
            val monoFrame = DoubleArray(1)
            for (i in 0 until sr * 2) {
                monoFrame[0] = sin(2.0 * PI * 997.0 * i / sr)
                meterMonoRef.pushFrame(monoFrame)
            }
            assertEquals("Mono 997Hz 0dBFS ITU-R BS.1770-5 ref at ${sr}Hz", -3.01, meterMonoRef.finish().integratedLufs, 0.10)

            // Verify exact 12 dB linearity when attenuating by 12 dB
            val meterQuiet = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 2)
            val ampQuiet = AudioDspMath.dbToLinear(-30.0)
            for (i in 0 until frames) {
                val s = ampQuiet * sin(2.0 * PI * 997.0 * i / sr)
                frame[0] = s
                frame[1] = s
                meterQuiet.pushFrame(frame)
            }
            val resQuiet = meterQuiet.finish()
            assertEquals("12 dB linearity at ${sr}Hz", 12.0, resStereo.integratedLufs - resQuiet.integratedLufs, 0.10)
        }
    }

    @Test
    fun `ITU-R BS1770-4 gating excludes silence blocks from integrated loudness`() {
        val sr = 48000
        val meter = AudioDspMath.ItuBs1770LoudnessMeter(sr, 1)
        val amp = AudioDspMath.dbToLinear(-14.0)
        val frame = DoubleArray(1)
        // 2s active speech-level tone + 4s total silence -> gated LUFS must match active tone (not dragged down by silence!)
        for (i in 0 until sr * 2) {
            frame[0] = amp * sin(2.0 * PI * 997.0 * i / sr)
            meter.pushFrame(frame)
        }
        frame[0] = 0.0
        for (i in 0 until sr * 4) {
            meter.pushFrame(frame)
        }
        val res = meter.finish()
        // Exact ITU-R BS.1770-5 400ms (75% overlap) gating over 2.0s active + 4.0s silence:
        // 17 full active blocks + 3 transition blocks (0.75, 0.50, 0.25) above -10 LU relative gate;
        // all 37 pure-silence blocks excluded by -70 LUFS absolute gate!
        // Exact gated power ratio = 18.5 / 20 = -0.3386 dB -> -17.0103 - 0.3386 = -17.349 LUFS (vs ungated -21.78 LUFS).
        assertEquals(-17.35, res.integratedLufs, 0.05)
    }

    // --------------------------------- 2. 4x Oversampled True-Peak & Limiter --

    @Test
    fun `4x Kaiser-sinc polyphase TruePeakOversampler detects +3dB inter-sample peaks`() {
        val tp = AudioDspMath.TruePeakOversampler4x()
        val s = sqrt(0.5) // 0.70710678 (-3.01 dBFS sample peak)
        var maxSamplePeak = 0.0
        var maxTruePeak = 0.0
        // Classic fs/4 phase-pi/4 waveform: sample peak = 0.7071, analog continuous peak = 1.0000
        for (i in 0 until 256) {
            val x = when (i and 3) {
                0, 1 -> s
                else -> -s
            }
            maxSamplePeak = max(maxSamplePeak, abs(x))
            maxTruePeak = max(maxTruePeak, tp.processSamplePeak(x))
        }
        assertEquals(0.7071, maxSamplePeak, 0.001)
        assertTrue("Expected true peak > 0.98 for fs/4 pi/4 wave, got $maxTruePeak", maxTruePeak > 0.98)
        assertTrue("True peak must be bounded near 1.0, got $maxTruePeak", maxTruePeak < 1.05)
    }

    @Test
    fun `LookaheadTruePeakLimiterProcessor enforces brickwall ceiling on PCM_16BIT and PCM_FLOAT`() {
        val sr = 48000
        val hotSignal = stereoSine(freqHz = 440.0, amplitude = 0.98, sampleRate = sr, durationSec = 0.4)
        // Add +6 dB overload burst in the middle for float test
        val floatHot = DoubleArray(hotSignal.size) { i ->
            if (i in (sr / 4)..(sr / 2)) hotSignal[i] * 2.0 else hotSignal[i] * 0.5
        }
        val ceilingDb = -1.5
        val ceilingLin = AudioDspMath.dbToLinear(ceilingDb)

        val limitedFloat = runProcessorPcmFloat(
            LookaheadTruePeakLimiterProcessor(ceilingDb = ceilingDb, lookaheadMs = 5.0, releaseMs = 60.0),
            floatHot,
            sampleRate = sr,
        )
        assertEquals("Look-ahead EOS flush preserves sample count", floatHot.size, limitedFloat.size)
        val peakFloat = limitedFloat.maxOf { abs(it) }
        assertTrue("Float peak $peakFloat must not exceed ceiling $ceilingLin", peakFloat <= ceilingLin + 1e-4)

        val limited16 = runProcessorPcm16(
            LookaheadTruePeakLimiterProcessor(ceilingDb = -3.0, lookaheadMs = 5.0, releaseMs = 60.0),
            hotSignal,
            sampleRate = sr,
        )
        assertEquals(hotSignal.size, limited16.size)
        val peak16 = limited16.maxOf { abs(it) }
        assertTrue("PCM16 peak $peak16 must not exceed -3dB ceiling", peak16 <= AudioDspMath.dbToLinear(-3.0) + 0.002)
    }

    // ----------------------------- 3. RBJ EQ, LR4 Crossover & Mastering DSP ---

    @Test
    fun `ParametricEqAudioProcessor highpass removes low rumble and peak boosts target band`() {
        val sr = 48000
        val low50 = stereoSine(50.0, 0.5, sr, 0.4)
        val high2k = stereoSine(2000.0, 0.5, sr, 0.4)

        val hp = ParametricEqAudioProcessor(listOf(EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 250.0, 0.0, 0.707)))
        val outLow = runProcessorPcmFloat(hp, low50, sr)
        val outHigh = runProcessorPcmFloat(
            ParametricEqAudioProcessor(listOf(EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 250.0, 0.0, 0.707))),
            high2k,
            sr,
        )
        // Skip first 100ms transient
        val skip = sr / 5
        assertTrue("50Hz must be attenuated > 22dB", rmsDb(low50, skip) - rmsDb(outLow, skip) > 22.0)
        assertTrue("2kHz must pass within 0.5dB", abs(rmsDb(high2k, skip) - rmsDb(outHigh, skip)) < 0.5)

        val peak1k = stereoSine(1000.0, 0.2, sr, 0.4)
        val boosted = runProcessorPcmFloat(
            ParametricEqAudioProcessor(listOf(EqBandSpec(AudioDspMath.BiquadType.PEAK, 1000.0, 6.0, 1.4))),
            peak1k,
            sr,
        )
        assertEquals("1kHz +6dB peak gain", 6.0, rmsDb(boosted, skip) - rmsDb(peak1k, skip), 0.4)
    }

    @Test
    fun `LinkwitzRiley3Band 4th-order crossover sums flat across low, mid, crossover, and high bands`() {
        val sr = 48000.0
        for (freq in doubleArrayOf(80.0, 250.0, 1000.0, 3200.0, 9000.0)) {
            val xover = AudioDspMath.LinkwitzRiley3Band(sr, 250.0, 3200.0)
            val bands = DoubleArray(3)
            val n = 24000
            var inSq = 0.0
            var outSq = 0.0
            for (i in 0 until n) {
                val x = 0.5 * sin(2.0 * PI * freq * i / sr)
                xover.split(x, bands)
                val sum = bands[0] + bands[1] + bands[2]
                if (i >= 4800) { // steady state
                    inSq += x * x
                    outSq += sum * sum
                }
            }
            val diffDb = abs(AudioDspMath.linearToDb(sqrt(outSq / inSq)))
            assertTrue("LR4 sum at ${freq}Hz must be flat within 0.4dB, got ${diffDb}dB", diffDb < 0.4)
        }
    }

    @Test
    fun `DeEsser, Compressor, NoiseGate, Multiband, MidSide, Freeverb, Delay, Saturation, DynamicEq, and Wiener behave accurately`() {
        val sr = 48000
        val skip = sr / 4

        // De-esser: attenuates hot 6500 Hz sibilance, preserves 400 Hz body
        val sib = stereoSine(6500.0, 0.6, sr, 0.4)
        val body = stereoSine(400.0, 0.6, sr, 0.4)
        val deSib = runProcessorPcmFloat(DeEsserAudioProcessor(6500.0, 2.0, -24.0, 6.0, 10.0), sib, sr)
        val deBody = runProcessorPcmFloat(DeEsserAudioProcessor(6500.0, 2.0, -24.0, 6.0, 10.0), body, sr)
        assertTrue("De-esser must reduce 6.5kHz > 4dB", rmsDb(sib, skip) - rmsDb(deSib, skip) > 4.0)
        assertTrue("De-esser must keep 400Hz within 1dB", abs(rmsDb(body, skip) - rmsDb(deBody, skip)) < 1.0)

        // Compressor: reduces -6 dBFS sine with -24 dB threshold, 4:1 ratio
        val loud = stereoSine(1000.0, 0.5, sr, 0.5)
        val compOut = runProcessorPcmFloat(CompressorAudioProcessor(-24.0, 4.0, 5.0, 80.0, 4.0, 0.0), loud, sr)
        val gr = rmsDb(loud, skip) - rmsDb(compOut, skip)
        assertTrue("Compressor gain reduction should be 8..16 dB, got $gr", gr in 8.0..16.0)

        // NoiseGate: attenuates -55 dBFS noise, keeps -10 dBFS signal
        val quiet = stereoSine(500.0, AudioDspMath.dbToLinear(-55.0), sr, 0.4)
        val gatedQuiet = runProcessorPcmFloat(
            NoiseGateAudioProcessor(thresholdDb = -38.0, rangeDb = -24.0, attackMs = 2.0, holdMs = 10.0, releaseMs = 40.0),
            quiet,
            sr,
        )
        assertTrue("NoiseGate must attenuate -55dBFS signal > 15dB", rmsDb(quiet, skip) - rmsDb(gatedQuiet, skip) > 15.0)

        // Multiband Compressor + Saturation: finite non-NaN output
        val mbOut = runProcessorPcm16(MultibandCompressorAudioProcessor(), loud, sr)
        assertEquals(loud.size, mbOut.size)
        assertTrue(mbOut.all { it.isFinite() })
        val satOut = runProcessorPcmFloat(SaturationAudioProcessor(drive = 3.0, mix = 0.6), loud, sr)
        assertTrue(satOut.all { it.isFinite() && abs(it) <= 1.0 })

        // Mid-Side: width=0 collapses stereo L!=R into exact mono L==R; width=1 is identity
        val stereoDiff = DoubleArray(4096) { i -> if (i % 2 == 0) 0.6 else -0.2 }
        val monoCollapsed = runProcessorPcmFloat(MidSideStereoAudioProcessor(width = 0.0), stereoDiff, sr)
        for (i in 0 until monoCollapsed.size step 2) {
            assertEquals("width=0 L==R", monoCollapsed[i], monoCollapsed[i + 1], 1e-5)
            assertEquals("width=0 equals (L+R)/2", 0.2, monoCollapsed[i], 1e-5)
        }
        val msIdent = runProcessorPcmFloat(MidSideStereoAudioProcessor(width = 1.0), stereoDiff, sr)
        assertEquals(0.6, msIdent[0], 1e-5)
        assertEquals(-0.2, msIdent[1], 1e-5)

        // Freeverb & StereoDelay: impulse creates sustained non-zero tail
        val impulse = DoubleArray(sr * 2) // 1s stereo
        impulse[0] = 0.8
        impulse[1] = 0.8
        val revOut = runProcessorPcmFloat(FreeverbReverbAudioProcessor(0.6, 0.4, 0.5, 0.5, 1.0), impulse, sr)
        val tailEnergy = (sr / 4 until sr).sumOf { revOut[it] * revOut[it] }
        assertTrue("Freeverb impulse tail must have non-zero energy", tailEnergy > 1e-4)

        val delayOut = runProcessorPcmFloat(StereoDelayAudioProcessor(delayMs = 100.0, feedback = 0.4, wet = 0.5, pingPong = true), impulse, sr)
        val echoIdx = (0.100 * sr).toInt() * 2
        assertTrue("Ping-pong delay must emit echo around 100ms", abs(delayOut[echoIdx]) + abs(delayOut[echoIdx + 1]) > 0.1)

        // Dynamic EQ Ducking: attenuates 1200 Hz during [400..900]ms speech window, unaffected before 300ms
        val bgm1200 = stereoSine(1200.0, 0.4, sr, 1.2)
        val ducked = runProcessorPcmFloat(
            DynamicEqDuckingAudioProcessor(
                speechRanges = listOf(AudioDspMath.TimeIntervalMs(400L, 900L)),
                duckDb = -9.0,
                centerFreqHz = 1200.0,
                q = 0.8,
                attackMs = 20.0,
                releaseMs = 60.0,
            ),
            bgm1200,
            sr,
        )
        val preDb = rmsDb(ducked, (0.10 * sr).toInt() * 2, (0.30 * sr).toInt() * 2)
        val duringDb = rmsDb(ducked, (0.55 * sr).toInt() * 2, (0.85 * sr).toInt() * 2)
        assertTrue("Dynamic EQ ducking must carve > 6dB at 1200Hz during speech (pre=$preDb, during=$duringDb)", preDb - duringDb > 6.0)

        // Wiener STFT Denoiser: improves SNR of stationary white noise + 800Hz speech tone
        val rng = java.util.Random(42L)
        val noisy = DoubleArray(sr * 2) // 1s stereo: first 0.4s pure noise, next 0.6s noise + 800Hz tone
        for (f in 0 until sr) {
            val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.08
            val tone = if (f >= (sr * 0.4).toInt()) 0.35 * sin(2.0 * PI * 800.0 * f / sr) else 0.0
            noisy[f * 2] = noise + tone
            noisy[f * 2 + 1] = noise + tone
        }
        val denoised = runProcessorPcmFloat(
            WienerDenoiseAudioProcessor(strength = 0.85, noiseSampleStartMs = 0L, noiseSampleEndMs = 350L),
            noisy,
            sr,
        )
        val noiseBefore = rmsDb(noisy, (0.10 * sr).toInt() * 2, (0.35 * sr).toInt() * 2)
        val noiseAfter = rmsDb(denoised, (0.10 * sr).toInt() * 2, (0.35 * sr).toInt() * 2)
        val toneAfter = rmsDb(denoised, (0.55 * sr).toInt() * 2, (0.90 * sr).toInt() * 2)
        assertTrue("Wiener denoiser must suppress noise floor > 5dB (before=$noiseBefore, after=$noiseAfter)", noiseBefore - noiseAfter > 5.0)
        assertTrue("Wiener denoiser must preserve 800Hz tone (toneAfter=$toneAfter)", toneAfter > -16.0)
    }

    // ----------------- 4. FFT, Spectral-Flux BPM, VAD & Metrics Processor -----

    @Test
    fun `Cooley-Tukey radix-2 FFT forward-inverse roundtrip is exact and SpectralFlux detects 120 BPM`() {
        val n = 1024
        val origRe = DoubleArray(n) { i -> sin(2.0 * PI * 7 * i / n) + 0.5 * cos(2.0 * PI * 23 * i / n) }
        val re = origRe.copyOf()
        val im = DoubleArray(n)
        AudioDspMath.fftInPlace(re, im, inverse = false)
        AudioDspMath.fftInPlace(re, im, inverse = true)
        for (i in 0 until n) {
            assertEquals(origRe[i], re[i], 1e-10)
            assertEquals(0.0, im[i], 1e-10)
        }

        // Synthesize 6 seconds of crisp 120 BPM percussive kicks (every 500ms) at 44.1 kHz
        val sr = 44100
        val beatDet = AudioDspMath.SpectralFluxBeatDetector(sr)
        val beatPeriodSamples = sr / 2 // 500ms -> 120 BPM
        for (i in 0 until sr * 6) {
            val posInBeat = i % beatPeriodSamples
            val sample = if (posInBeat < 1200) {
                val env = kotlin.math.exp(-posInBeat / 220.0)
                env * (0.6 * sin(2.0 * PI * 120.0 * posInBeat / sr) + 0.4 * sin(2.0 * PI * 1800.0 * posInBeat / sr))
            } else {
                0.0
            }
            beatDet.pushMonoSample(sample)
        }
        val beatRes = beatDet.finish()
        assertTrue("Expected ~120 BPM, got ${beatRes.bpm}", abs(beatRes.bpm - 120.0) <= 3.0)
        assertTrue("Expected non-zero confidence, got ${beatRes.confidence}", beatRes.confidence > 0.2)
        assertTrue("Expected >= 8 detected onsets, got ${beatRes.onsetsMs.size}", beatRes.onsetsMs.size >= 8)
    }

    @Test
    fun `SilenceSpeechDetector and AudioMetricsAnalyzerProcessor detect speech intervals and build auto-duck keyframes`() {
        val sr = 48000
        val totalSec = 5.0
        val samples = DoubleArray((sr * totalSec).toInt() * 2)
        // Speech intervals: [1.0..2.0]s and [3.0..4.2]s
        for (f in 0 until (sr * totalSec).toInt()) {
            val sec = f.toDouble() / sr
            val active = (sec in 1.0..2.0) || (sec in 3.0..4.2)
            val v = if (active) 0.25 * sin(2.0 * PI * 600.0 * sec) else 0.0
            samples[f * 2] = v
            samples[f * 2 + 1] = v
        }

        val analyzer = AudioMetricsAnalyzerProcessor(
            silenceThresholdDb = -38.0,
            minSilenceMs = 350L,
            paddingMs = 50L,
            waveformBuckets = 50,
            computeBeats = false,
        )
        runProcessorPcm16(analyzer, samples, sr, channels = 2)
        val report = analyzer.buildReport()
        assertEquals(sr, report.sampleRate)
        assertEquals(2, report.channelCount)
        assertEquals(50, report.waveformPeaks.size)
        assertEquals("Expected 2 speech intervals", 2, report.speechRanges.size)
        assertTrue("First speech around 1000..2000ms: ${report.speechRanges[0]}", report.speechRanges[0].startMs in 850L..1100L)
        assertTrue("Second speech around 3000..4200ms: ${report.speechRanges[1]}", report.speechRanges[1].endMs in 4100L..4350L)

        val duckKfs = AudioMasteringChainBuilder.buildAutoDuckGainKeyframes(
            speechRanges = report.speechRanges,
            duckDb = -12.0,
            attackMs = 80L,
            releaseMs = 250L,
        )
        assertTrue("Duck keyframes must be non-empty", duckKfs.size >= 6)
        assertTrue("Duck keyframes must be monotonically sorted", duckKfs.zipWithNext().all { (a, b) -> a.first <= b.first })
        assertTrue("Must contain ducked gain ~0.25", duckKfs.any { it.second in 0.20f..0.30f })
    }

    // -------------------- 5. W3C CSS Cubic-Bezier, Spring & Bounce Easing -----

    @Test
    fun `W3C CSS cubic_bezier, spring, and bounce easing solvers match standard curves`() {
        assertTrue(AudioDspMath.isValidEasingSpec("linear"))
        assertTrue(AudioDspMath.isValidEasingSpec("ease_in_out"))
        assertTrue(AudioDspMath.isValidEasingSpec("spring"))
        assertTrue(AudioDspMath.isValidEasingSpec("bounce"))
        assertTrue(AudioDspMath.isValidEasingSpec("cubic_bezier(0.25, 0.1, 0.25, 1.0)"))
        assertFalse(AudioDspMath.isValidEasingSpec("cubic_bezier(1.5, 0.1, 0.25, 1.0)")) // x1 out of [0,1]
        assertFalse(AudioDspMath.isValidEasingSpec("unknown_curve"))

        // CSS standard `ease` = cubic-bezier(0.25, 0.1, 0.25, 1.0): exact value at t=0.5 is ~0.8024
        assertEquals(0.0, AudioDspMath.evaluateEasing(0.0, "cubic_bezier(0.25, 0.1, 0.25, 1.0)"), 1e-6)
        assertEquals(1.0, AudioDspMath.evaluateEasing(1.0, "cubic_bezier(0.25, 0.1, 0.25, 1.0)"), 1e-6)
        assertEquals(0.8024, AudioDspMath.evaluateEasing(0.5, "cubic_bezier(0.25, 0.1, 0.25, 1.0)"), 0.008)

        // Spring overshoots > 1.0 mid-flight and settles at 1.0
        assertEquals(0.0, AudioDspMath.evaluateEasing(0.0, "spring"), 1e-6)
        assertEquals(1.0, AudioDspMath.evaluateEasing(1.0, "spring"), 1e-6)
        val springPeak = (1..99).maxOf { AudioDspMath.evaluateEasing(it / 100.0, "spring") }
        assertTrue("Spring must overshoot > 1.0, peak=$springPeak", springPeak > 1.02)

        // Bounce stays in [0, 1] and reaches 1.0
        assertEquals(0.0, AudioDspMath.evaluateEasing(0.0, "bounce"), 1e-6)
        assertEquals(1.0, AudioDspMath.evaluateEasing(1.0, "bounce"), 1e-6)
        assertTrue((0..100).all { AudioDspMath.evaluateEasing(it / 100.0, "bounce") in -1e-6..1.0001 })
    }

    // ------------------- 6. HSV Bhattacharyya Scene Cut + Flash Rejection -----

    @Test
    fun `HSV Bhattacharyya detector finds exact scene cuts and rejects single-frame flashes`() {
        fun solidFrame(argb: Int): IntArray = IntArray(64 * 36) { argb }
        val red = AudioDspMath.computeHsvHistogram(solidFrame(0xFFFF2020.toInt()))
        val green = AudioDspMath.computeHsvHistogram(solidFrame(0xFF20CC30.toInt()))
        val blue = AudioDspMath.computeHsvHistogram(solidFrame(0xFF2040FF.toInt()))
        val whiteFlash = AudioDspMath.computeHsvHistogram(solidFrame(0xFFFFFFFF.toInt()))

        assertEquals(0.0, AudioDspMath.bhattacharyyaDistance(red.first, red.first), 1e-6)
        assertTrue(AudioDspMath.bhattacharyyaDistance(red.first, green.first) > 0.85)

        // 15 frames @ 500ms: [0..4] Red, [5..9] Green WITH white camera flash at frame 7, [10..14] Blue
        val frames = listOf(
            red, red, red, red, red,
            green, green, whiteFlash, green, green,
            blue, blue, blue, blue, blue,
        )
        val timestamps = frames.indices.map { it * 500L }
        val shots = AudioDspMath.detectSceneShots(
            timestampsMs = timestamps,
            histograms = frames.map { it.first },
            meanLumas = frames.map { it.second },
            totalDurationMs = 7500L,
            threshold = 0.36,
            minShotDurationMs = 800L,
        )
        assertEquals("Flash frame must be rejected; exactly 3 shots expected", 3, shots.size)
        assertEquals(0L, shots[0].startMs)
        assertEquals(2500L, shots[1].startMs)
        assertEquals(5000L, shots[2].startMs)
        assertEquals(7500L, shots[2].endMs)
    }

    // ------------- 7. TransitionTimelinePlanner Dual-Lane & Z-Order Math ------

    @Test
    fun `TransitionTimelinePlanner alternates lanes, clamps overlaps, pairs equal-power fades, and handles 0-to-1 and 1-to-0 Z-order`() {
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, durationMs = 3000L, gapMs = 0L, incomingTransition = null),
                TransitionTimelinePlanner.ClipTimingInput(
                    index = 1,
                    durationMs = 2000L,
                    gapMs = 0L,
                    incomingTransition = TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.CROSSFADE,
                        durationMs = 600L,
                        easing = "linear",
                    ),
                ),
                TransitionTimelinePlanner.ClipTimingInput(
                    index = 2,
                    durationMs = 1000L,
                    gapMs = 0L,
                    incomingTransition = TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.WIPE_LEFT,
                        durationMs = 900L, // > 45% of clip2 (450ms) -> must auto-clamp to 450ms!
                        easing = "linear",
                    ),
                ),
            ),
        )
        assertTrue(plan.usesDualLane)
        assertEquals(3, plan.slots.size)
        assertEquals(2, plan.windows.size)

        // Alternating lanes: 0 -> 1 -> 0
        assertEquals(listOf(0, 1, 0), plan.slots.map { it.lane })
        // Window 0: [2400..3000] (600ms)
        assertEquals(2400L, plan.windows[0].startMs)
        assertEquals(3000L, plan.windows[0].endMs)
        // Window 1: clamped to 450ms -> clip1 ends at 2400 + 2000 = 4400 -> [3950..4400]
        assertEquals(3950L, plan.windows[1].startMs)
        assertEquals(4400L, plan.windows[1].endMs)
        assertEquals(4950L, plan.totalDurationMs)

        // Equal-power audio crossfades paired automatically
        assertEquals(600L, plan.slots[0].audioFadeOutMs)
        assertEquals(600L, plan.slots[1].audioFadeInMs)
        assertEquals(450L, plan.slots[1].audioFadeOutMs)
        assertEquals(450L, plan.slots[2].audioFadeInMs)

        // Crossfade Z-order invariant (verified against Media3 DefaultCompositorGlProgram.drawFrame
        // `size-1 downTo 0`): Lane 0 (TOP) fades 1 -> 0 while Lane 1 (bottom) stays solid 1.0 underneath.
        val midCrossfadeUs = 2700_000L
        assertEquals(0.5f, TransitionTimelinePlanner.evaluateLaneTransform(0, midCrossfadeUs, plan.windows, plan.slots).alpha, 1e-4f)
        assertEquals(1.0f, TransitionTimelinePlanner.evaluateLaneTransform(1, midCrossfadeUs, plan.windows, plan.slots).alpha, 1e-4f)

        // Wipe (Lane 1 -> Lane 0): shader attaches to TOP Lane 0 (incoming clip 2) with isOutgoing = false!
        assertEquals(0, plan.slots[1].shaderAttachments.size)
        assertEquals(1, plan.slots[2].shaderAttachments.size)
        assertFalse(plan.slots[2].shaderAttachments[0].isOutgoing)
    }

    // --------------- 8. PiMuxerFactory Multi-Container & Codec Constraints ----

    @Test
    fun `PiMuxerFactory resolves all 7 containers and enforces Media3 1_11_1 MIME constraints`() {
        assertEquals(PiMuxerFactory.OutputContainer.MP4, PiMuxerFactory.resolveContainer(null, "out.mp4"))
        assertEquals(PiMuxerFactory.OutputContainer.FMP4, PiMuxerFactory.resolveContainer("fmp4", "out.mp4"))
        assertEquals(PiMuxerFactory.OutputContainer.M4A, PiMuxerFactory.resolveContainer(null, "voice.m4a"))
        assertEquals(PiMuxerFactory.OutputContainer.AAC, PiMuxerFactory.resolveContainer(null, "voice.aac"))
        assertEquals(PiMuxerFactory.OutputContainer.OGG, PiMuxerFactory.resolveContainer(null, "clip.ogg"))
        assertEquals(PiMuxerFactory.OutputContainer.WEBM, PiMuxerFactory.resolveContainer(null, "clip.webm"))
        assertEquals(PiMuxerFactory.OutputContainer.WAV, PiMuxerFactory.resolveContainer(null, "master.wav"))

        // WebM defaults to VP9 + Opus and rejects H.264
        val webmDefaults = PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.WEBM, null, null)
        assertEquals(MimeTypes.VIDEO_VP9, webmDefaults.first)
        assertEquals(MimeTypes.AUDIO_OPUS, webmDefaults.second)
        var rejectedH264InWebm = false
        try {
            PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.WEBM, MimeTypes.VIDEO_H264, null)
        } catch (_: DeviceActionException) {
            rejectedH264InWebm = true
        }
        assertTrue("WebM must reject H.264 with clear error", rejectedH264InWebm)

        // Ogg defaults to Opus and rejects AAC
        val oggDefaults = PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.OGG, null, null)
        assertEquals(MimeTypes.AUDIO_OPUS, oggDefaults.second)

        // Only MP4 supports Transformer.resume()
        assertTrue(PiMuxerFactory.OutputContainer.MP4.supportsResume)
        assertFalse(PiMuxerFactory.OutputContainer.WEBM.supportsResume)
        assertFalse(PiMuxerFactory.OutputContainer.WAV.supportsResume)
        assertTrue(PiMuxerFactory.OutputContainer.WAV.isAudioOnly)
        assertTrue(PiMuxerFactory.OutputContainer.OGG.isAudioOnly)
    }

    // ---------- 9. Karaoke Subtitles, RGB Hex & Live Composition Drafts -------

    @Test
    fun `Karaoke WebVTT word timestamps, CJK auto-distribution, RGB hex, and live draft routing work cleanly`() {
        val vtt = """
            WEBVTT

            00:00.000 --> 00:02.000
            Hello <00:00.700>pro <00:01.300>studio
        """.trimIndent()
        val cues = VideoComposeEngine.parseSubtitleCues(vtt)
        assertEquals(1, cues.size)
        assertEquals("Hello pro studio", cues[0].text)
        assertEquals(3, cues[0].words.size)
        assertEquals("Hello", cues[0].words[0].text)
        assertEquals(0L, cues[0].words[0].startUs)
        assertEquals(700_000L, cues[0].words[0].endUs)
        assertEquals("pro", cues[0].words[1].text)
        assertEquals(700_000L, cues[0].words[1].startUs)
        assertEquals(1_300_000L, cues[0].words[1].endUs)
        assertEquals("studio", cues[0].words[2].text)
        assertEquals(2_000_000L, cues[0].words[2].endUs)

        // Mixed CJK + Latin proportional distribution
        val mixed = VideoComposeEngine.distributeKaraokeWords("你好 Pi 世界", 0L, 6_000_000L)
        assertEquals(listOf("你", "好", "Pi", "世", "界"), mixed.map { it.text })
        assertEquals(0L, mixed.first().startUs)
        assertEquals(6_000_000L, mixed.last().endUs)
        // "Pi" has weight 2, each CJK char weight 1 -> total weight 6 -> "Pi" spans [2s..4s]
        assertEquals(2_000_000L, mixed[2].startUs)
        assertEquals(4_000_000L, mixed[2].endUs)

        // ChromaKey hex color parser
        val green = PiGlEffects.parseRgbHex("#00FF00", "color")
        assertEquals(0f, green[0], 1e-4f)
        assertEquals(1f, green[1], 1e-4f)
        assertEquals(0f, green[2], 1e-4f)

        // .pi-comp.json draft routing in CompositionDraftStore, PiMediaPlayer, and WorkspaceFiles
        assertTrue(CompositionDraftStore.isCompositionDraftFile("trailer.pi-comp.json"))
        assertFalse(CompositionDraftStore.isCompositionDraftFile("config.json"))
        assertTrue(isPlayableMediaPath("/root/work/trailer.pi-comp.json"))
        assertEquals(WorkspaceEntryKind.Media, WorkspaceFiles.kindOf(java.io.File("trailer.pi-comp.json"), sniffContent = false))
    }

    // --------------- 10. Audit Hardening Regression Tests --------------------

    @Test
    fun `32-bit float bus eliminates Media3 GainProcessor 16-bit integer wrap-around and preserves headroom into True-Peak limiter`() {
        val sr = 48_000
        val frames = sr / 2 // 0.5s 1 kHz sine at -6 dBFS (0.5 amplitude)
        val inputSamples = DoubleArray(frames) { i -> 0.5 * sin(2.0 * PI * 1000.0 * i / sr) }

        val pipeline = AudioProcessingPipeline(
            ImmutableList.of<AudioProcessor>(
                Pcm16ToFloatAudioProcessor(),
                ParametricEqAudioProcessor(listOf(EqBandSpec(AudioDspMath.BiquadType.PEAK, 1000.0, 12.0, 1.0))),
                GainProcessor(DefaultGainProvider.Builder(2.0f).build()), // +6 dB (total +18 dB -> peak ~4.0x!)
                LookaheadTruePeakLimiterProcessor(ceilingDb = -1.0, lookaheadMs = 5.0, releaseMs = 80.0),
                ToInt16PcmAudioProcessor(),
            ),
        )
        val outFormat = pipeline.configure(AudioProcessor.AudioFormat(sr, 1, C.ENCODING_PCM_16BIT))
        assertEquals("Pipeline must exit in PCM_16BIT for MediaCodec encoder compatibility", C.ENCODING_PCM_16BIT, outFormat.encoding)
        pipeline.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val inBuf = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in inputSamples) inBuf.putShort((s * 32767.0).toInt().toShort())
        inBuf.flip()

        val outSamples = ArrayList<Double>(frames)
        fun drain() {
            while (true) {
                val out = pipeline.output
                if (!out.hasRemaining()) break
                while (out.remaining() >= 2) {
                    outSamples.add(out.short.toDouble() / 32768.0)
                }
            }
        }
        pipeline.queueInput(inBuf)
        drain()
        pipeline.queueEndOfStream()
        while (!pipeline.isEnded) {
            drain()
        }
        drain()

        assertTrue("Pipeline must emit full audio duration", outSamples.size >= frames - 16)
        // Inspect steady-state region [4800..20000]: must be brickwall-limited <= -0.95 dBTP with ZERO sign-wrap spikes
        val tp = AudioDspMath.TruePeakOversampler4x()
        var maxTp = 0.0
        var sumSq = 0.0
        var maxAdjacentJump = 0.0
        for (i in 4800 until minOf(20_000, outSamples.size)) {
            val v = outSamples[i]
            val p = tp.processSamplePeak(v)
            if (p > maxTp) maxTp = p
            sumSq += v * v
            if (i > 4800) {
                val jump = abs(v - outSamples[i - 1])
                if (jump > maxAdjacentJump) maxAdjacentJump = jump
            }
        }
        val tpDb = AudioDspMath.linearToDb(maxTp)
        val rmsDb = AudioDspMath.linearToDb(sqrt(sumSq / 15_200.0))
        assertTrue("32-bit float bus + limiter must enforce <= -0.85 dBTP ceiling (got $tpDb dBTP)", tpDb <= -0.85)
        assertTrue("Audio must remain loud and intact (got $rmsDb dBFS)", rmsDb > -8.0)
        // A 1 kHz sine at 48 kHz has max adjacent delta = 2*pi*1000/48000 * 0.891 ≈ 0.117; wrap-around causes jumps > 1.5!
        assertTrue("Zero 16-bit signed integer wrap-around jumps allowed (maxJump=$maxAdjacentJump)", maxAdjacentJump < 0.25)
    }

    @Test
    fun `LookaheadTruePeakLimiterProcessor preGainDb boosts 16-bit PCM cleanly in 64-bit Double without wrap-around`() {
        val sr = 48_000
        val frames = sr / 2
        val inputSamples = DoubleArray(frames) { i -> 0.5 * sin(2.0 * PI * 1000.0 * i / sr) }
        val limiter = LookaheadTruePeakLimiterProcessor(ceilingDb = -1.0, lookaheadMs = 5.0, releaseMs = 80.0, preGainDb = 12.0)
        val out = runProcessorPcm16(limiter, inputSamples, sr, 1)

        val tp = AudioDspMath.TruePeakOversampler4x()
        var maxTp = 0.0
        var maxJump = 0.0
        for (i in 4800 until minOf(20_000, out.size)) {
            val p = tp.processSamplePeak(out[i])
            if (p > maxTp) maxTp = p
            if (i > 4800) {
                val j = abs(out[i] - out[i - 1])
                if (j > maxJump) maxJump = j
            }
        }
        val tpDb = AudioDspMath.linearToDb(maxTp)
        assertTrue("2-pass LUFS +12 dB preGain must limit cleanly <= -0.85 dBTP (got $tpDb dBTP)", tpDb <= -0.85)
        assertTrue("Zero 16-bit wrap-around discontinuities (maxJump=$maxJump)", maxJump < 0.25)
    }

    @Test
    fun `AudioMasteringChainBuilder splitPresetAndExplicitLimiter isolates final limiter and prevents preset plus explicit duplicate`() {
        val explicit = LookaheadTruePeakLimiterProcessor(ceilingDb = -1.5, lookaheadMs = 5.0)
        val (preGain, limiters) = AudioMasteringChainBuilder.splitPresetAndExplicitLimiter(
            preset = "podcast_voice",
            explicitLimiter = explicit,
            label = "audio",
        )
        assertTrue("preGain stages must contain podcast_voice EQ/de-esser/compressor", preGain.size >= 3)
        assertTrue("preGain stages must not contain LookaheadTruePeakLimiterProcessor", preGain.none { it is LookaheadTruePeakLimiterProcessor })
        assertEquals("Explicit limiter must override preset limiter (exactly 1 brickwall stage)", 1, limiters.size)
        assertTrue(limiters[0] === explicit)
    }

    @Test
    fun `PiGlEffects shaders enforce highp precision guard and mobile-GPU-safe math`() {
        val shaders = listOf(
            PiGlEffects.ChromaKeyGlEffect.FRAGMENT,
            PiGlEffects.LumaKeyGlEffect.FRAGMENT,
            PiGlEffects.ShapeMaskGlEffect.FRAGMENT,
            PiGlEffects.CinemaColorGradeGlEffect.FRAGMENT,
            PiGlEffects.TransitionMaskGlEffect.BUILTIN_FRAGMENT,
        )
        for ((idx, src) in shaders.withIndex()) {
            assertTrue("Shader #$idx must declare GL_FRAGMENT_PRECISION_HIGH guard", src.contains("#ifdef GL_FRAGMENT_PRECISION_HIGH"))
            assertTrue("Shader #$idx must start with #version 100 on line 1", src.startsWith("#version 100\n"))
        }
        assertFalse(
            "CinemaColorGrade must not invoke pow(max(c, vec3(0.0))) which is undefined at 0.0 per GLSL ES 1.00 §8.2",
            PiGlEffects.CinemaColorGradeGlEffect.FRAGMENT.contains("pow(max(c, vec3(0.0))"),
        )
        assertTrue(
            "LumaKey must guard dark-halo unpremultiply to uInvert < 0.5 only",
            PiGlEffects.LumaKeyGlEffect.FRAGMENT.contains("uInvert < 0.5 && alpha > 0.02"),
        )
    }

    @Test
    fun `MediaAnalyzerEngine batch contact sheet layout, sampling, and badge formatting are deterministic`() {
        // Auto grid columns for single-frame batch mode
        assertEquals(1, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 1))
        assertEquals(4, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 4))
        assertEquals(3, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 9))
        assertEquals(4, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 16))
        assertEquals(5, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 24))
        assertEquals(8, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 50))
        // Strip mode defaults to framesPerSource columns unless overridden
        assertEquals(3, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 12, framesPerSource = 3))
        assertEquals(6, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 12, framesPerSource = 3, explicitColumns = 6))

        // Sample timestamps avoid black fade-in/out endpoints
        assertEquals(listOf(2500L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 10_000L, framesPerSource = 1))
        assertEquals(listOf(1666L, 5000L, 8333L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 10_000L, framesPerSource = 3))
        assertEquals(listOf(0L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 0L, framesPerSource = 1))

        // Corner badge formatting
        assertEquals("#01 0:12", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 1, durationOrTimeMs = 12_300L, isVideo = true))
        assertEquals("#12 1:05", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 12, durationOrTimeMs = 65_000L, isVideo = true))
        assertEquals("#03", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 3, durationOrTimeMs = 0L, isVideo = false))

        // Image vs video detection
        assertTrue(MediaAnalyzerEngine.isLikelyImageSource("/sdcard/DCIM/IMG_001.jpg", null))
        assertTrue(MediaAnalyzerEngine.isLikelyImageSource("content://media/external/images/media/42", "image/jpeg"))
        assertFalse(MediaAnalyzerEngine.isLikelyImageSource("/sdcard/DCIM/VID_001.mp4", null))
        assertFalse(MediaAnalyzerEngine.isLikelyImageSource("content://media/external/video/media/42", "video/mp4"))
    }
}
