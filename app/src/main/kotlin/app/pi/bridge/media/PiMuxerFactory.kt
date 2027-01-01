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
     * Checks whether the current Android device exposes at least one encoder for [mime].
     * Returns `null` in pure-JVM host unit tests where `MediaCodecList` is not mocked.
     */
    internal fun isEncoderAvailableOnDevice(mime: String): Boolean? {
        return try {
            val codecs = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
            codecs.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Checks whether the device exposes at least one hardware-accelerated encoder for [mime]
     * (excluding `c2.android.*` / `OMX.google.*` software encoders so auto-inheritance never
     * silently drops a render onto a 2-5 fps CPU encoder).
     * Returns `null` in pure-JVM host unit tests where `MediaCodecList` is not mocked.
     */
    internal fun isHardwareEncoderAvailableOnDevice(mime: String): Boolean? {
        return try {
            val codecs = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
            codecs.any { info ->
                if (!info.isEncoder) return@any false
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) return@any false
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    info.isHardwareAccelerated
                } else {
                    val low = info.name.lowercase(Locale.US)
                    !low.startsWith("omx.google.") && !low.startsWith("c2.android.")
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun requireDeviceEncoder(mime: String, containerId: String, fallbackHint: String) {
        if (isEncoderAvailableOnDevice(mime) == false) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "当前设备不支持 $mime 硬件/软件编码，无法输出 $containerId 容器（建议改用 $fallbackHint）。",
                ),
            )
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
                val aud = requestedAudioMime ?: MimeTypes.AUDIO_OPUS
                requireDeviceEncoder(aud, "ogg", "m4a / aac / wav")
                null to aud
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
                requireDeviceEncoder(vid, "webm", "mp4")
                requireDeviceEncoder(aud, "webm", "mp4")
                vid to aud
            }
            OutputContainer.WAV -> null to null
        }
    }

    /**
     * Creates the official Media3 [Muxer.Factory] for any Transformer-backed container (all except `wav`).
     * On lossless MP4 passthrough, return [InAppMp4Muxer.Factory] directly because transmux preserves
     * source `colr` atoms verbatim and Media3 requires `InAppMp4Muxer.Factory` for edit-list trim checks.
     */
    fun createTransformerMuxerFactory(
        container: OutputContainer,
        isPassthrough: Boolean = false,
    ): Muxer.Factory = when (container) {
        OutputContainer.MP4 -> if (isPassthrough) {
            InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(true)
        } else {
            FormatSanitizingMuxerFactory(
                delegate = InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(true),
                formatSanitizer = ::sanitizeMp4TrackFormat,
            )
        }
        OutputContainer.M4A ->
            InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(false)
        OutputContainer.FMP4 ->
            FormatSanitizingMuxerFactory(
                delegate = InAppFragmentedMp4Muxer.Factory(),
                formatSanitizer = ::sanitizeMp4TrackFormat,
            )
        OutputContainer.AAC -> AacMuxerFactory()
        OutputContainer.OGG -> OggMuxerFactory()
        OutputContainer.WEBM -> WebmMuxerFactory()
        OutputContainer.WAV ->
            throw IllegalStateException("WAV export uses ExperimentalAnalyzerModeFactory + WavSinkAudioProcessor")
    }

    private fun buildSafeColorInfo(ci: androidx.media3.common.ColorInfo?): androidx.media3.common.ColorInfo {
        val transfer = if (ci == null || ci.colorTransfer == Format.NO_VALUE) {
            C.COLOR_TRANSFER_SDR
        } else {
            ci.colorTransfer
        }
        val isHdr = transfer == C.COLOR_TRANSFER_HLG || transfer == C.COLOR_TRANSFER_ST2084
        val space = if (ci == null || ci.colorSpace == Format.NO_VALUE) {
            if (isHdr) C.COLOR_SPACE_BT2020 else C.COLOR_SPACE_BT709
        } else {
            ci.colorSpace
        }
        val range = if (ci == null || ci.colorRange == Format.NO_VALUE) {
            C.COLOR_RANGE_LIMITED
        } else {
            ci.colorRange
        }
        val defaultBitdepth = if (isHdr) 10 else 8
        val lumaBitdepth = if (ci != null && ci.lumaBitdepth != Format.NO_VALUE) ci.lumaBitdepth else defaultBitdepth
        val chromaBitdepth = if (ci != null && ci.chromaBitdepth != Format.NO_VALUE) ci.chromaBitdepth else defaultBitdepth
        return androidx.media3.common.ColorInfo.Builder()
            .setColorSpace(space)
            .setColorRange(range)
            .setColorTransfer(transfer)
            .setHdrStaticInfo(ci?.hdrStaticInfo)
            .setLumaBitdepth(lumaBitdepth)
            .setChromaBitdepth(chromaBitdepth)
            .build()
    }

    /**
     * Ensures MP4 video tracks always write explicit BT.709 (SDR) or BT.2020 (HDR) `colr` atom
     * metadata and valid luma/chroma bitdepths so decoders never misinterpret RGB-to-YUV matrices.
     */
    internal fun sanitizeMp4TrackFormat(format: Format): Format {
        val mime = format.sampleMimeType ?: return format
        if (!mime.startsWith("video/")) return format
        val ci = format.colorInfo
        if (ci != null &&
            ci.colorSpace != Format.NO_VALUE &&
            ci.colorRange != Format.NO_VALUE &&
            ci.colorTransfer != Format.NO_VALUE &&
            ci.lumaBitdepth != Format.NO_VALUE &&
            ci.chromaBitdepth != Format.NO_VALUE
        ) {
            return format
        }
        return format.buildUpon().setColorInfo(buildSafeColorInfo(ci)).build()
    }

    private class FormatSanitizingMuxerFactory(
        private val delegate: Muxer.Factory,
        private val formatSanitizer: (Format) -> Format,
    ) : Muxer.Factory {
        override fun create(path: String): Muxer {
            val raw = delegate.create(path)
            return object : Muxer {
                override fun addTrack(format: Format): Int = raw.addTrack(formatSanitizer(format))
                override fun writeSampleData(trackId: Int, data: ByteBuffer, bufferInfo: BufferInfo) =
                    raw.writeSampleData(trackId, data, bufferInfo)
                override fun addMetadataEntry(metadataEntry: Metadata.Entry) =
                    raw.addMetadataEntry(metadataEntry)
                override fun close() = raw.close()
            }
        }

        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> =
            delegate.getSupportedSampleMimeTypes(trackType)

        override fun supportsWritingNegativeTimestampsInEditList(): Boolean =
            delegate.supportsWritingNegativeTimestampsInEditList()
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

    /**
     * Synthesizes an RFC 7845 §5.1 compliant `OpusHead` packet:
     *  - 1..2 channels: 19-byte channel mapping family 0 header.
     *  - 3..8 channels: 21 + channels byte channel mapping family 1 (Vorbis channel order) header.
     */
    internal fun buildOpusHead(channels: Int, sampleRate: Int): ByteArray {
        require(channels in 1..8) { "Opus WebM 仅支持 1..8 声道（收到：$channels）" }
        val mappingFamily = if (channels <= 2) 0 else 1
        val headerSize = if (mappingFamily == 0) 19 else 21 + channels
        val opusHead = ByteArray(headerSize)
        opusHead[0] = 'O'.code.toByte()
        opusHead[1] = 'p'.code.toByte()
        opusHead[2] = 'u'.code.toByte()
        opusHead[3] = 's'.code.toByte()
        opusHead[4] = 'H'.code.toByte()
        opusHead[5] = 'e'.code.toByte()
        opusHead[6] = 'a'.code.toByte()
        opusHead[7] = 'd'.code.toByte()
        opusHead[8] = 1 // version
        opusHead[9] = channels.toByte()
        // pre-skip = 312 samples (little-endian uint16)
        opusHead[10] = (312 and 0xFF).toByte()
        opusHead[11] = ((312 ushr 8) and 0xFF).toByte()
        // input sample rate (little-endian uint32)
        opusHead[12] = (sampleRate and 0xFF).toByte()
        opusHead[13] = ((sampleRate ushr 8) and 0xFF).toByte()
        opusHead[14] = ((sampleRate ushr 16) and 0xFF).toByte()
        opusHead[15] = ((sampleRate ushr 24) and 0xFF).toByte()
        // output gain = 0 (bytes 16..17)
        opusHead[18] = mappingFamily.toByte()
        if (mappingFamily == 1) {
            val (streams, coupled, map) = when (channels) {
                3 -> Triple(2, 1, byteArrayOf(0, 2, 1))
                4 -> Triple(2, 2, byteArrayOf(0, 1, 2, 3))
                5 -> Triple(3, 2, byteArrayOf(0, 4, 1, 2, 3))
                6 -> Triple(4, 2, byteArrayOf(0, 4, 1, 2, 3, 5))
                7 -> Triple(4, 3, byteArrayOf(0, 4, 1, 2, 3, 5, 6))
                else -> Triple(5, 3, byteArrayOf(0, 6, 1, 2, 3, 4, 5, 7))
            }
            opusHead[19] = streams.toByte()
            opusHead[20] = coupled.toByte()
            map.copyInto(opusHead, destinationOffset = 21)
        }
        return opusHead
    }

    /**
     * Normalizes a track [Format] before passing it to Media3 `WebmMuxer.addTrack(format)`:
     *  1. `WebmElements.getCommonTrackEntry()` asserts `Preconditions.checkNotNull(format.language)`
     *     — MediaCodec transcoded tracks have `language == null`, which otherwise throws an NPE on
     *     the very first sample write. Default missing/blank language to ISO-639-2 `"und"`.
     *  2. `WebmElements.createAudioTrackEntryElement()` reads `initializationData[0]` for Opus
     *     tracks; synthesize a standard RFC 7845 `OpusHead` packet if missing.
     *  3. `WebmElements.createColorElement()` writes `colorRange` / `colorSpace` / `colorTransfer`
     *     directly as unsigned EBML integers; fill valid HDR/SDR defaults whenever any field is unset
     *     (`Format.NO_VALUE == -1`).
     */
    internal fun sanitizeWebmTrackFormat(format: Format): Format {
        val builder = format.buildUpon()
        var changed = false

        if (format.language.isNullOrBlank()) {
            builder.setLanguage("und")
            changed = true
        }

        if (format.sampleMimeType == MimeTypes.AUDIO_OPUS && format.initializationData.isEmpty()) {
            val channels = if (format.channelCount > 0) format.channelCount else 2
            val sampleRate = if (format.sampleRate > 0) format.sampleRate else 48_000
            builder.setInitializationData(listOf(buildOpusHead(channels, sampleRate)))
            changed = true
        }

        val ci = format.colorInfo
        if (ci != null) {
            val needsFix = ci.colorSpace == Format.NO_VALUE ||
                ci.colorRange == Format.NO_VALUE ||
                ci.colorTransfer == Format.NO_VALUE ||
                ci.lumaBitdepth == Format.NO_VALUE ||
                ci.chromaBitdepth == Format.NO_VALUE
            if (needsFix) {
                builder.setColorInfo(buildSafeColorInfo(ci))
                changed = true
            }
        }

        return if (changed) builder.build() else format
    }

    private class WebmMuxerFactory : Muxer.Factory {
        override fun create(path: String): Muxer {
            val fos = FileOutputStream(path)
            return try {
                val delegate = WebmMuxer.Builder(FileOutputStreamSeekableMuxerOutput(fos)).build()
                MetadataSafeMuxer(delegate, fos, formatSanitizer = ::sanitizeWebmTrackFormat)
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
        private val formatSanitizer: ((Format) -> Format)? = null,
    ) : Muxer {
        private var closed = false

        override fun addTrack(format: Format): Int =
            delegate.addTrack(formatSanitizer?.invoke(format) ?: format)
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
