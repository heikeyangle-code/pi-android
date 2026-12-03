package app.pi.bridge.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.AacMuxer
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FileOutputStreamSeekableMuxerOutput
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.OggMuxer
import androidx.media3.muxer.WebmMuxer
import androidx.media3.transformer.InAppFragmentedMp4Muxer
import androidx.media3.transformer.InAppMp4Muxer
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import com.google.common.collect.ImmutableList
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Official Media3 `media3-muxer 1.11.1` multi-container selector & `Muxer.Factory` adapter.
 *
 * Supported containers:
 *  - `mp4`  -> `InAppMp4Muxer.Factory` (streamable fast-start `moov`, H.264/HEVC/AV1 + AAC/Opus, resumable)
 *  - `fmp4` -> `InAppFragmentedMp4Muxer.Factory` (fragmented MP4)
 *  - `m4a`  -> `InAppMp4Muxer.Factory` (audio-only MP4 container with AAC/Opus)
 *  - `aac`  -> `AacMuxer` (raw ADTS AAC stream; guards unsupported `addMetadataEntry`)
 *  - `ogg`  -> `OggMuxer` (Opus/Vorbis audio container)
 *  - `webm` -> `WebmMuxer` (VP9/VP8 + Opus/Vorbis video container)
 *  - `wav`  -> lossless 16-bit PCM via `ExperimentalAnalyzerModeFactory` + [WavSinkAudioProcessor] + official `WavMuxer`
 */
@OptIn(UnstableApi::class)
object PiMuxerFactory {

    enum class OutputContainer(
        val id: String,
        val extension: String,
        val isAudioOnly: Boolean,
        val defaultVideoMime: String?,
        val defaultAudioMime: String,
        val supportsResume: Boolean,
    ) {
        MP4("mp4", "mp4", false, null, MimeTypes.AUDIO_AAC, true),
        FMP4("fmp4", "mp4", false, null, MimeTypes.AUDIO_AAC, false),
        M4A("m4a", "m4a", true, null, MimeTypes.AUDIO_AAC, false),
        AAC("aac", "aac", true, null, MimeTypes.AUDIO_AAC, false),
        OGG("ogg", "ogg", true, null, MimeTypes.AUDIO_OPUS, false),
        WEBM("webm", "webm", false, MimeTypes.VIDEO_VP9, MimeTypes.AUDIO_OPUS, false),
        WAV("wav", "wav", true, null, MimeTypes.AUDIO_RAW, false),
    }

