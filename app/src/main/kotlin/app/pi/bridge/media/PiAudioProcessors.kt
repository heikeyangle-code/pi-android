package app.pi.bridge.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FileOutputStreamSeekableMuxerOutput
import androidx.media3.muxer.WavMuxer
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Official Media3 `BaseAudioProcessor` implementations powered by international-standard DSP math
 * from [AudioDspMath]:
 *  - [AudioMetricsAnalyzerProcessor]: BS.1770-5 LUFS, LRA, 4× True-Peak, VAD silence/speech, waveform, FFT BPM/beats
 *  - [Pcm16ToFloatAudioProcessor]: promotes 16-bit PCM into 32-bit IEEE float (+24 dB internal headroom)
 *  - [WavSinkAudioProcessor]: writes mixed PCM directly into official `androidx.media3.muxer.WavMuxer`
 *  - [ParametricEqAudioProcessor]: multi-band RBJ Audio EQ Cookbook biquads (HPF/LPF/Shelf/Peak/Notch/Bandpass)
 *  - [DeEsserAudioProcessor]: sidechain sibilance detector (5–9 kHz) + dynamic high-band attenuation
 *  - [CompressorAudioProcessor]: soft-knee RMS/peak dynamics compressor with makeup gain
 *  - [NoiseGateAudioProcessor]: smooth hysteresis downward expander / noise gate
 *  - [MultibandCompressorAudioProcessor]: 3-band Linkwitz-Riley LR4 crossover + per-band dynamics
 *  - [LookaheadTruePeakLimiterProcessor]: 5ms look-ahead + 4× oversampled BS.1770-5 True-Peak brickwall limiter
 *  - [WienerDenoiseAudioProcessor]: 50%-overlap Hann STFT Ephraim-Malah / Wiener stationary noise reducer
 *  - [DynamicEqDuckingAudioProcessor]: pro film-mix vocal-presence (300Hz–3kHz) dynamic EQ sidechain ducking
 *  - [MidSideStereoAudioProcessor]: Mid/Side stereo width & center-pocket sculpting
 *  - [FreeverbReverbAudioProcessor]: Jezar's classic Freeverb stereo algorithmic reverb
 *  - [StereoDelayAudioProcessor]: standard & ping-pong stereo delay
 *  - [SaturationAudioProcessor]: warm soft-clip tube/tape harmonic saturation
 */
@OptIn(UnstableApi::class)
class Pcm16ToFloatAudioProcessor : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> AudioFormat(
                inputAudioFormat.sampleRate,
                inputAudioFormat.channelCount,
                C.ENCODING_PCM_FLOAT,
            )
            C.ENCODING_PCM_FLOAT -> AudioFormat.NOT_SET
            else -> throw UnhandledAudioFormatException(inputAudioFormat)
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val samples = remaining / 2
        if (samples <= 0) return
        val out = replaceOutputBuffer(samples * 4)
        for (i in 0 until samples) {
            out.putFloat(inputBuffer.short.toFloat() / 32768.0f)
        }
        out.flip()
    }
}

@OptIn(UnstableApi::class)
abstract class BasePcmAudioProcessor : BaseAudioProcessor() {

    protected var sampleRateHz: Int = 48_000
    protected var channels: Int = 2
    protected var isFloatPcm: Boolean = false
    protected var processedFrames: Long = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRateHz = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        isFloatPcm = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        onPcmConfigured(sampleRateHz, channels)
        return inputAudioFormat
    }

    protected open fun onPcmConfigured(sampleRate: Int, channelCount: Int) = Unit

    override fun onFlush(streamMetadata: StreamMetadata) {
        val offsetUs = streamMetadata.positionOffsetUs
        if (offsetUs != C.TIME_UNSET && offsetUs >= 0L) {
            processedFrames = (offsetUs * sampleRateHz.toLong()) / 1_000_000L
        }
        onPcmFlush()
    }

    protected open fun onPcmFlush() = Unit

    override fun onReset() {
        processedFrames = 0L
        onPcmReset()
    }

    protected open fun onPcmReset() = Unit

    protected fun readNormalizedSample(buf: ByteBuffer): Double =
        if (isFloatPcm) {
            val f = buf.float.toDouble()
            if (f.isNaN() || f.isInfinite()) 0.0 else f.coerceIn(-16.0, 16.0)
        } else {
            buf.short.toDouble() / 32768.0
        }

    protected fun writeNormalizedSample(buf: ByteBuffer, sample: Double) {
        val safe = if (sample.isNaN() || sample.isInfinite()) 0.0 else sample
        if (isFloatPcm) {
            // Preserve +24 dB floating-point headroom across internal mastering stages;
            // final limiting and Media3 ToInt16PcmAudioProcessor clamp cleanly at bus exit.
            buf.putFloat(safe.toFloat().coerceIn(-16.0f, 16.0f))
        } else {
            val scaled = (safe * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(scaled.toShort())
        }
    }

    protected fun bytesPerSample(): Int = if (isFloatPcm) 4 else 2
}

// ------------------------------------------------ Audio Metrics Analyzer ----

data class AudioAnalysisReport(
    val sampleRate: Int,
    val channelCount: Int,
    val durationMs: Long,
    val integratedLufs: Double,
    val maxMomentaryLufs: Double,
    val maxShortTermLufs: Double,
    val loudnessRangeLu: Double,
    val truePeakDbtp: Double,
    val samplePeakDbfs: Double,
    val rmsDbfs: Double,
    val bpm: Double,
    val bpmConfidence: Double,
    val beatsMs: List<Long>,
    val onsetsMs: List<Long>,
    val silenceRanges: List<AudioDspMath.TimeIntervalMs>,
    val speechRanges: List<AudioDspMath.TimeIntervalMs>,
    val waveformPeaks: List<Float>,
    val activeRanges: List<AudioDspMath.TimeIntervalMs> = speechRanges,
    val speechRatio: Double = 0.0,
    val isLikelyMusic: Boolean = false,
    val timelineCurve: List<DoubleArray> = emptyList(),
    val audioAnomalies: List<JSONObject> = emptyList(),
) {
    fun toJson(
        summary: Boolean = false,
        maxBeats: Int? = null,
        maxOnsets: Int? = null,
        includeBeats: Boolean = !summary,
        includeOnsets: Boolean = !summary,
        includeWaveform: Boolean = !summary,
        includeTimeline: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("sampleRate", sampleRate)
        put("channelCount", channelCount)
        put("durationMs", durationMs)
        put("integratedLufs", round2(integratedLufs))
        put("maxMomentaryLufs", round2(maxMomentaryLufs))
        put("maxShortTermLufs", round2(maxShortTermLufs))
        put("loudnessRangeLu", round2(loudnessRangeLu))
        put("truePeakDbtp", round2(truePeakDbtp))
        put("samplePeakDbfs", round2(samplePeakDbfs))
        put("rmsDbfs", round2(rmsDbfs))
        put("bpm", bpm)
        put("bpmConfidence", bpmConfidence)
        put("beatCount", beatsMs.size)
        put("onsetCount", onsetsMs.size)
        put("speechRatio", speechRatio)
        put("isLikelyMusic", isLikelyMusic)

        if (summary) {
            put("summary", true)
            if (beatsMs.isNotEmpty()) {
                put("firstBeatsMs", JSONArray().apply { beatsMs.take(16).forEach { put(it) } })
            }
        }
        if (includeBeats) {
            val cappedBeats = maxBeats?.coerceAtLeast(0)?.let { beatsMs.take(it) } ?: beatsMs
            put("beatsMs", JSONArray().apply { cappedBeats.forEach { put(it) } })
            if (cappedBeats.size < beatsMs.size) put("beatsTruncated", true)
        }
        if (includeOnsets) {
            val cappedOnsets = maxOnsets?.coerceAtLeast(0)?.let { onsetsMs.take(it) } ?: onsetsMs
            put("onsetsMs", JSONArray().apply { cappedOnsets.forEach { put(it) } })
            if (cappedOnsets.size < onsetsMs.size) put("onsetsTruncated", true)
        }

        val maxRangeEntries = if (summary) 40 else Int.MAX_VALUE
        put(
            "silenceRanges",
            JSONArray().apply {
                silenceRanges.take(maxRangeEntries).forEach { r ->
                    put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                }
            },
        )
        put(
            "speechRanges",
            JSONArray().apply {
                speechRanges.take(maxRangeEntries).forEach { r ->
                    put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                }
            },
        )
        if (activeRanges != speechRanges) {
            put(
                "activeRanges",
                JSONArray().apply {
                    activeRanges.take(maxRangeEntries).forEach { r ->
                        put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                    }
                },
            )
        }
        if (includeWaveform) {
            put("waveform", JSONArray().apply { waveformPeaks.forEach { put(it.toDouble()) } })
        }
        if (includeTimeline && timelineCurve.isNotEmpty()) {
            put("curveColumns", JSONArray(listOf("tMs", "shortTermLufs", "peakDbfs", "clippingPct", "dcOffset")))
            val curveArr = JSONArray()
            for (row in timelineCurve) {
                val r = JSONArray()
                r.put(row[0].toLong())
                r.put(round2(row[1]))
                r.put(round2(row[2]))
                r.put(round2(row[3]))
                r.put((row[4] * 10000.0).roundToInt() / 10000.0)
                curveArr.put(r)
            }
            put("curve", curveArr)
            val anomArr = JSONArray()
            for (a in audioAnomalies) anomArr.put(a)
            put("anomalies", anomArr)
        }
    }

    private fun round2(v: Double): Double =
        if (v.isNaN() || v.isInfinite()) AudioDspMath.MIN_DB else (v * 100.0).roundToInt() / 100.0
}

