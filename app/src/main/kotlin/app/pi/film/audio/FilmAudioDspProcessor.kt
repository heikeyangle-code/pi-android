package app.pi.film.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import app.pi.film.doc.FilmAudioOverride
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Media3 [BaseAudioProcessor] wrapping pure-Kotlin [FilmAudioDsp] (`channels`/`balance`,
 * 3-band RBJ biquad `equalizer`, and `voiceClean` 75Hz high-pass + linked soft expander)
 * plus linear gain scaling for hardware playback and export.
 */
@OptIn(UnstableApi::class)
class FilmAudioDspProcessor(
    private val gainLinear: Double = 1.0,
    private val audio: FilmAudioOverride? = null,
    private val voiceCleanAmount: Double = 0.0,
) : BaseAudioProcessor() {

    private var eqFilters: List<BiquadFilterState> = emptyList()
    private var voiceClean: VoiceCleanFilter? = null
    private var voiceEnhance: VoiceEnhanceFilter? = null
    private var spectralClean: SpectralCleanFilter? = null
    private var placeFilter: PlaceFilter? = null
    private var scratchL = FloatArray(0)
    private var scratchR = FloatArray(0)
    private var totalLatencyFrames = 0
    private var pendingDropFrames = 0
    private var flushedTail = false

    private val enhanceAmount: Double get() = (audio?.enhance ?: 0.0).coerceIn(0.0, 1.0)
    private val denoiseAmount: Double get() = (audio?.denoise ?: 0.0).coerceIn(0.0, 1.0)
    private val dereverbAmount: Double get() = (audio?.dereverb ?: 0.0).coerceIn(0.0, 1.0)
    private val placeName: String? get() = audio?.place?.takeIf { it.isNotBlank() && PlaceAcoustics.PRESETS.containsKey(it.lowercase()) }
    private val placeWet: Double get() = (audio?.wet ?: if (placeName != null) 0.5 else 0.0).coerceIn(0.0, 1.0)

    fun isNoOp(): Boolean =
        abs(gainLinear - 1.0) <= 1e-4 &&
            audio?.channels.isNullOrBlank() &&
            abs(audio?.balance ?: 0.0) <= 1e-4 &&
            (audio?.eq.isNullOrEmpty() || audio!!.eq!!.all { abs(it) <= 1e-4 }) &&
            voiceCleanAmount <= 1e-4 &&
            enhanceAmount <= 1e-4 &&
            denoiseAmount <= 1e-4 &&
            dereverbAmount <= 1e-4 &&
            (placeName == null || placeWet <= 1e-4)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 1..2) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        val eq = audio?.eq.orEmpty()
        eqFilters = FilmAudioDsp.buildEqualizer(
            sampleRate = inputAudioFormat.sampleRate,
            lowDb = eq.getOrElse(0) { 0.0 },
            midDb = eq.getOrElse(1) { 0.0 },
            highDb = eq.getOrElse(2) { 0.0 },
        )
        voiceClean = if (voiceCleanAmount > 1e-4) {
            VoiceCleanFilter(voiceCleanAmount, inputAudioFormat.sampleRate)
        } else null
        spectralClean = if (denoiseAmount > 1e-4 || dereverbAmount > 1e-4) {
            SpectralCleanFilter(noise = denoiseAmount, echo = dereverbAmount)
        } else null
        voiceEnhance = if (enhanceAmount > 1e-4) {
            VoiceEnhanceFilter(enhanceAmount, inputAudioFormat.sampleRate)
        } else null
        placeFilter = placeName?.takeIf { placeWet > 1e-4 }?.let {
            PlaceFilter(it, placeWet, inputAudioFormat.sampleRate)
        }
        totalLatencyFrames = (spectralClean?.latencyFrames ?: 0) + (voiceEnhance?.latencyFrames ?: 0)
        pendingDropFrames = totalLatencyFrames
        flushedTail = false
        return inputAudioFormat
    }

    override fun onFlush() {
        eqFilters.forEach { it.reset() }
        voiceClean?.reset()
        spectralClean?.reset()
        voiceEnhance?.reset()
        placeFilter?.reset()
        pendingDropFrames = totalLatencyFrames
        flushedTail = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val channels = inputAudioFormat.channelCount
        val bytesPerFrame = channels * 2
        val frames = remaining / bytesPerFrame
        if (frames <= 0) return

        ensureScratch(frames)
        val l = scratchL
        val r = scratchR
        for (i in 0 until frames) {
            val sL = inputBuffer.short / 32768f
            val sR = if (channels == 2) inputBuffer.short / 32768f else sL
            l[i] = sL
            r[i] = sR
        }
        runChainAndEmit(l, r, frames, channels, bytesPerFrame)
    }

    override fun onQueueEndOfStream() {
        if (flushedTail || totalLatencyFrames <= 0) return
        flushedTail = true
        val channels = inputAudioFormat.channelCount
        val bytesPerFrame = channels * 2
        val emitMax = (totalLatencyFrames - pendingDropFrames).coerceAtLeast(0)
        if (emitMax <= 0) {
            pendingDropFrames -= totalLatencyFrames
            return
        }
        val out = replaceOutputBuffer(emitMax * bytesPerFrame)
        val g = gainLinear.toFloat()
        var remaining = totalLatencyFrames
        val chunkSize = 2048
        ensureScratch(chunkSize)
        while (remaining > 0) {
            val n = minOf(remaining, chunkSize)
            scratchL.fill(0f, 0, n)
            scratchR.fill(0f, 0, n)
            runDspChain(scratchL, scratchR, n)
            val drop = minOf(pendingDropFrames, n)
            pendingDropFrames -= drop
            for (i in drop until n) {
                val outL = (scratchL[i] * g).coerceIn(-1f, 1f)
                out.putShort((outL * 32767f).toInt().toShort())
                if (channels == 2) {
                    val outR = (scratchR[i] * g).coerceIn(-1f, 1f)
                    out.putShort((outR * 32767f).toInt().toShort())
                }
            }
            remaining -= n
        }
        out.flip()
    }

    private fun ensureScratch(frames: Int) {
        if (scratchL.size < frames) {
            scratchL = FloatArray(frames)
            scratchR = FloatArray(frames)
        }
    }

    private fun runDspChain(l: FloatArray, r: FloatArray, frames: Int) {
        // 1. Stereo channel routing & balance (matches OpenFilm clipChain order).
        if (!audio?.channels.isNullOrBlank() || abs(audio?.balance ?: 0.0) > 1e-4) {
            FilmAudioDsp.applyChannelsAndBalance(
                left = l,
                right = r,
                mode = audio?.channels,
                balance = audio?.balance ?: 0.0,
                length = frames,
            )
        }
        // 2. VoiceClean 75Hz high-pass + linked soft expander.
        voiceClean?.processStereoInPlace(l, r, length = frames)
        // 3. STFT spectral denoise & dereverb (`Clean`).
        spectralClean?.processStereoInPlace(l, r, length = frames)
        // 4. Voice enhance (4-band tone EQ + 5ms RMS auto-leveler + 5.5kHz de-esser).
        voiceEnhance?.processStereoInPlace(l, r, length = frames)
        // 5. 3-band RBJ biquad equalizer.
        for (f in eqFilters) {
            f.processStereoInPlace(l, r, length = frames)
        }
        // 6. Acoustic space / device filter (`Place`).
        placeFilter?.processStereoInPlace(l, r, length = frames)
    }

    private fun runChainAndEmit(l: FloatArray, r: FloatArray, frames: Int, channels: Int, bytesPerFrame: Int) {
        runDspChain(l, r, frames)

        // Drop leading lookahead latency frames so audio stays lip-synced to sample 0.
        val drop = minOf(pendingDropFrames, frames)
        pendingDropFrames -= drop
        val emitFrames = frames - drop
        if (emitFrames <= 0) return

        // 7. Gain + soft clip guard, back to PCM16.
        val out = replaceOutputBuffer(emitFrames * bytesPerFrame)
        val g = gainLinear.toFloat()
        for (i in drop until frames) {
            val outL = (l[i] * g).coerceIn(-1f, 1f)
            out.putShort((outL * 32767f).toInt().toShort())
            if (channels == 2) {
                val outR = (r[i] * g).coerceIn(-1f, 1f)
                out.putShort((outR * 32767f).toInt().toShort())
            }
        }
        out.flip()
    }
}