    /**
     * Resolves container strictly from explicit `output.container` or inferred from `output.path` extension.
     */
    fun resolveContainer(rawContainer: String?, outputPath: String?): OutputContainer {
        val explicit = rawContainer?.trim()?.lowercase(Locale.US).orEmpty()
        if (explicit.isNotEmpty()) {
            return when (explicit) {
                "mp4" -> OutputContainer.MP4
                "fmp4", "fragmented_mp4" -> OutputContainer.FMP4
                "m4a" -> OutputContainer.M4A
                "aac", "adts" -> OutputContainer.AAC
                "ogg", "opus" -> OutputContainer.OGG
                "webm" -> OutputContainer.WEBM
                "wav", "pcm" -> OutputContainer.WAV
                else -> throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "output.container 不支持：'$rawContainer'（支持 mp4 / fmp4 / m4a / aac / ogg / webm / wav）。",
                    ),
                )
            }
        }
        val ext = outputPath?.trim()?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
        return when (ext) {
            "m4a" -> OutputContainer.M4A
            "aac" -> OutputContainer.AAC
            "ogg", "opus" -> OutputContainer.OGG
            "webm" -> OutputContainer.WEBM
            "wav" -> OutputContainer.WAV
            else -> OutputContainer.MP4
        }
    }

    /**
     * Validates & resolves effective video/audio MIME overrides for [container] per Media3 1.11.1's
     * real muxer MIME constraints.
     */
    fun resolveEffectiveMimes(
        container: OutputContainer,
        requestedVideoMime: String?,
        requestedAudioMime: String?,
    ): Pair<String?, String?> {
        return when (container) {
            OutputContainer.MP4, OutputContainer.FMP4 -> requestedVideoMime to requestedAudioMime
            OutputContainer.M4A -> null to (requestedAudioMime ?: MimeTypes.AUDIO_AAC)
            OutputContainer.AAC -> {
                if (requestedAudioMime != null && requestedAudioMime != MimeTypes.AUDIO_AAC) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "aac 容器仅支持 AAC 音频编码。"),
                    )
                }
                null to MimeTypes.AUDIO_AAC
            }
            OutputContainer.OGG -> {
                if (requestedAudioMime != null &&
                    requestedAudioMime != MimeTypes.AUDIO_OPUS &&
                    requestedAudioMime != MimeTypes.AUDIO_VORBIS
                ) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "ogg 容器仅支持 Opus / Vorbis 音频编码。"),
                    )
                }
                null to (requestedAudioMime ?: MimeTypes.AUDIO_OPUS)
            }
            OutputContainer.WEBM -> {
                val vid = requestedVideoMime ?: MimeTypes.VIDEO_VP9
                if (vid != MimeTypes.VIDEO_VP9 && vid != MimeTypes.VIDEO_VP8) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "webm 容器仅支持 vp9 / vp8 视频编码（收到：$vid）。"),
                    )
                }
                val aud = requestedAudioMime ?: MimeTypes.AUDIO_OPUS
                if (aud != MimeTypes.AUDIO_OPUS && aud != MimeTypes.AUDIO_VORBIS) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "webm 容器仅支持 opus / vorbis 音频编码（收到：$aud）。"),
                    )
                }
                vid to aud
            }
            OutputContainer.WAV -> null to null
        }
    }

    /**
     * Creates the official Media3 [Muxer.Factory] for any Transformer-backed container (all except `wav`).
     */
    fun createTransformerMuxerFactory(container: OutputContainer): Muxer.Factory = when (container) {
        OutputContainer.MP4, OutputContainer.M4A ->
            InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(true)
        OutputContainer.FMP4 ->
            InAppFragmentedMp4Muxer.Factory()
        OutputContainer.AAC -> AacMuxerFactory()
        OutputContainer.OGG -> OggMuxerFactory()
        OutputContainer.WEBM -> WebmMuxerFactory()
        OutputContainer.WAV ->
            throw IllegalStateException("WAV export uses ExperimentalAnalyzerModeFactory + WavSinkAudioProcessor")
    }

    /** Wraps [AacMuxer] and ignores metadata entries (official AacMuxer throws UnsupportedOperationException). */
    private class AacMuxerFactory : Muxer.Factory {
        override fun create(path: String): Muxer {
            val fos = FileOutputStream(path)
            return try {
                MetadataSafeMuxer(AacMuxer(fos), fos)
            } catch (err: Throwable) {
                runCatching { fos.close() }
                throw err
            }
        }

        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> =
            if (trackType == C.TRACK_TYPE_AUDIO) ImmutableList.of(MimeTypes.AUDIO_AAC) else ImmutableList.of()
    }

    private class OggMuxerFactory : Muxer.Factory {
        override fun create(path: String): Muxer {
            val fos = FileOutputStream(path)
            return try {
                val delegate = OggMuxer.Builder(fos.channel).setVendorString("pi-android").build()
                MetadataSafeMuxer(delegate, fos)
            } catch (err: Throwable) {
                runCatching { fos.close() }
                throw err
            }
        }

        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> =
            if (trackType == C.TRACK_TYPE_AUDIO) {
                ImmutableList.of(MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_VORBIS)
            } else {
                ImmutableList.of()
            }
    }

    private class WebmMuxerFactory : Muxer.Factory {
        override fun create(path: String): Muxer {
            val fos = FileOutputStream(path)
            return try {
                val delegate = WebmMuxer.Builder(FileOutputStreamSeekableMuxerOutput(fos)).build()
                MetadataSafeMuxer(delegate, fos)
            } catch (err: Throwable) {
                runCatching { fos.close() }
                throw err
            }
        }

        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> = when (trackType) {
            C.TRACK_TYPE_VIDEO -> ImmutableList.of(MimeTypes.VIDEO_VP9, MimeTypes.VIDEO_VP8)
            C.TRACK_TYPE_AUDIO -> ImmutableList.of(MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_VORBIS)
            else -> ImmutableList.of()
        }
    }

    private class MetadataSafeMuxer(
        private val delegate: Muxer,
        private val underlyingStream: java.io.Closeable,
    ) : Muxer {
        private var closed = false

        override fun addTrack(format: Format): Int = delegate.addTrack(format)
        override fun writeSampleData(trackId: Int, data: ByteBuffer, bufferInfo: BufferInfo) =
            delegate.writeSampleData(trackId, data, bufferInfo)
        override fun addMetadataEntry(metadataEntry: Metadata.Entry) {
            runCatching { delegate.addMetadataEntry(metadataEntry) }
        }
        override fun close() {
            if (closed) return
            closed = true
            try {
                delegate.close()
            } finally {
                runCatching { underlyingStream.close() }
            }
        }
    }
}