/**
 * Pass-through Media3 [BaseAudioProcessor] that computes BS.1770-4 LUFS, LRA, 4× True-Peak,
 * silence/speech intervals, peak waveform, and FFT Spectral Flux BPM/beats in one streaming pass.
 */
@OptIn(UnstableApi::class)
class AudioMetricsAnalyzerProcessor(
    private val silenceThresholdDb: Double = -38.0,
    private val minSilenceMs: Long = 350L,
    private val paddingMs: Long = 60L,
    private val waveformBuckets: Int = 96,
    private val computeBeats: Boolean = true,
    private val speechDetectionMode: String = "auto",
) : BasePcmAudioProcessor() {

    private var loudnessMeter: AudioDspMath.ItuBs1770LoudnessMeter? = null
    private var truePeaks: Array<AudioDspMath.TruePeakOversampler4x> = emptyArray()
    private var silenceDetector: AudioDspMath.SilenceSpeechDetector? = null
    private var beatDetector: AudioDspMath.SpectralFluxBeatDetector? = null
    private var frameScratch = DoubleArray(2)

    private var totalFrames = 0L
    private var maxSamplePeak = 0.0
    private var maxTruePeak = 0.0
    private var totalSumSq = 0.0
    private var totalSamples = 0L
    private var hopSizeFrames = 4800
    private var curHopFrames = 0
    private var curHopPeak = 0.0
    private var curHopClipped = 0
    private var curHopSamples = 0
    private var curHopSumSq = 0.0
    private var curHopDcSum = 0.0
    private val hopTimelineRows = ArrayList<DoubleArray>(256)

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        loudnessMeter = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate, channelCount)
        truePeaks = Array(channelCount) { AudioDspMath.TruePeakOversampler4x() }
        silenceDetector = AudioDspMath.SilenceSpeechDetector(
            sampleRate = sampleRate,
            thresholdDb = silenceThresholdDb,
            minSilenceMs = minSilenceMs,
            paddingMs = paddingMs,
            waveformBuckets = waveformBuckets,
            speechDetectionMode = speechDetectionMode,
        )
        beatDetector = if (computeBeats) AudioDspMath.SpectralFluxBeatDetector(sampleRate) else null
        frameScratch = DoubleArray(channelCount)
        hopSizeFrames = (sampleRate / 10).coerceAtLeast(1)
        curHopFrames = 0
        curHopPeak = 0.0
        curHopClipped = 0
        curHopSamples = 0
        curHopSumSq = 0.0
        curHopDcSum = 0.0
        hopTimelineRows.clear()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val lMeter = loudnessMeter
        val sDet = silenceDetector
        val bDet = beatDetector

        for (f in 0 until frames) {
            var monoSum = 0.0
            for (ch in 0 until channels) {
                val s = readNormalizedSample(inputBuffer)
                writeNormalizedSample(out, s)
                frameScratch[ch] = s
                val a = abs(s)
                if (a > maxSamplePeak) maxSamplePeak = a
                val tp = truePeaks[ch].processSamplePeak(s)
                if (tp > maxTruePeak) maxTruePeak = tp
                val sq = s * s
                totalSumSq += sq
                totalSamples++
                curHopSumSq += sq
                curHopDcSum += s
                if (a > curHopPeak) curHopPeak = a
                if (a >= 0.999) curHopClipped++
                curHopSamples++
                monoSum += s
            }
            val mono = monoSum / channels.toDouble()
            lMeter?.pushFrame(frameScratch)
            sDet?.pushMonoSample(mono)
            bDet?.pushMonoSample(mono)
            totalFrames++
            curHopFrames++
            if (curHopFrames >= hopSizeFrames) {
                flushTimelineHop()
            }
        }
        processedFrames += frames
        out.flip()
    }

    private fun flushTimelineHop() {
        if (curHopFrames <= 0 || curHopSamples <= 0) return
        val tMs = if (sampleRateHz > 0) ((totalFrames - curHopFrames).coerceAtLeast(0L) * 1000.0) / sampleRateHz.toDouble() else 0.0
        val meanSq = curHopSumSq / curHopSamples.toDouble()
        val rmsDb = if (meanSq > 1e-12) 10.0 * kotlin.math.log10(meanSq) else AudioDspMath.MIN_DB
        val peakDb = if (curHopPeak > 1e-12) 20.0 * kotlin.math.log10(curHopPeak) else AudioDspMath.MIN_DB
        val clipPct = (curHopClipped * 100.0) / curHopSamples.toDouble()
        val dcOffset = curHopDcSum / curHopSamples.toDouble()
        if (hopTimelineRows.size < 36_000) {
            hopTimelineRows.add(doubleArrayOf(tMs, rmsDb, peakDb, clipPct, dcOffset, meanSq))
        }
        curHopFrames = 0
        curHopPeak = 0.0
        curHopClipped = 0
        curHopSamples = 0
        curHopSumSq = 0.0
        curHopDcSum = 0.0
    }

    override fun onPcmFlush() {
        // Media3 Transformer / AudioProcessingPipeline invokes flush() at stream start AND at
        // EOS/teardown before Listener.onCompleted() reads buildReport(). Lazily initialize
        // meters once without ever wiping already-accumulated PCM statistics.
        if (loudnessMeter == null && sampleRateHz > 0 && channels > 0) {
            loudnessMeter = AudioDspMath.ItuBs1770LoudnessMeter(sampleRateHz, channels)
            truePeaks = Array(channels) { AudioDspMath.TruePeakOversampler4x() }
            silenceDetector = AudioDspMath.SilenceSpeechDetector(
                sampleRate = sampleRateHz,
                thresholdDb = silenceThresholdDb,
                minSilenceMs = minSilenceMs,
                paddingMs = paddingMs,
                waveformBuckets = waveformBuckets,
                speechDetectionMode = speechDetectionMode,
            )
            beatDetector = if (computeBeats) AudioDspMath.SpectralFluxBeatDetector(sampleRateHz) else null
        }
    }

    override fun onPcmReset() {
        // Keep accumulated report intact across AudioGraph.release() -> pipeline.reset() so
        // callers reading buildReport() after Transformer.onCompleted() always get full metrics.
    }

    fun buildReport(): AudioAnalysisReport {
        if (curHopFrames >= hopSizeFrames / 2) flushTimelineHop()
        val durMs = if (sampleRateHz > 0) (totalFrames * 1000L) / sampleRateHz.toLong() else 0L
        val loudness = loudnessMeter?.finish()
            ?: AudioDspMath.LoudnessResult(AudioDspMath.MIN_DB, AudioDspMath.MIN_DB, AudioDspMath.MIN_DB, 0.0)
        val vad = silenceDetector?.finish(durMs)
            ?: AudioDspMath.SilenceSpeechResult(emptyList(), emptyList(), emptyList())
        val beats = beatDetector?.finish()
            ?: AudioDspMath.BeatAnalysisResult(0.0, 0.0, emptyList(), emptyList())
        val rms = if (totalSamples > 0L) sqrt(totalSumSq / totalSamples.toDouble()) else 0.0

        val energyOnly = speechDetectionMode.trim().lowercase() == "energy"
        val beatConfirmsContinuousMusic = !energyOnly &&
            computeBeats &&
            durMs >= 8_000L &&
            beats.confidence >= 0.35 &&
            vad.activeDurationRatio >= 0.85 &&
            vad.avgVoiceBandRatio < 0.78 &&
            vad.avgDipFraction < 0.16
        val finalSpeechRanges = if (beatConfirmsContinuousMusic) emptyList() else vad.speechRanges
        val finalSpeechRatio = if (beatConfirmsContinuousMusic) 0.0 else vad.speechRatio
        val finalLikelyMusic = vad.isLikelyMusic || beatConfirmsContinuousMusic

        return AudioAnalysisReport(
            sampleRate = sampleRateHz,
            channelCount = channels,
            durationMs = durMs,
            integratedLufs = loudness.integratedLufs,
            maxMomentaryLufs = loudness.maxMomentaryLufs,
            maxShortTermLufs = loudness.maxShortTermLufs,
            loudnessRangeLu = loudness.loudnessRangeLu,
            truePeakDbtp = AudioDspMath.linearToDb(maxTruePeak),
            samplePeakDbfs = AudioDspMath.linearToDb(maxSamplePeak),
            rmsDbfs = AudioDspMath.linearToDb(rms),
            bpm = beats.bpm,
            bpmConfidence = beats.confidence,
            beatsMs = beats.beatsMs,
            onsetsMs = beats.onsetsMs,
            silenceRanges = vad.silenceRanges,
            speechRanges = finalSpeechRanges,
            waveformPeaks = vad.waveformPeaks,
            activeRanges = vad.activeRanges,
            speechRatio = finalSpeechRatio,
            isLikelyMusic = finalLikelyMusic,
            timelineCurve = buildAudioTimelineCurve(),
            audioAnomalies = detectAudioAnomalies(),
        )
    }

    private fun buildAudioTimelineCurve(): List<DoubleArray> {
        if (hopTimelineRows.isEmpty()) return emptyList()
        val winSize = minOf(30, hopTimelineRows.size)
        val out = ArrayList<DoubleArray>(hopTimelineRows.size)
        var runningPower = 0.0
        for (i in hopTimelineRows.indices) {
            runningPower += hopTimelineRows[i][5]
            if (i >= winSize) runningPower -= hopTimelineRows[i - winSize][5]
            val count = minOf(i + 1, winSize)
            val avgPow = (runningPower / count.toDouble()).coerceAtLeast(0.0)
            val shortTermLufs = if (avgPow > 1e-12) (-0.691 + 10.0 * kotlin.math.log10(avgPow)).coerceAtLeast(AudioDspMath.MIN_DB) else AudioDspMath.MIN_DB
            val row = hopTimelineRows[i]
            out.add(doubleArrayOf(row[0], shortTermLufs, row[2], row[3], row[4]))
        }
        return out
    }

    private fun detectAudioAnomalies(): List<JSONObject> {
        val curve = buildAudioTimelineCurve()
        if (curve.isEmpty()) return emptyList()
        val anomalies = ArrayList<JSONObject>()
        for (i in curve.indices) {
            val row = curve[i]
            val tMs = row[0].toLong()
            val lufs = row[1]
            val peakDb = row[2]
            val clipPct = row[3]
            val dc = row[4]
            if (clipPct >= 0.1 || peakDb >= -0.05) {
                if (anomalies.isEmpty() || anomalies.last().optString("type") != "clipping" || (tMs - anomalies.last().optLong("tMs", 0L)) >= 500L) {
                    anomalies.add(JSONObject().apply {
                        put("tMs", tMs)
                        put("type", "clipping")
                        put("value", (clipPct * 100.0).roundToInt() / 100.0)
                        put("peakDbfs", (peakDb * 100.0).roundToInt() / 100.0)
                    })
                }
            }
            if (abs(dc) >= 0.01) {
                if (anomalies.isEmpty() || anomalies.last().optString("type") != "dc_offset" || (tMs - anomalies.last().optLong("tMs", 0L)) >= 1000L) {
                    anomalies.add(JSONObject().apply {
                        put("tMs", tMs)
                        put("type", "dc_offset")
                        put("value", (dc * 10000.0).roundToInt() / 10000.0)
                    })
                }
            }
            if (i >= 10 && i % 5 == 0) {
                val baseLufs = curve[i - 10][1]
                if (baseLufs > -55.0 && lufs > -55.0 && abs(lufs - baseLufs) >= 6.0) {
                    if (anomalies.isEmpty() || anomalies.last().optString("type") != "loudness_jump" || (tMs - anomalies.last().optLong("tMs", 0L)) >= 1000L) {
                        anomalies.add(JSONObject().apply {
                            put("tMs", tMs)
                            put("type", "loudness_jump")
                            put("deltaDb", ((lufs - baseLufs) * 100.0).roundToInt() / 100.0)
                            put("value", (lufs * 100.0).roundToInt() / 100.0)
                        })
                    }
                }
            }
            if (anomalies.size >= 64) break
        }
        return anomalies
    }
}

