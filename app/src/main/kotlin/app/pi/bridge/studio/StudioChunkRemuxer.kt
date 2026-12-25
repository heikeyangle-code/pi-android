package app.pi.bridge.studio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.max

/**
 * Zero-reencode MP4 chunk concatenator and video+audio fast muxer built on Android's native
 * [MediaExtractor] + [MediaMuxer].
 *
 * Used by both:
 * 1. Parallel real-footage hardware transcoding (stitching 2 hardware-encoded MP4 segments).
 * 2. Parallel 1-pass direct HTML rendering (stitching 2–3 worker chunk MP4s + optional audio).
 *
 * Guarantees strictly monotonic per-track PTS across chunk boundaries and validates track MIME
 * and resolution compatibility before muxing so malformed joins can never occur.
 */
internal object StudioChunkRemuxer {

    private const val SAMPLE_BUF_BYTES = 2 * 1024 * 1024

    internal data class TrackCompatibility(
        val compatible: Boolean,
        val reason: String,
    )

    private fun extractCsdBytes(fmt: MediaFormat, key: String): ByteArray? {
        val bb = runCatching { fmt.getByteBuffer(key) }.getOrNull() ?: return null
        val dup = bb.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    internal fun checkTrackFormatsCompatible(
        refMime: String?,
        refWidth: Int,
        refHeight: Int,
        otherMime: String?,
        otherWidth: Int,
        otherHeight: Int,
        refCsd0: ByteArray? = null,
        otherCsd0: ByteArray? = null,
        refCsd1: ByteArray? = null,
        otherCsd1: ByteArray? = null,
        refCsd2: ByteArray? = null,
        otherCsd2: ByteArray? = null,
    ): TrackCompatibility {
        if (refMime.isNullOrBlank() || !refMime.equals(otherMime, ignoreCase = true)) {
            return TrackCompatibility(false, "mime_mismatch:$refMime!=$otherMime")
        }
        if (refWidth != otherWidth || refHeight != otherHeight) {
            return TrackCompatibility(false, "size_mismatch:${refWidth}x${refHeight}!=${otherWidth}x${otherHeight}")
        }
        if (refCsd0 != null || otherCsd0 != null) {
            if (refCsd0 == null || otherCsd0 == null || !refCsd0.contentEquals(otherCsd0)) {
                return TrackCompatibility(false, "csd0_mismatch")
            }
        }
        if (refCsd1 != null || otherCsd1 != null) {
            if (refCsd1 == null || otherCsd1 == null || !refCsd1.contentEquals(otherCsd1)) {
                return TrackCompatibility(false, "csd1_mismatch")
            }
        }
        if (refCsd2 != null || otherCsd2 != null) {
            if (refCsd2 == null || otherCsd2 == null || !refCsd2.contentEquals(otherCsd2)) {
                return TrackCompatibility(false, "csd2_mismatch")
            }
        }
        return TrackCompatibility(true, "ok")
    }

    /**
     * Computes the next strictly monotonic presentation timestamp in microseconds for a sample
     * belonging to a concatenated chunk, given the chunk's base [offsetUs], raw [sampleTimeUs],
     * the chunk's [chunkMinPtsUs], and the [lastWrittenPtsUs] written to the muxer so far.
     */
    internal fun computeMonotonicSampleTimeUs(
        offsetUs: Long,
        sampleTimeUs: Long,
        chunkMinPtsUs: Long,
        lastWrittenPtsUs: Long,
        minStepUs: Long = 1L,
    ): Long {
        val shifted = offsetUs + (sampleTimeUs - chunkMinPtsUs).coerceAtLeast(0L)
        return if (lastWrittenPtsUs == Long.MIN_VALUE) {
            shifted.coerceAtLeast(0L)
        } else {
            max(shifted, lastWrittenPtsUs + minStepUs.coerceAtLeast(1L))
        }
    }

    /**
     * Losslessly concatenates ordered MP4 [videoChunks] (with optional embedded audio tracks, OR an
     * external pre-rendered [externalAudioFile] whose audio track replaces/supplies audio) into
     * [outputFile] with zero re-encoding.
     */
    fun concatMp4Chunks(
        videoChunks: List<File>,
        outputFile: File,
        externalAudioFile: File? = null,
        fpsHint: Int = 30,
    ) {
        require(videoChunks.isNotEmpty()) { "videoChunks must not be empty" }
        val tmpFile = File(outputFile.parentFile ?: File("."), "${outputFile.name}.remux.${System.nanoTime()}.tmp")
        val safeFps = fpsHint.coerceIn(1, 120)
        val defaultFrameDurUs = (1_000_000L / safeFps).coerceAtLeast(1_000L)

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val firstExt = MediaExtractor()
            var refVideoFormat: MediaFormat? = null
            var refAudioFormat: MediaFormat? = null
            var refRotation = 0
            try {
                firstExt.setDataSource(videoChunks[0].absolutePath)
                for (i in 0 until firstExt.trackCount) {
                    val fmt = firstExt.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                    if (mime.startsWith("video/") && refVideoFormat == null) {
                        refVideoFormat = fmt
                        if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                            refRotation = runCatching { fmt.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
                        }
                    } else if (mime.startsWith("audio/") && refAudioFormat == null && externalAudioFile == null) {
                        refAudioFormat = fmt
                    }
                }
            } finally {
                runCatching { firstExt.release() }
            }

            val videoFmt = refVideoFormat
                ?: throw IllegalStateException("First chunk contains no video track: ${videoChunks[0].name}")

            var extAudioExtractor: MediaExtractor? = null
            var extAudioTrackIdx = -1
            if (externalAudioFile != null && externalAudioFile.isFile && externalAudioFile.length() > 0L) {
                val aExt = MediaExtractor()
                aExt.setDataSource(externalAudioFile.absolutePath)
                for (i in 0 until aExt.trackCount) {
                    val fmt = aExt.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                    if (mime.startsWith("audio/")) {
                        refAudioFormat = fmt
                        extAudioTrackIdx = i
                        break
                    }
                }
                if (extAudioTrackIdx >= 0) {
                    extAudioExtractor = aExt
                } else {
                    runCatching { aExt.release() }
                }
            }

            try {
                muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                if (refRotation != 0) {
                    muxer.setOrientationHint(refRotation)
                }
                val outVideoTrack = muxer.addTrack(videoFmt)
                val outAudioTrack = refAudioFormat?.let { muxer.addTrack(it) } ?: -1
                muxer.start()
                muxerStarted = true

                val refMime = videoFmt.getString(MediaFormat.KEY_MIME)
                val refW = if (videoFmt.containsKey(MediaFormat.KEY_WIDTH)) videoFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                val refH = if (videoFmt.containsKey(MediaFormat.KEY_HEIGHT)) videoFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                val refCsd0 = extractCsdBytes(videoFmt, "csd-0")
                val refCsd1 = extractCsdBytes(videoFmt, "csd-1")
                val refCsd2 = extractCsdBytes(videoFmt, "csd-2")

                val buf = ByteBuffer.allocateDirect(SAMPLE_BUF_BYTES)
                val info = MediaCodec.BufferInfo()
                var videoOffsetUs = 0L
                var lastVideoPtsUs = Long.MIN_VALUE
                var audioOffsetUs = 0L
                var lastAudioPtsUs = Long.MIN_VALUE

                for ((chunkIdx, chunkFile) in videoChunks.withIndex()) {
                    val ext = MediaExtractor()
                    try {
                        ext.setDataSource(chunkFile.absolutePath)
                        var vIdx = -1
                        var aIdx = -1
                        var vChunkDurUs = 0L
                        var aChunkDurUs = 0L
                        for (i in 0 until ext.trackCount) {
                            val fmt = ext.getTrackFormat(i)
                            val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                            if (mime.startsWith("video/") && vIdx < 0) {
                                val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                                val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                                val compat = checkTrackFormatsCompatible(
                                    refMime = refMime,
                                    refWidth = refW,
                                    refHeight = refH,
                                    otherMime = mime,
                                    otherWidth = w,
                                    otherHeight = h,
                                    refCsd0 = refCsd0,
                                    otherCsd0 = extractCsdBytes(fmt, "csd-0"),
                                    refCsd1 = refCsd1,
                                    otherCsd1 = extractCsdBytes(fmt, "csd-1"),
                                    refCsd2 = refCsd2,
                                    otherCsd2 = extractCsdBytes(fmt, "csd-2"),
                                )
                                if (!compat.compatible) {
                                    throw IllegalStateException("Chunk $chunkIdx incompatible video track (${compat.reason})")
                                }
                                vIdx = i
                                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                    vChunkDurUs = runCatching { fmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                                }
                            } else if (mime.startsWith("audio/") && aIdx < 0 && externalAudioFile == null && outAudioTrack >= 0) {
                                aIdx = i
                                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                                    aChunkDurUs = runCatching { fmt.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                                }
                            }
                        }

                        if (vIdx >= 0) {
                            ext.selectTrack(vIdx)
                            var minPts = Long.MAX_VALUE
                            var maxLocalPts = 0L
                            var prevRawPts = Long.MIN_VALUE
                            var lastDeltaUs = defaultFrameDurUs
                            while (true) {
                                buf.clear()
                                val size = ext.readSampleData(buf, 0)
                                if (size < 0) break
                                val rawPts = ext.sampleTime.coerceAtLeast(0L)
                                if (minPts == Long.MAX_VALUE) minPts = rawPts
                                if (prevRawPts != Long.MIN_VALUE && rawPts > prevRawPts) {
                                    lastDeltaUs = (rawPts - prevRawPts).coerceIn(1_000L, 200_000L)
                                }
                                prevRawPts = rawPts
                                maxLocalPts = max(maxLocalPts, rawPts - minPts)
                                val outPts = computeMonotonicSampleTimeUs(
                                    offsetUs = videoOffsetUs,
                                    sampleTimeUs = rawPts,
                                    chunkMinPtsUs = minPts,
                                    lastWrittenPtsUs = lastVideoPtsUs,
                                )
                                info.offset = 0
                                info.size = size
                                info.presentationTimeUs = outPts
                                info.flags = mapExtractorFlags(ext.sampleFlags)
                                muxer.writeSampleData(outVideoTrack, buf, info)
                                lastVideoPtsUs = outPts
                                ext.advance()
                            }
                            ext.unselectTrack(vIdx)
                            val measuredChunkSpan = maxLocalPts + lastDeltaUs
                            videoOffsetUs += max(measuredChunkSpan, vChunkDurUs).coerceAtLeast(defaultFrameDurUs)
                        }

                        if (aIdx >= 0 && outAudioTrack >= 0) {
                            ext.selectTrack(aIdx)
                            var minPts = Long.MAX_VALUE
                            var maxLocalPts = 0L
                            var prevRawPts = Long.MIN_VALUE
                            var lastDeltaUs = 21_333L
                            while (true) {
                                buf.clear()
                                val size = ext.readSampleData(buf, 0)
                                if (size < 0) break
                                val rawPts = ext.sampleTime.coerceAtLeast(0L)
                                if (minPts == Long.MAX_VALUE) minPts = rawPts
                                if (prevRawPts != Long.MIN_VALUE && rawPts > prevRawPts) {
                                    lastDeltaUs = (rawPts - prevRawPts).coerceIn(1_000L, 100_000L)
                                }
                                prevRawPts = rawPts
                                maxLocalPts = max(maxLocalPts, rawPts - minPts)
                                val outPts = computeMonotonicSampleTimeUs(
                                    offsetUs = audioOffsetUs,
                                    sampleTimeUs = rawPts,
                                    chunkMinPtsUs = minPts,
                                    lastWrittenPtsUs = lastAudioPtsUs,
                                )
                                info.offset = 0
                                info.size = size
                                info.presentationTimeUs = outPts
                                info.flags = mapExtractorFlags(ext.sampleFlags)
                                muxer.writeSampleData(outAudioTrack, buf, info)
                                lastAudioPtsUs = outPts
                                ext.advance()
                            }
                            ext.unselectTrack(aIdx)
                            val measuredChunkSpan = maxLocalPts + lastDeltaUs
                            audioOffsetUs += max(measuredChunkSpan, aChunkDurUs).coerceAtLeast(1_000L)
                        }
                    } finally {
                        runCatching { ext.release() }
                    }
                }

                if (extAudioExtractor != null && extAudioTrackIdx >= 0 && outAudioTrack >= 0) {
                    extAudioExtractor.selectTrack(extAudioTrackIdx)
                    var minPts = Long.MAX_VALUE
                    while (true) {
                        buf.clear()
                        val size = extAudioExtractor.readSampleData(buf, 0)
                        if (size < 0) break
                        val rawPts = extAudioExtractor.sampleTime.coerceAtLeast(0L)
                        if (minPts == Long.MAX_VALUE) minPts = rawPts
                        val outPts = computeMonotonicSampleTimeUs(
                            offsetUs = 0L,
                            sampleTimeUs = rawPts,
                            chunkMinPtsUs = minPts,
                            lastWrittenPtsUs = lastAudioPtsUs,
                        )
                        if (videoOffsetUs > 0L && outPts > videoOffsetUs + 50_000L) break
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = outPts
                        info.flags = mapExtractorFlags(extAudioExtractor.sampleFlags)
                        muxer.writeSampleData(outAudioTrack, buf, info)
                        lastAudioPtsUs = outPts
                        extAudioExtractor.advance()
                    }
                }
            } finally {
                runCatching { extAudioExtractor?.release() }
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            if (!tmpFile.renameTo(outputFile)) {
                tmpFile.copyTo(outputFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            throw t
        }
    }

    private fun mapExtractorFlags(sampleFlags: Int): Int {
        var flags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return flags
    }
}
