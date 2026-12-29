package app.pi.film.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Lightweight mobile waveform peak extractor using platform `MediaExtractor` + `MediaCodec`.
 *
 * Samples compressed audio clips into compact normalized peak arrays (64–128 buckets) with
 * a bounded LRU cache hooked into `PiMemoryTrimmer`, rendering crisp timelines on phones
 * without holding decoded PCM in memory.
 */
object FilmWaveformExtractor {

    private val peakCache = object : LruCache<String, FloatArray>(64) {}

    fun clearCache() {
        peakCache.evictAll()
    }

    fun extractPeaks(file: File, buckets: Int = 72): FloatArray? {
        if (!file.isFile) return null
        val key = "${file.absolutePath}@${file.length()}_${file.lastModified()}_$buckets"
        peakCache.get(key)?.let { return it }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else 10_000_000L
            extractor.selectTrack(trackIndex)

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val peaks = FloatArray(buckets)
            val info = MediaCodec.BufferInfo()
            var sawEos = false
            var maxPeak = 0.01f
            var samplesSeen = 0
            val maxSamplesPerTrack = 1_200_000 // ~25s @ 48kHz cap for fast mobile UI preview

            while (!sawEos && samplesSeen < maxSamplesPerTrack) {
                val inIdx = dec.dequeueInputBuffer(5_000L)
                if (inIdx >= 0) {
                    val buf = dec.getInputBuffer(inIdx) ?: continue
                    val read = extractor.readSampleData(buf, 0)
                    if (read < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawEos = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                var outIdx = dec.dequeueOutputBuffer(info, 5_000L)
                while (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawEos = true
                    val outBuf = dec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size >= 2) {
                        val bucket = ((info.presentationTimeUs.toDouble() / durationUs.coerceAtLeast(1L)) * buckets)
                            .toInt().coerceIn(0, buckets - 1)
                        val shortCount = info.size / 2
                        val step = max(1, shortCount / 32)
                        var localMax = peaks[bucket]
                        var s = 0
                        while (s < shortCount) {
                            val amp = abs(outBuf.getShort(info.offset + s * 2).toInt()) / 32768f
                            if (amp > localMax) localMax = amp
                            s += step
                        }
                        peaks[bucket] = localMax
                        if (localMax > maxPeak) maxPeak = localMax
                        samplesSeen += shortCount
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    outIdx = dec.dequeueOutputBuffer(info, 0L)
                }
            }
            for (i in peaks.indices) peaks[i] = (peaks[i] / maxPeak).coerceIn(0.05f, 1f)
            peakCache.put(key, peaks)
            peaks
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