// ------------------------------------------------------ Official WavMuxer Sink ----

/**
 * Terminal Media3 [BaseAudioProcessor] used under `ExperimentalAnalyzerModeFactory` to stream
 * mixed, mastered PCM audio directly into Google's official [WavMuxer].
 */
@OptIn(UnstableApi::class)
class WavSinkAudioProcessor(
    private val outputFile: File,
) : BasePcmAudioProcessor() {

    private var fos: FileOutputStream? = null
    private var muxer: WavMuxer? = null
    private var trackId: Int = -1
    private var totalWrittenFrames: Long = 0L
    private var closed = false
    private var pcmScratch: ByteBuffer = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)

    val durationMs: Long
        get() = if (sampleRateHz > 0) (totalWrittenFrames * 1000L) / sampleRateHz.toLong() else 0L

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        if (muxer != null) return
        outputFile.parentFile?.mkdirs()
        val stream = FileOutputStream(outputFile)
        try {
            val wav = WavMuxer(FileOutputStreamSeekableMuxerOutput(stream))
            val format = Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelCount(channelCount)
                .build()
            trackId = wav.addTrack(format)
            fos = stream
            muxer = wav
            closed = false
        } catch (err: Throwable) {
            runCatching { stream.close() }
            throw err
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val pcm16Bytes = frames * channels * 2
        if (pcmScratch.capacity() < pcm16Bytes) {
            pcmScratch = ByteBuffer.allocate(pcm16Bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        pcmScratch.clear()
        val out = replaceOutputBuffer(frames * frameBytes)

        for (i in 0 until frames * channels) {
            val s = readNormalizedSample(inputBuffer)
            writeNormalizedSample(out, s)
            val pcm16 = (s.coerceIn(-1.0, 1.0) * 32767.0).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            pcmScratch.putShort(pcm16)
        }
        pcmScratch.flip()
        val ptsUs = (totalWrittenFrames * 1_000_000L) / sampleRateHz.coerceAtLeast(1).toLong()
        muxer?.writeSampleData(trackId, pcmScratch, BufferInfo(ptsUs, pcm16Bytes, 0))
        totalWrittenFrames += frames
        processedFrames += frames
        out.flip()
    }

    override fun onQueueEndOfStream() {
        closeQuietly()
    }

    override fun onPcmReset() {
        closeQuietly()
    }

    fun closeQuietly() {
        if (closed) return
        closed = true
        runCatching { muxer?.close() }
        runCatching { fos?.close() }
        muxer = null
        fos = null
    }
}

// ---------------------------------------------------------- Parametric EQ ----

data class EqBandSpec(
    val type: AudioDspMath.BiquadType,
    val freqHz: Double,
    val gainDb: Double = 0.0,
    val q: Double = 0.7071067811865476,
)

@OptIn(UnstableApi::class)
class ParametricEqAudioProcessor(
    private val bands: List<EqBandSpec>,
) : BasePcmAudioProcessor() {

    private var filters: Array<Array<AudioDspMath.BiquadState>> = emptyArray()

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        val coeffsList = bands.map { b ->
            AudioDspMath.designRbjBiquad(b.type, sampleRate.toDouble(), b.freqHz, b.gainDb, b.q)
        }
        filters = Array(channelCount) {
            Array(coeffsList.size) { idx -> AudioDspMath.BiquadState(coeffsList[idx]) }
        }
    }

    override fun onPcmFlush() {
        for (chFilters in filters) for (f in chFilters) f.reset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        for (f in 0 until frames) {
            for (ch in 0 until channels) {
                var s = readNormalizedSample(inputBuffer)
                val chain = filters[ch]
                for (b in chain.indices) {
                    s = chain[b].process(s)
                }
                writeNormalizedSample(out, s)
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// ---------------------------------------------------------------- De-Esser ----

/**
 * Broadcast vocal De-esser: sidechain bandpass filter isolates sibilant energy (default 6.5 kHz)
 * and dynamically attenuates only the sibilant band, keeping vocal body warm and untouched.
 */
@OptIn(UnstableApi::class)
class DeEsserAudioProcessor(
    private val freqHz: Double = 6500.0,
    private val q: Double = 2.0,
    private val thresholdDb: Double = -24.0,
    private val ratio: Double = 4.0,
    private val maxReductionDb: Double = 9.0,
) : BasePcmAudioProcessor() {

    private var sidechainFilters: Array<AudioDspMath.BiquadState> = emptyArray()
    private var attackCoeff = 0.0
    private var releaseCoeff = 0.0
    private var env = 0.0

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        val bp = AudioDspMath.designRbjBiquad(AudioDspMath.BiquadType.BANDPASS, sampleRate.toDouble(), freqHz, 0.0, q)
        sidechainFilters = Array(channelCount) { AudioDspMath.BiquadState(bp) }
        attackCoeff = exp(-1.0 / (0.0015 * sampleRate))
        releaseCoeff = exp(-1.0 / (0.045 * sampleRate))
        env = 0.0
    }

    override fun onPcmFlush() {
        sidechainFilters.forEach { it.reset() }
        env = 0.0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val samples = DoubleArray(channels)
        val sibilants = DoubleArray(channels)
        val safeRatio = ratio.coerceAtLeast(1.1)
        val maxCut = maxReductionDb.coerceIn(1.0, 24.0)

        for (f in 0 until frames) {
            var detectorPeak = 0.0
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer)
                val sib = sidechainFilters[ch].process(x)
                samples[ch] = x
                sibilants[ch] = sib
                val a = abs(sib)
                if (a > detectorPeak) detectorPeak = a
            }
            env = if (detectorPeak > env) {
                attackCoeff * env + (1.0 - attackCoeff) * detectorPeak
            } else {
                releaseCoeff * env + (1.0 - releaseCoeff) * detectorPeak
            }
            val envDb = AudioDspMath.linearToDb(env)
            val reductionDb = if (envDb > thresholdDb) {
                ((envDb - thresholdDb) * (1.0 - 1.0 / safeRatio)).coerceIn(0.0, maxCut)
            } else {
                0.0
            }
            val sibGain = AudioDspMath.dbToLinear(-reductionDb)
            val subtractFactor = 1.0 - sibGain
            for (ch in 0 until channels) {
                // Split-band attenuation: x - (1 - g) * sibilant = rest + g * sibilant
                writeNormalizedSample(out, samples[ch] - subtractFactor * sibilants[ch])
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// ------------------------------------------------------ Dynamics Compressor ----

/**
 * Soft-knee feed-forward dynamics compressor with linked stereo detection and makeup gain.
 */
@OptIn(UnstableApi::class)
class CompressorAudioProcessor(
    private val thresholdDb: Double = -18.0,
    private val ratio: Double = 3.5,
    private val attackMs: Double = 10.0,
    private val releaseMs: Double = 120.0,
    private val kneeDb: Double = 6.0,
    private val makeupGainDb: Double = 0.0,
) : BasePcmAudioProcessor() {

    private var attackCoeff = 0.0
    private var releaseCoeff = 0.0
    private var envDb = AudioDspMath.MIN_DB
    private val makeupLinear = AudioDspMath.dbToLinear(makeupGainDb)

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        attackCoeff = exp(-1.0 / ((attackMs.coerceIn(0.5, 200.0) / 1000.0) * sampleRate))
        releaseCoeff = exp(-1.0 / ((releaseMs.coerceIn(10.0, 2000.0) / 1000.0) * sampleRate))
        envDb = AudioDspMath.MIN_DB
    }

    override fun onPcmFlush() {
        envDb = AudioDspMath.MIN_DB
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val frame = DoubleArray(channels)
        val safeRatio = ratio.coerceIn(1.0, 20.0)
        val halfKnee = kneeDb.coerceIn(0.0, 24.0) * 0.5

        for (f in 0 until frames) {
            var peak = 0.0
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer)
                frame[ch] = x
                val a = abs(x)
                if (a > peak) peak = a
            }
            val inDb = AudioDspMath.linearToDb(peak)
            envDb = if (inDb > envDb) {
                attackCoeff * envDb + (1.0 - attackCoeff) * inDb
            } else {
                releaseCoeff * envDb + (1.0 - releaseCoeff) * inDb
            }
            val overshoot = envDb - thresholdDb
            val reductionDb = when {
                halfKnee > 0.0 && overshoot > -halfKnee && overshoot < halfKnee -> {
                    val x = overshoot + halfKnee
                    ((1.0 - 1.0 / safeRatio) * x * x) / (4.0 * halfKnee)
                }
                overshoot > 0.0 -> overshoot * (1.0 - 1.0 / safeRatio)
                else -> 0.0
            }
            val g = AudioDspMath.dbToLinear(-reductionDb) * makeupLinear
            for (ch in 0 until channels) {
                writeNormalizedSample(out, frame[ch] * g)
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// ----------------------------------------- Noise Gate / Downward Expander ----

/**
 * Smooth dual-threshold hysteresis Noise Gate / Downward Expander.
 * Reduces room/fan noise floor gently by [rangeDb] during pauses without abrupt digital silence.
 */
@OptIn(UnstableApi::class)
class NoiseGateAudioProcessor(
    private val thresholdDb: Double = -42.0,
    private val hysteresisDb: Double = 4.0,
    private val rangeDb: Double = -18.0,
    private val attackMs: Double = 6.0,
    private val holdMs: Double = 60.0,
    private val releaseMs: Double = 180.0,
) : BasePcmAudioProcessor() {

    private var attackCoeff = 0.0
    private var releaseCoeff = 0.0
    private var holdFrames = 0
    private var holdCounter = 0
    private var gateOpen = false
    private var currentGain = 1.0
    private val floorGain = AudioDspMath.dbToLinear(rangeDb.coerceIn(-60.0, 0.0))

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        attackCoeff = exp(-1.0 / ((attackMs.coerceIn(0.5, 100.0) / 1000.0) * sampleRate))
        releaseCoeff = exp(-1.0 / ((releaseMs.coerceIn(10.0, 2000.0) / 1000.0) * sampleRate))
        holdFrames = ((holdMs.coerceIn(0.0, 1000.0) / 1000.0) * sampleRate).roundToInt()
        holdCounter = 0
        gateOpen = false
        currentGain = floorGain
    }

    override fun onPcmFlush() {
        holdCounter = 0
        gateOpen = false
        currentGain = floorGain
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val frame = DoubleArray(channels)
        val closeDb = thresholdDb - hysteresisDb.coerceIn(0.0, 12.0)

        for (f in 0 until frames) {
            var peak = 0.0
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer)
                frame[ch] = x
                val a = abs(x)
                if (a > peak) peak = a
            }
            val db = AudioDspMath.linearToDb(peak)
            if (db >= thresholdDb) {
                gateOpen = true
                holdCounter = holdFrames
            } else if (gateOpen) {
                if (db >= closeDb) {
                    holdCounter = holdFrames
                } else if (holdCounter > 0) {
                    holdCounter--
                } else {
                    gateOpen = false
                }
            }
            val targetGain = if (gateOpen) 1.0 else floorGain
            currentGain = if (targetGain > currentGain) {
                attackCoeff * currentGain + (1.0 - attackCoeff) * targetGain
            } else {
                releaseCoeff * currentGain + (1.0 - releaseCoeff) * targetGain
            }
            for (ch in 0 until channels) {
                writeNormalizedSample(out, frame[ch] * currentGain)
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// ----------------------------------------- 3-Band Linkwitz-Riley Multiband ----

data class BandCompressorConfig(
    val thresholdDb: Double = -20.0,
    val ratio: Double = 3.0,
    val attackMs: Double = 12.0,
    val releaseMs: Double = 140.0,
    val makeupGainDb: Double = 0.0,
)

/**
 * 3-band Linkwitz-Riley 4th-order (LR4) multiband compressor for studio-grade podcast/broadcast polish.
 */
@OptIn(UnstableApi::class)
class MultibandCompressorAudioProcessor(
    private val lowCrossHz: Double = 250.0,
    private val highCrossHz: Double = 3200.0,
    private val lowBand: BandCompressorConfig = BandCompressorConfig(-20.0, 3.0, 18.0, 160.0, 1.0),
    private val midBand: BandCompressorConfig = BandCompressorConfig(-18.0, 3.5, 10.0, 120.0, 1.5),
    private val highBand: BandCompressorConfig = BandCompressorConfig(-22.0, 3.0, 6.0, 90.0, 1.0),
) : BasePcmAudioProcessor() {

    private var crossovers: Array<AudioDspMath.LinkwitzRiley3Band> = emptyArray()
    private val bandEnvs = DoubleArray(3) { AudioDspMath.MIN_DB }
    private val attackCoeffs = DoubleArray(3)
    private val releaseCoeffs = DoubleArray(3)
    private val configs = arrayOf(lowBand, midBand, highBand)
    private val makeups = DoubleArray(3) { i -> AudioDspMath.dbToLinear(configs[i].makeupGainDb) }

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        crossovers = Array(channelCount) {
            AudioDspMath.LinkwitzRiley3Band(sampleRate.toDouble(), lowCrossHz, highCrossHz)
        }
        for (b in 0 until 3) {
            attackCoeffs[b] = exp(-1.0 / ((configs[b].attackMs.coerceIn(0.5, 200.0) / 1000.0) * sampleRate))
            releaseCoeffs[b] = exp(-1.0 / ((configs[b].releaseMs.coerceIn(10.0, 2000.0) / 1000.0) * sampleRate))
            bandEnvs[b] = AudioDspMath.MIN_DB
        }
    }

    override fun onPcmFlush() {
        crossovers.forEach { it.reset() }
        bandEnvs.fill(AudioDspMath.MIN_DB)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val perChBands = Array(channels) { DoubleArray(3) }
        val bandPeaks = DoubleArray(3)
        val bandGains = DoubleArray(3)

        for (f in 0 until frames) {
            bandPeaks[0] = 0.0; bandPeaks[1] = 0.0; bandPeaks[2] = 0.0
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer)
                crossovers[ch].split(x, perChBands[ch])
                for (b in 0 until 3) {
                    val a = abs(perChBands[ch][b])
                    if (a > bandPeaks[b]) bandPeaks[b] = a
                }
            }
            for (b in 0 until 3) {
                val db = AudioDspMath.linearToDb(bandPeaks[b])
                val env = if (db > bandEnvs[b]) {
                    attackCoeffs[b] * bandEnvs[b] + (1.0 - attackCoeffs[b]) * db
                } else {
                    releaseCoeffs[b] * bandEnvs[b] + (1.0 - releaseCoeffs[b]) * db
                }
                bandEnvs[b] = env
                val over = env - configs[b].thresholdDb
                val red = if (over > 0.0) over * (1.0 - 1.0 / configs[b].ratio.coerceIn(1.0, 20.0)) else 0.0
                bandGains[b] = AudioDspMath.dbToLinear(-red) * makeups[b]
            }
            for (ch in 0 until channels) {
                val sum = perChBands[ch][0] * bandGains[0] +
                    perChBands[ch][1] * bandGains[1] +
                    perChBands[ch][2] * bandGains[2]
                writeNormalizedSample(out, sum)
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// -------------------------------------- Look-ahead 4× True-Peak Brickwall ----

/**
 * Broadcast-grade Look-ahead Brickwall True-Peak Limiter:
 *  - Optional 64-bit `preGainDb` (used for 2-pass LUFS makeup gain without 16-bit integer wrap-around)
 *  - 5 ms look-ahead circular delay buffer
 *  - ITU-R BS.1770-5 Annex 2 4× oversampled 48-tap polyphase FIR True-Peak detector
 *  - Sliding-window maximum look-ahead gain reduction + smooth release guarantees output strictly
 *    respects [ceilingDb] (e.g. `-1.0 dBTP`) with zero inter-sample clipping or distortion.
 */
@OptIn(UnstableApi::class)
class LookaheadTruePeakLimiterProcessor(
    private val ceilingDb: Double = -1.0,
    private val lookaheadMs: Double = 5.0,
    private val releaseMs: Double = 80.0,
    private val preGainDb: Double = 0.0,
) : BasePcmAudioProcessor() {

    private val ceilingLinear = AudioDspMath.dbToLinear(ceilingDb.coerceIn(-12.0, -0.05))
    private val preGainLinear = AudioDspMath.dbToLinear(preGainDb.coerceIn(-36.0, 36.0))
    private var delayFrames = 240
    private var delayBuf = DoubleArray(0)
    private var peakRing = DoubleArray(0)
    private var ringIdx = 0
    private var filledFrames = 0
    private var oversamplers: Array<AudioDspMath.TruePeakOversampler4x> = emptyArray()
    private var releaseCoeff = 0.0
    private var smoothedGain = 1.0

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        delayFrames = ((lookaheadMs.coerceIn(1.0, 20.0) / 1000.0) * sampleRate).roundToInt().coerceAtLeast(16)
        delayBuf = DoubleArray(delayFrames * channelCount)
        peakRing = DoubleArray(delayFrames)
        ringIdx = 0
        filledFrames = 0
        oversamplers = Array(channelCount) { AudioDspMath.TruePeakOversampler4x() }
        releaseCoeff = exp(-1.0 / ((releaseMs.coerceIn(10.0, 1000.0) / 1000.0) * sampleRate))
        smoothedGain = 1.0
    }

    override fun onPcmFlush() {
        delayBuf.fill(0.0)
        peakRing.fill(0.0)
        ringIdx = 0
        filledFrames = 0
        oversamplers.forEach { it.reset() }
        smoothedGain = 1.0
    }

    private fun computeTargetGain(incomingPeak: Double = 0.0): Double {
        var maxPeak = incomingPeak
        for (p in peakRing) if (p > maxPeak) maxPeak = p
        return if (maxPeak > ceilingLinear && maxPeak > 1e-9) {
            (ceilingLinear / maxPeak).coerceIn(0.001, 1.0)
        } else {
            1.0
        }
    }

    private fun stepGain(targetGain: Double): Double {
        // Instant attack over look-ahead window, smooth exponential release
        smoothedGain = if (targetGain < smoothedGain) {
            // Reach target within look-ahead window smoothly
            val attackStep = (smoothedGain - targetGain) / max(1, delayFrames / 3).toDouble()
            max(targetGain, smoothedGain - attackStep)
        } else {
            releaseCoeff * smoothedGain + (1.0 - releaseCoeff) * targetGain
        }
        return min(smoothedGain, targetGain)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val inFrame = DoubleArray(channels)

        for (f in 0 until frames) {
            var frameTp = 0.0
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer) * preGainLinear
                inFrame[ch] = x
                val tp = oversamplers[ch].processSamplePeak(x)
                if (tp > frameTp) frameTp = tp
            }

            // Read oldest delayed sample BEFORE overwriting slot
            val baseOff = ringIdx * channels
            if (filledFrames >= delayFrames) {
                val targetGain = computeTargetGain(frameTp)
                val g = stepGain(targetGain)
                for (ch in 0 until channels) {
                    val limited = (delayBuf[baseOff + ch] * g).coerceIn(-ceilingLinear, ceilingLinear)
                    writeNormalizedSample(out, limited)
                }
            } else {
                filledFrames++
            }

            for (ch in 0 until channels) {
                delayBuf[baseOff + ch] = inFrame[ch]
            }
            peakRing[ringIdx] = frameTp
            ringIdx = (ringIdx + 1) % delayFrames
        }
        processedFrames += frames
        out.flip()
    }

    override fun onQueueEndOfStream() {
        if (filledFrames <= 0) return
        val frameBytes = channels * bytesPerSample()
        val out = replaceOutputBuffer(filledFrames * frameBytes)
        val startIdx = if (filledFrames < delayFrames) 0 else ringIdx
        for (i in 0 until filledFrames) {
            val slot = (startIdx + i) % delayFrames
            val targetGain = computeTargetGain()
            val g = stepGain(targetGain)
            val baseOff = slot * channels
            for (ch in 0 until channels) {
                val limited = (delayBuf[baseOff + ch] * g).coerceIn(-ceilingLinear, ceilingLinear)
                writeNormalizedSample(out, limited)
            }
            peakRing[slot] = 0.0
        }
        filledFrames = 0
        out.flip()
    }
}

// ----------------------------------------- STFT Wiener Stationary Denoiser ----

@OptIn(UnstableApi::class)
class WienerDenoiseAudioProcessor(
    private val strength: Double = 0.72,
    private val noiseSampleStartMs: Long = -1L,
    private val noiseSampleEndMs: Long = -1L,
) : BasePcmAudioProcessor() {

    private val fftSize = 512
    private val hopSize = fftSize / 2
    private var denoisers: Array<AudioDspMath.WienerDenoiserChannel> = emptyArray()
    private var inAccum: Array<DoubleArray> = emptyArray()
    private var outHop: Array<DoubleArray> = emptyArray()
    private var accumCount = 0

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        denoisers = Array(channelCount) { AudioDspMath.WienerDenoiserChannel(fftSize, strength.coerceIn(0.05, 1.0)) }
        inAccum = Array(channelCount) { DoubleArray(hopSize) }
        outHop = Array(channelCount) { DoubleArray(hopSize) }
        accumCount = 0
    }

    override fun onPcmFlush() {
        denoisers.forEach { it.reset() }
        inAccum.forEach { it.fill(0.0) }
        accumCount = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val maxHops = (accumCount + frames) / hopSize
        val out = if (maxHops > 0) replaceOutputBuffer(maxHops * hopSize * frameBytes) else null

        for (f in 0 until frames) {
            for (ch in 0 until channels) {
                inAccum[ch][accumCount] = readNormalizedSample(inputBuffer)
            }
            accumCount++
            processedFrames++
            if (accumCount >= hopSize) {
                val curMs = (processedFrames * 1000L) / sampleRateHz.coerceAtLeast(1).toLong()
                val isProfile = noiseSampleStartMs >= 0L && noiseSampleEndMs > noiseSampleStartMs &&
                    curMs in noiseSampleStartMs..noiseSampleEndMs
                for (ch in 0 until channels) {
                    denoisers[ch].processHop(inAccum[ch], 0, outHop[ch], 0, isProfile)
                }
                if (out != null) {
                    for (k in 0 until hopSize) {
                        for (ch in 0 until channels) {
                            writeNormalizedSample(out, outHop[ch][k])
                        }
                    }
                }
                accumCount = 0
            }
        }
        out?.flip()
    }

    override fun onQueueEndOfStream() {
        if (accumCount <= 0) return
        val frameBytes = channels * bytesPerSample()
        for (ch in 0 until channels) {
            for (k in accumCount until hopSize) inAccum[ch][k] = 0.0
            denoisers[ch].processHop(inAccum[ch], 0, outHop[ch], 0, false)
        }
        val out = replaceOutputBuffer(accumCount * frameBytes)
        for (k in 0 until accumCount) {
            for (ch in 0 until channels) {
                writeNormalizedSample(out, outHop[ch][k])
            }
        }
        accumCount = 0
        out.flip()
    }
}

// -------------------------------------- Dynamic EQ Vocal Sidechain Ducking ----

/**
 * Film-mix Dynamic EQ Vocal Ducking processor:
 * When Track 0 speech is active (per [speechRanges]), smoothly carves a mid-frequency peaking bell
 * around [centerFreqHz] (default 1200 Hz, Q = 0.7 covering 300Hz–3kHz) by [duckDb] (default -6 dB),
 * leaving BGM bass drums and high-end sparkle intact without pumping artifacts.
 */
@OptIn(UnstableApi::class)
class DynamicEqDuckingAudioProcessor(
    private val speechRanges: List<AudioDspMath.TimeIntervalMs>,
    private val duckDb: Double = -6.5,
    private val centerFreqHz: Double = 1200.0,
    private val q: Double = 0.72,
    private val attackMs: Double = 40.0,
    private val releaseMs: Double = 280.0,
    private val trackOffsetMs: Long = 0L,
) : BasePcmAudioProcessor() {

    private var filters: Array<AudioDspMath.BiquadState> = emptyArray()
    private var attackCoeff = 0.0
    private var releaseCoeff = 0.0
    private var currentGainDb = 0.0
    private var rangeCursor = 0
    private var updateCounter = 0

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        val neutral = AudioDspMath.designRbjBiquad(AudioDspMath.BiquadType.PEAK, sampleRate.toDouble(), centerFreqHz, 0.0, q)
        filters = Array(channelCount) { AudioDspMath.BiquadState(neutral) }
        attackCoeff = exp(-1.0 / ((attackMs.coerceIn(5.0, 500.0) / 1000.0) * sampleRate))
        releaseCoeff = exp(-1.0 / ((releaseMs.coerceIn(20.0, 2000.0) / 1000.0) * sampleRate))
        currentGainDb = 0.0
        rangeCursor = 0
        updateCounter = 0
    }

    override fun onPcmFlush() {
        filters.forEach { it.reset() }
        currentGainDb = 0.0
        rangeCursor = 0
        updateCounter = 0
    }

    private fun isSpeechActiveAt(timelineMs: Long): Boolean {
        if (speechRanges.isEmpty()) return false
        while (rangeCursor < speechRanges.size && speechRanges[rangeCursor].endMs < timelineMs) {
            rangeCursor++
        }
        if (rangeCursor >= speechRanges.size) return false
        val r = speechRanges[rangeCursor]
        return timelineMs in r.startMs..r.endMs
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val clampedDuckDb = duckDb.coerceIn(-24.0, 0.0)

        for (f in 0 until frames) {
            val timelineMs = trackOffsetMs + (processedFrames * 1000L) / sampleRateHz.coerceAtLeast(1).toLong()
            val targetDb = if (isSpeechActiveAt(timelineMs)) clampedDuckDb else 0.0
            currentGainDb = if (targetDb < currentGainDb) {
                attackCoeff * currentGainDb + (1.0 - attackCoeff) * targetDb
            } else {
                releaseCoeff * currentGainDb + (1.0 - releaseCoeff) * targetDb
            }
            if ((updateCounter and 31) == 0) {
                val c = AudioDspMath.designRbjBiquad(
                    AudioDspMath.BiquadType.PEAK,
                    sampleRateHz.toDouble(),
                    centerFreqHz,
                    currentGainDb,
                    q,
                )
                for (flt in filters) flt.updateCoeffs(c)
            }
            updateCounter++
            for (ch in 0 until channels) {
                val x = readNormalizedSample(inputBuffer)
                writeNormalizedSample(out, filters[ch].process(x))
            }
            processedFrames++
        }
        out.flip()
    }
}

// ------------------------------------------------ Mid-Side Stereo Carving ----

/**
 * Exact Mid-Side stereo field processor:
 *  - `width`: 0.0 (mono) .. 1.0 (unchanged) .. 2.0 (wide stereo)
 *  - `midGainDb` / `sideGainDb`: independent center/side sculpting (carve center pocket for voice!)
 */
@OptIn(UnstableApi::class)
class MidSideStereoAudioProcessor(
    private val width: Double = 1.0,
    private val midGainDb: Double = 0.0,
    private val sideGainDb: Double = 0.0,
) : BasePcmAudioProcessor() {

    private val midScale = AudioDspMath.dbToLinear(midGainDb.coerceIn(-24.0, 12.0))
    private val sideScale = AudioDspMath.dbToLinear(sideGainDb.coerceIn(-24.0, 12.0)) * width.coerceIn(0.0, 2.5)

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        if (channels < 2) {
            for (i in 0 until frames * channels) {
                writeNormalizedSample(out, readNormalizedSample(inputBuffer) * midScale)
            }
        } else {
            for (f in 0 until frames) {
                val l = readNormalizedSample(inputBuffer)
                val r = readNormalizedSample(inputBuffer)
                val mid = (l + r) * 0.5 * midScale
                val side = (l - r) * 0.5 * sideScale
                writeNormalizedSample(out, mid + side)
                writeNormalizedSample(out, mid - side)
                for (extra in 2 until channels) {
                    writeNormalizedSample(out, readNormalizedSample(inputBuffer))
                }
            }
        }
        processedFrames += frames
        out.flip()
    }
}

// -------------------------------------- Freeverb, Stereo Delay, Saturation ----

@OptIn(UnstableApi::class)
class FreeverbReverbAudioProcessor(
    private val roomSize: Double = 0.55,
    private val damping: Double = 0.45,
    private val wet: Double = 0.25,
    private val dry: Double = 0.88,
    private val width: Double = 1.0,
) : BasePcmAudioProcessor() {

    private var reverb: AudioDspMath.FreeverbStereo? = null

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        reverb = AudioDspMath.FreeverbStereo(sampleRate, roomSize, damping, wet, dry, width)
    }

    override fun onPcmFlush() {
        reverb?.reset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val rev = reverb ?: return
        val out = replaceOutputBuffer(frames * frameBytes)
        val lr = DoubleArray(2)
        for (f in 0 until frames) {
            if (channels == 1) {
                val x = readNormalizedSample(inputBuffer)
                rev.processStereo(x, x, lr)
                writeNormalizedSample(out, (lr[0] + lr[1]) * 0.5)
            } else {
                val l = readNormalizedSample(inputBuffer)
                val r = readNormalizedSample(inputBuffer)
                rev.processStereo(l, r, lr)
                writeNormalizedSample(out, lr[0])
                writeNormalizedSample(out, lr[1])
                for (extra in 2 until channels) {
                    writeNormalizedSample(out, readNormalizedSample(inputBuffer))
                }
            }
        }
        processedFrames += frames
        out.flip()
    }
}

@OptIn(UnstableApi::class)
class StereoDelayAudioProcessor(
    private val delayMs: Double = 280.0,
    private val feedback: Double = 0.35,
    private val wet: Double = 0.25,
    private val pingPong: Boolean = false,
) : BasePcmAudioProcessor() {

    private var bufL = DoubleArray(1)
    private var bufR = DoubleArray(1)
    private var idx = 0

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        val len = ((delayMs.coerceIn(10.0, 2000.0) / 1000.0) * sampleRate).roundToInt().coerceAtLeast(1)
        bufL = DoubleArray(len)
        bufR = DoubleArray(len)
        idx = 0
    }

    override fun onPcmFlush() {
        bufL.fill(0.0)
        bufR.fill(0.0)
        idx = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        val fb = feedback.coerceIn(0.0, 0.85)
        val w = wet.coerceIn(0.0, 1.0)
        val dry = 1.0 - w * 0.4
        val len = bufL.size

        for (f in 0 until frames) {
            if (channels == 1) {
                val x = readNormalizedSample(inputBuffer)
                val d = bufL[idx]
                bufL[idx] = x + d * fb
                writeNormalizedSample(out, x * dry + d * w)
            } else {
                val l = readNormalizedSample(inputBuffer)
                val r = readNormalizedSample(inputBuffer)
                val dl = bufL[idx]
                val dr = bufR[idx]
                if (pingPong) {
                    bufL[idx] = l + dr * fb
                    bufR[idx] = r + dl * fb
                } else {
                    bufL[idx] = l + dl * fb
                    bufR[idx] = r + dr * fb
                }
                writeNormalizedSample(out, l * dry + dl * w)
                writeNormalizedSample(out, r * dry + dr * w)
                for (extra in 2 until channels) {
                    writeNormalizedSample(out, readNormalizedSample(inputBuffer))
                }
            }
            idx = (idx + 1) % len
        }
        processedFrames += frames
        out.flip()
    }
}

@OptIn(UnstableApi::class)
class SaturationAudioProcessor(
    private val drive: Double = 2.0,
    private val mix: Double = 0.45,
) : BasePcmAudioProcessor() {

    private val safeDrive = drive.coerceIn(1.0, 12.0)
    private val normDiv = tanh(safeDrive).coerceAtLeast(1e-6)
    private val safeMix = mix.coerceIn(0.0, 1.0)

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val out = replaceOutputBuffer(frames * frameBytes)
        for (i in 0 until frames * channels) {
            val x = readNormalizedSample(inputBuffer)
            val sat = tanh(x * safeDrive) / normDiv
            writeNormalizedSample(out, x * (1.0 - safeMix) + sat * safeMix)
        }
        processedFrames += frames
        out.flip()
    }
}

// ----------------------------------------- JSON Builder & Mastering Presets ----

@OptIn(UnstableApi::class)
object AudioMasteringChainBuilder {

    /**
     * Builds the ordered broadcast mastering chain from a clip / audioTrack / master audio JSON spec.
     * Order: NoiseGate -> Denoise -> EQ -> DeEsser -> Compressor / Multiband -> Saturation -> MidSide -> Reverb -> Delay -> Limiter.
     */
    fun buildFromSpec(
        spec: JSONObject,
        label: String,
    ): List<AudioProcessor> {
        val (preGain, limiters) = buildSplitFromSpec(spec, label)
        if (limiters.isEmpty()) return preGain
        return ArrayList<AudioProcessor>(preGain.size + limiters.size).apply {
            addAll(preGain)
            addAll(limiters)
        }
    }

    internal fun splitPresetAndExplicitLimiter(
        preset: String,
        explicitLimiter: LookaheadTruePeakLimiterProcessor?,
        label: String = "audio",
    ): Pair<List<AudioProcessor>, List<AudioProcessor>> {
        val out = ArrayList<AudioProcessor>()
        val limiters = ArrayList<AudioProcessor>()
        val norm = preset.trim().lowercase(Locale.US)
        if (norm.isNotEmpty()) {
            for (p in buildSoundscapePreset(norm, label)) {
                if (p is LookaheadTruePeakLimiterProcessor) {
                    limiters.add(p)
                } else {
                    out.add(p)
                }
            }
        }
        if (explicitLimiter != null) {
            limiters.clear()
            limiters.add(explicitLimiter)
        }
        return out to limiters
    }

    /**
     * Builds mastering stages split into `(preGainProcessors, postGainLimiters)` so callers can insert
     * `GainProcessor` before the final brickwall [LookaheadTruePeakLimiterProcessor] inside a 32-bit
     * float bus — preventing positive `gain` / `gainKeyframes` from ever bypassing the limiter or
     * triggering Media3 `GainProcessor`'s unclamped 16-bit signed integer wrap-around.
     */
    fun buildSplitFromSpec(
        spec: JSONObject,
        label: String,
    ): Pair<List<AudioProcessor>, List<AudioProcessor>> {
        val (presetPre, presetLimiters) = splitPresetAndExplicitLimiter(
            preset = spec.optString("soundscape"),
            explicitLimiter = null,
            label = label,
        )
        val out = ArrayList<AudioProcessor>(presetPre)
        val limiters = ArrayList<AudioProcessor>(presetLimiters)

        // Noise Gate / Downward Expander
        parseToggleOrObject(spec.opt("noiseGate"), "$label.noiseGate")?.let { ng ->
            out.add(
                NoiseGateAudioProcessor(
                    thresholdDb = safeDouble(ng, "thresholdDb", -42.0),
                    hysteresisDb = safeDouble(ng, "hysteresisDb", 4.0),
                    rangeDb = safeDouble(ng, "rangeDb", -18.0),
                    attackMs = safeDouble(ng, "attackMs", 6.0),
                    holdMs = safeDouble(ng, "holdMs", 60.0),
                    releaseMs = safeDouble(ng, "releaseMs", 180.0),
                ),
            )
        }

        // STFT Wiener Stationary Noise Reduction
        parseToggleOrObject(spec.opt("denoise"), "$label.denoise")?.let { dn ->
            out.add(
                WienerDenoiseAudioProcessor(
                    strength = safeDouble(dn, "strength", 0.72),
                    noiseSampleStartMs = dn.optLong("noiseSampleStartMs", -1L),
                    noiseSampleEndMs = dn.optLong("noiseSampleEndMs", -1L),
                ),
            )
        }

        // Multi-band Parametric EQ
        spec.optJSONArray("eq")?.let { arr ->
            if (arr.length() > 0) {
                val bands = ArrayList<EqBandSpec>(arr.length())
                for (i in 0 until arr.length()) {
                    val b = arr.optJSONObject(i)
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.eq[$i] 必须是对象。"))
                    val type = parseBiquadType(b.optString("type", "peak"), "$label.eq[$i].type")
                    val freq = b.optDouble("freqHz", -1.0)
                    if (freq.isNaN() || freq.isInfinite() || freq < 15.0 || freq > 22000.0) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.eq[$i].freqHz 必须在 15..22000 Hz 之间。"))
                    }
                    bands.add(
                        EqBandSpec(
                            type = type,
                            freqHz = freq,
                            gainDb = safeDouble(b, "gainDb", 0.0).coerceIn(-24.0, 24.0),
                            q = safeDouble(b, "q", 0.7071067811865476).coerceIn(0.1, 24.0),
                        ),
                    )
                }
                out.add(ParametricEqAudioProcessor(bands))
            }
        }

        // De-esser
        parseToggleOrObject(spec.opt("deesser"), "$label.deesser")?.let { ds ->
            out.add(
                DeEsserAudioProcessor(
                    freqHz = safeDouble(ds, "freqHz", 6500.0).coerceIn(3000.0, 12000.0),
                    q = safeDouble(ds, "q", 2.0).coerceIn(0.5, 10.0),
                    thresholdDb = safeDouble(ds, "thresholdDb", -24.0),
                    ratio = safeDouble(ds, "ratio", 4.0),
                    maxReductionDb = safeDouble(ds, "maxReductionDb", 9.0),
                ),
            )
        }

        // Broadband Compressor
        parseToggleOrObject(spec.opt("compressor"), "$label.compressor")?.let { cp ->
            out.add(
                CompressorAudioProcessor(
                    thresholdDb = safeDouble(cp, "thresholdDb", -18.0),
                    ratio = safeDouble(cp, "ratio", 3.5),
                    attackMs = safeDouble(cp, "attackMs", 10.0),
                    releaseMs = safeDouble(cp, "releaseMs", 120.0),
                    kneeDb = safeDouble(cp, "kneeDb", 6.0),
                    makeupGainDb = safeDouble(cp, "makeupGainDb", 0.0),
                ),
            )
        }

        // 3-Band Linkwitz-Riley Multiband Compressor
        parseToggleOrObject(spec.opt("multibandCompressor"), "$label.multibandCompressor")?.let { mb ->
            fun parseBand(obj: JSONObject?, def: BandCompressorConfig): BandCompressorConfig =
                if (obj == null) def else BandCompressorConfig(
                    thresholdDb = safeDouble(obj, "thresholdDb", def.thresholdDb),
                    ratio = safeDouble(obj, "ratio", def.ratio),
                    attackMs = safeDouble(obj, "attackMs", def.attackMs),
                    releaseMs = safeDouble(obj, "releaseMs", def.releaseMs),
                    makeupGainDb = safeDouble(obj, "makeupGainDb", def.makeupGainDb),
                )
            out.add(
                MultibandCompressorAudioProcessor(
                    lowCrossHz = safeDouble(mb, "lowCrossHz", 250.0).coerceIn(60.0, 1000.0),
                    highCrossHz = safeDouble(mb, "highCrossHz", 3200.0).coerceIn(1200.0, 10000.0),
                    lowBand = parseBand(mb.optJSONObject("low"), BandCompressorConfig(-20.0, 3.0, 18.0, 160.0, 1.0)),
                    midBand = parseBand(mb.optJSONObject("mid"), BandCompressorConfig(-18.0, 3.5, 10.0, 120.0, 1.5)),
                    highBand = parseBand(mb.optJSONObject("high"), BandCompressorConfig(-22.0, 3.0, 6.0, 90.0, 1.0)),
                ),
            )
        }

        // Warm Tube/Tape Saturation.
        // Note: on video clip objects, numeric `saturation` (-100..100) means video HSL saturation!
        // Accept explicit `audioSaturation`, or `saturation` ONLY when it is a Boolean or JSONObject.
        val rawAudioSat = if (spec.has("audioSaturation") && !spec.isNull("audioSaturation")) {
            spec.opt("audioSaturation") to "$label.audioSaturation"
        } else {
            val rawSat = spec.opt("saturation")
            if (rawSat is Number) null else rawSat to "$label.saturation"
        }
        rawAudioSat?.let { (raw, satLabel) ->
            parseToggleOrObject(raw, satLabel)?.let { sat ->
                out.add(
                    SaturationAudioProcessor(
                        drive = safeDouble(sat, "drive", 2.2),
                        mix = safeDouble(sat, "mix", 0.45),
                    ),
                )
            }
        }

        // Mid-Side Stereo Carving
        val hasMs = spec.has("stereoWidth") || spec.has("midGainDb") || spec.has("sideGainDb")
        if (hasMs) {
            val width = safeDouble(spec, "stereoWidth", 1.0)
            val midDb = safeDouble(spec, "midGainDb", 0.0)
            val sideDb = safeDouble(spec, "sideGainDb", 0.0)
            if (abs(width - 1.0) > 1e-3 || abs(midDb) > 1e-3 || abs(sideDb) > 1e-3) {
                out.add(MidSideStereoAudioProcessor(width, midDb, sideDb))
            }
        }

        // Freeverb Reverb
        parseToggleOrObject(spec.opt("reverb"), "$label.reverb")?.let { rv ->
            out.add(
                FreeverbReverbAudioProcessor(
                    roomSize = safeDouble(rv, "roomSize", 0.55),
                    damping = safeDouble(rv, "damping", 0.45),
                    wet = safeDouble(rv, "wet", 0.25),
                    dry = safeDouble(rv, "dry", 0.88),
                    width = safeDouble(rv, "width", 1.0),
                ),
            )
        }

        // Stereo / Ping-Pong Delay
        parseToggleOrObject(spec.opt("delay"), "$label.delay")?.let { dl ->
            out.add(
                StereoDelayAudioProcessor(
                    delayMs = safeDouble(dl, "delayMs", 280.0),
                    feedback = safeDouble(dl, "feedback", 0.35),
                    wet = safeDouble(dl, "wet", 0.25),
                    pingPong = dl.optBoolean("pingPong", false),
                ),
            )
        }

        // Look-ahead True-Peak Brickwall Limiter (always last; explicit limiter overrides preset limiter)
        parseToggleOrObject(spec.opt("limiter"), "$label.limiter")?.let { lim ->
            limiters.clear()
            limiters.add(
                LookaheadTruePeakLimiterProcessor(
                    ceilingDb = safeDouble(lim, "ceilingDb", -1.0),
                    lookaheadMs = safeDouble(lim, "lookaheadMs", 5.0),
                    releaseMs = safeDouble(lim, "releaseMs", 80.0),
                ),
            )
        }

        return out to limiters
    }

    /**
     * Generates smooth attack/release gain keyframes (`List<Pair<Long, Float>>` as `(timeMs, gain)`)
     * from Track 0 detected speech intervals to feed into official Media3 `GainProcessor`.
     */
    fun buildAutoDuckGainKeyframes(
        speechRanges: List<AudioDspMath.TimeIntervalMs>,
        duckDb: Double = -12.0,
        attackMs: Long = 80L,
        releaseMs: Long = 320L,
        trackOffsetMs: Long = 0L,
    ): List<Pair<Long, Float>> {
        if (speechRanges.isEmpty()) return emptyList()
        val duckGain = AudioDspMath.dbToLinear(duckDb.coerceIn(-36.0, 0.0)).toFloat()
        val atk = attackMs.coerceIn(10L, 1000L)
        val rel = releaseMs.coerceIn(20L, 3000L)

        // Merge intervals separated by less than attack + release so BGM doesn't pump between words.
        val merged = ArrayList<AudioDspMath.TimeIntervalMs>()
        for (r in speechRanges.sortedBy { it.startMs }) {
            val prev = merged.lastOrNull()
            if (prev != null && r.startMs - prev.endMs < atk + rel) {
                merged[merged.size - 1] = AudioDspMath.TimeIntervalMs(prev.startMs, max(prev.endMs, r.endMs))
            } else {
                merged.add(r)
            }
        }

        val pts = ArrayList<Pair<Long, Float>>(merged.size * 4 + 2)
        if (merged.first().startMs > trackOffsetMs + atk) {
            pts.add(0L to 1.0f)
        }
        for (r in merged) {
            val s = (r.startMs - trackOffsetMs).coerceAtLeast(0L)
            val e = (r.endMs - trackOffsetMs).coerceAtLeast(s)
            if (e <= 0L) continue
            val preStart = (s - atk).coerceAtLeast(0L)
            if (preStart > 0L) pts.add(preStart to 1.0f)
            pts.add(s to duckGain)
            pts.add(e to duckGain)
            pts.add((e + rel) to 1.0f)
        }
        return pts.sortedBy { it.first }
    }

    private fun buildSoundscapePreset(preset: String, label: String): List<AudioProcessor> = when (preset) {
        "podcast_voice" -> listOf(
            NoiseGateAudioProcessor(thresholdDb = -44.0, rangeDb = -16.0),
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 80.0, 0.0, 0.707),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 240.0, -2.5, 1.2),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 3200.0, 2.8, 1.1),
                    EqBandSpec(AudioDspMath.BiquadType.HIGHSHELF, 9500.0, 1.8, 0.7),
                ),
            ),
            DeEsserAudioProcessor(freqHz = 6500.0, thresholdDb = -24.0, ratio = 4.0, maxReductionDb = 8.0),
            CompressorAudioProcessor(thresholdDb = -18.0, ratio = 3.2, attackMs = 10.0, releaseMs = 130.0, makeupGainDb = 2.5),
            LookaheadTruePeakLimiterProcessor(ceilingDb = -1.0),
        )
        "cinema_voice" -> listOf(
            NoiseGateAudioProcessor(thresholdDb = -46.0, rangeDb = -14.0),
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 70.0, 0.0, 0.707),
                    EqBandSpec(AudioDspMath.BiquadType.LOWSHELF, 140.0, 2.0, 0.7),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 2800.0, 2.2, 1.0),
                ),
            ),
            DeEsserAudioProcessor(freqHz = 6800.0, thresholdDb = -25.0, ratio = 3.5, maxReductionDb = 7.0),
            MultibandCompressorAudioProcessor(),
            SaturationAudioProcessor(drive = 1.6, mix = 0.25),
            LookaheadTruePeakLimiterProcessor(ceilingDb = -1.0),
        )
        "broadcast_master" -> listOf(
            ParametricEqAudioProcessor(listOf(EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 32.0, 0.0, 0.707))),
            MultibandCompressorAudioProcessor(),
            LookaheadTruePeakLimiterProcessor(ceilingDb = -1.0, lookaheadMs = 5.0, releaseMs = 80.0),
        )
        "phone" -> listOf(
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 340.0, 0.0, 0.9),
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 3300.0, 0.0, 0.9),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 1500.0, 4.0, 1.4),
                ),
            ),
            SaturationAudioProcessor(drive = 3.0, mix = 0.5),
            CompressorAudioProcessor(thresholdDb = -22.0, ratio = 5.0, makeupGainDb = 3.0),
        )
        "walkie_talkie" -> listOf(
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 500.0, 0.0, 1.0),
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 2600.0, 0.0, 1.0),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 1800.0, 6.0, 1.6),
                ),
            ),
            SaturationAudioProcessor(drive = 5.0, mix = 0.7),
            CompressorAudioProcessor(thresholdDb = -26.0, ratio = 8.0, makeupGainDb = 4.0),
        )
        "radio" -> listOf(
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.HIGHPASS, 220.0, 0.0, 0.8),
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 4800.0, 0.0, 0.8),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 2200.0, 3.0, 1.2),
                ),
            ),
            SaturationAudioProcessor(drive = 2.4, mix = 0.4),
            CompressorAudioProcessor(thresholdDb = -20.0, ratio = 4.5, makeupGainDb = 2.5),
        )
        "muffled_wall" -> listOf(
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 420.0, 0.0, 0.707),
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 550.0, 0.0, 0.707),
                ),
            ),
            FreeverbReverbAudioProcessor(roomSize = 0.45, damping = 0.8, wet = 0.25, dry = 0.75),
        )
        "underwater" -> listOf(
            ParametricEqAudioProcessor(
                listOf(
                    EqBandSpec(AudioDspMath.BiquadType.LOWPASS, 320.0, 0.0, 0.85),
                    EqBandSpec(AudioDspMath.BiquadType.PEAK, 180.0, 4.5, 1.5),
                ),
            ),
            FreeverbReverbAudioProcessor(roomSize = 0.78, damping = 0.75, wet = 0.45, dry = 0.65),
        )
        else -> throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "$label.soundscape 不支持：'$preset'（支持 podcast_voice / cinema_voice / broadcast_master / phone / walkie_talkie / radio / muffled_wall / underwater）。",
            ),
        )
    }

    private fun safeDouble(obj: JSONObject, key: String, defaultVal: Double): Double {
        val v = obj.optDouble(key, defaultVal)
        return if (v.isNaN() || v.isInfinite()) defaultVal else v
    }

    private fun parseToggleOrObject(raw: Any?, label: String): JSONObject? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is Boolean) return if (raw) JSONObject() else null
        if (raw is JSONObject) return raw
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是布尔值或参数对象。"))
    }

    private fun parseBiquadType(raw: String, label: String): AudioDspMath.BiquadType =
        when (raw.trim().lowercase(Locale.US)) {
            "highpass", "hpf", "hp" -> AudioDspMath.BiquadType.HIGHPASS
            "lowpass", "lpf", "lp" -> AudioDspMath.BiquadType.LOWPASS
            "bandpass", "bpf", "bp" -> AudioDspMath.BiquadType.BANDPASS
            "notch", "bandstop" -> AudioDspMath.BiquadType.NOTCH
            "peak", "peaking", "bell" -> AudioDspMath.BiquadType.PEAK
            "lowshelf", "low_shelf" -> AudioDspMath.BiquadType.LOWSHELF
            "highshelf", "high_shelf" -> AudioDspMath.BiquadType.HIGHSHELF
            "allpass", "apf" -> AudioDspMath.BiquadType.ALLPASS
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 不支持：'$raw'（支持 highpass/lowpass/bandpass/notch/peak/lowshelf/highshelf/allpass）。",
                ),
            )
        }
}
