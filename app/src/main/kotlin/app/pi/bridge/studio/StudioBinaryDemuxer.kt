package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Native Android `MediaExtractor` binary packet demuxer feeding Chromium WebCodecs `VideoDecoder`
 * on Chromium's background IO thread (`shouldInterceptRequest`) with zero Base64 overhead and
 * zero UI-thread contention.
 *
 * Wire format for `/__pi_demux/<sessionId>/<clipId>/chunks`:
 *  - Header (8 bytes, little-endian):
 *      - `magic: uint32` = `0x50494348` ("PICH")
 *      - `count: uint16` = sample count in this batch
 *      - `flags: uint16` = bit 0 (`BATCH_FLAG_EOF`)
 *  - Repeated `count` times:
 *      - `ptsUs: int64` (signed little-endian presentation timestamp in microseconds)
 *      - `sampleFlags: uint32` (bit 0 = `SAMPLE_FLAG_KEY`, bit 1 = `SAMPLE_FLAG_CONFIG_PREPENDED`)
 *      - `payloadLen: uint32`
 *      - `payload: byte[payloadLen]`
 */
internal object StudioBinaryDemuxer {

    internal const val DEMUX_ROUTE_PREFIX = "/__pi_demux/"
    internal const val BATCH_MAGIC = 0x50494348 // "PICH"
    internal const val BATCH_FLAG_EOF = 1
    internal const val WIRE_SAMPLE_FLAG_KEY = 1
    internal const val WIRE_SAMPLE_FLAG_CONFIG_PREPENDED = 2

    private val sessionSeq = AtomicLong(1L)

    internal data class W3cColorSpace(
        val primaries: String?,
        val transfer: String?,
        val matrix: String?,
        val fullRange: Boolean?,
    )

    internal data class DemuxSample(
        val ptsUs: Long,
        val isKey: Boolean,
        val configPrepended: Boolean,
        val payload: ByteArray,
    )

    internal fun nextSessionId(): String =
        "s${System.currentTimeMillis()}_${sessionSeq.incrementAndGet()}"

    /**
     * Maps Android `MediaFormat.COLOR_*` integers to W3C WebCodecs `VideoColorSpaceInit` tokens.
     */
    internal fun mapColorSpaceToW3c(
        colorStandard: Int,
        colorTransfer: Int,
        colorRange: Int,
    ): W3cColorSpace {
        val primaries: String?
        val matrix: String?
        when (colorStandard) {
            1 -> { // MediaFormat.COLOR_STANDARD_BT709
                primaries = "bt709"
                matrix = "bt709"
            }
            2 -> { // MediaFormat.COLOR_STANDARD_BT601_PAL
                primaries = "bt470bg"
                matrix = "bt470bg"
            }
            4 -> { // MediaFormat.COLOR_STANDARD_BT601_NTSC
                primaries = "smpte170m"
                matrix = "smpte170m"
            }
            6 -> { // MediaFormat.COLOR_STANDARD_BT2020
                primaries = "bt2020"
                matrix = "bt2020-ncl"
            }
            else -> {
                primaries = null
                matrix = null
            }
        }
        val transfer: String? = when (colorTransfer) {
            1 -> "linear" // MediaFormat.COLOR_TRANSFER_LINEAR
            3 -> if (colorStandard == 4 || colorStandard == 2) "smpte170m" else "bt709" // COLOR_TRANSFER_SDR_VIDEO
            6 -> "pq" // MediaFormat.COLOR_TRANSFER_ST2084
            7 -> "hlg" // MediaFormat.COLOR_TRANSFER_HLG
            else -> null
        }
        val fullRange: Boolean? = when (colorRange) {
            1 -> true // MediaFormat.COLOR_RANGE_FULL
            2 -> false // MediaFormat.COLOR_RANGE_LIMITED
            else -> null
        }
        return W3cColorSpace(primaries, transfer, matrix, fullRange)
    }

    /**
     * Splits an Annex-B byte stream (`00 00 01` / `00 00 00 01`) into raw NAL payloads (start codes stripped).
     */
    internal fun extractAnnexBNalUnits(data: ByteArray, length: Int = data.size): List<ByteArray> {
        val safeLen = min(length, data.size)
        if (safeLen <= 0) return emptyList()
        val starts = ArrayList<Pair<Int, Int>>(4) // (startCodePos, nalDataStart)
        var i = 0
        while (i < safeLen - 2) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                }
                if (i + 3 < safeLen && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) {
            return listOf(data.copyOf(safeLen))
        }
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val nalStart = starts[idx].second
            val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else safeLen
            if (nalEnd > nalStart) {
                out.add(data.copyOfRange(nalStart, nalEnd))
            }
        }
        return out
    }

    private fun stripEmulationPrevention(src: ByteArray, offset: Int, maxOut: Int): ByteArray {
        val out = ByteArray(maxOut)
        var outLen = 0
        var zeros = 0
        var pos = offset
        while (pos < src.size && outLen < maxOut) {
            val b = src[pos].toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                pos++
                continue
            }
            out[outLen++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
            pos++
        }
        return out.copyOf(outLen)
    }

    /**
     * Parses RFC 6381 `avc1.PPCCLL` codec string from H.264 `csd-0` (Annex-B or raw SPS NAL).
     */
    internal fun parseAvcCodecString(csd0: ByteArray?): String {
        if (csd0 == null || csd0.size < 4) return "avc1.640028"
        val nals = extractAnnexBNalUnits(csd0)
        val sps = nals.firstOrNull { it.size >= 4 && (it[0].toInt() and 0x1F) == 7 } ?: return "avc1.640028"
        val p = sps[1].toInt() and 0xFF
        val c = sps[2].toInt() and 0xFF
        val l = sps[3].toInt() and 0xFF
        return String.format(Locale.US, "avc1.%02X%02X%02X", p, c, l)
    }

    /**
     * Parses ISO/IEC 14496-15 §E.3 `hvc1.<space><profile>.<compatHex>.<tier><level>.<constraints>`
     * from HEVC `csd-0` (Annex-B VPS/SPS/PPS bundle).
     */
    internal fun parseHevcCodecString(csd0: ByteArray?, bitDepthFallback: Int = 8): String {
        val fallback = if (bitDepthFallback >= 10) "hvc1.2.4.L150.90" else "hvc1.1.6.L120.90"
        if (csd0 == null || csd0.size < 16) return fallback
        val nals = extractAnnexBNalUnits(csd0)
        val sps = nals.firstOrNull { it.size >= 15 && ((it[0].toInt() ushr 1) and 0x3F) == 33 } ?: return fallback
        // HEVC NAL header is 2 bytes; RBSP starts at offset 2.
        // Byte 0 of RBSP: vps_id(4) | max_sub_layers_minus1(3) | temporal_id_nesting_flag(1)
        // Bytes 1..12 of RBSP: profile_tier_level (12 bytes = 96 bits)
        val rbsp = stripEmulationPrevention(sps, offset = 2, maxOut = 16)
        if (rbsp.size < 13) return fallback
        val b1 = rbsp[1].toInt() and 0xFF
        val profileSpace = (b1 ushr 6) and 0x03
        val tierFlag = (b1 ushr 5) and 0x01
        val profileIdc = b1 and 0x1F
        val spacePrefix = when (profileSpace) {
            1 -> "A"
            2 -> "B"
            3 -> "C"
            else -> ""
        }
        val compatRaw = ((rbsp[2].toInt() and 0xFF) shl 24) or
            ((rbsp[3].toInt() and 0xFF) shl 16) or
            ((rbsp[4].toInt() and 0xFF) shl 8) or
            (rbsp[5].toInt() and 0xFF)
        val compatRev = Integer.reverse(compatRaw)
        val compatHex = Integer.toHexString(compatRev).uppercase(Locale.US)
        val tierChar = if (tierFlag == 1) 'H' else 'L'
        val levelIdc = rbsp[12].toInt() and 0xFF

        val constraints = IntArray(6) { idx -> rbsp[6 + idx].toInt() and 0xFF }
        var lastNonZero = 5
        while (lastNonZero > 0 && constraints[lastNonZero] == 0) {
            lastNonZero--
        }
        val constraintStr = buildString {
            for (k in 0..lastNonZero) {
                append('.')
                append(String.format(Locale.US, "%02X", constraints[k]))
            }
        }
        return "hvc1.$spacePrefix$profileIdc.$compatHex.$tierChar$levelIdc$constraintStr"
    }

    /**
     * Parses RFC / WebM `vp09.PP.LL.DD` codec string from MediaFormat metadata.
     */
    internal fun parseVp9CodecString(profile: Int, bitDepth: Int): String {
        val pp = when (profile) {
            1 -> 0 // MediaCodecInfo.CodecProfileLevel.VP9Profile0
            2 -> 1 // VP9Profile1
            4 -> 2 // VP9Profile2
            8 -> 3 // VP9Profile3
            4096 -> 2 // VP9Profile2HDR
            8192 -> 3 // VP9Profile3HDR
            else -> if (bitDepth >= 10) 2 else 0
        }
        val dd = if (bitDepth >= 10 || pp >= 2) 10 else 8
        return String.format(Locale.US, "vp09.%02d.41.%02d", pp, dd)
    }

    /**
     * Parses AV1 ISO BMFF `av01.P.LLT.DD` codec string from `csd-0` (`av1C` box).
     */
    internal fun parseAv1CodecString(csd0: ByteArray?, bitDepthFallback: Int = 8): String {
        val fallback = if (bitDepthFallback >= 10) "av01.0.08M.10" else "av01.0.08M.08"
        if (csd0 == null || csd0.size < 4) return fallback
        val b0 = csd0[0].toInt() and 0xFF
        if ((b0 and 0x80) == 0) return fallback
        val b1 = csd0[1].toInt() and 0xFF
        val b2 = csd0[2].toInt() and 0xFF
        val seqProfile = (b1 ushr 5) and 0x07
        val seqLevel = b1 and 0x1F
        val seqTier = if ((b2 and 0x80) != 0) 'H' else 'M'
        val highBitDepth = (b2 and 0x40) != 0
        val twelveBit = (b2 and 0x20) != 0
        val bitDepth = when {
            seqProfile == 2 && highBitDepth && twelveBit -> 12
            highBitDepth -> 10
            else -> 8
        }
        return String.format(Locale.US, "av01.%d.%02d%c.%02d", seqProfile, seqLevel, seqTier, bitDepth)
    }

    internal fun buildWebCodecsCodecString(
        mime: String?,
        csd0: ByteArray?,
        profile: Int = -1,
        bitDepth: Int = 8,
    ): String? = when (mime?.lowercase(Locale.US)) {
        "video/avc" -> parseAvcCodecString(csd0)
        "video/hevc" -> parseHevcCodecString(csd0, bitDepth)
        "video/x-vnd.on2.vp8" -> "vp8"
        "video/x-vnd.on2.vp9" -> parseVp9CodecString(profile, bitDepth)
        "video/av01" -> parseAv1CodecString(csd0, bitDepth)
        else -> null
    }

    /**
     * Builds an ISO 14496-15 `AVCDecoderConfigurationRecord` (`avcC`) from Annex-B `csd-0` (SPS)
     * and `csd-1` (PPS) so WebCodecs can fall back to `avc` description mode if any device rejects `annexb`.
     */
    internal fun buildAvccDescription(csd0: ByteArray?, csd1: ByteArray?): ByteArray? {
        val allNals = ArrayList<ByteArray>(4)
        if (csd0 != null) allNals.addAll(extractAnnexBNalUnits(csd0))
        if (csd1 != null) allNals.addAll(extractAnnexBNalUnits(csd1))
        val spsList = allNals.filter { it.size >= 4 && (it[0].toInt() and 0x1F) == 7 }
        val ppsList = allNals.filter { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
        if (spsList.isEmpty() || ppsList.isEmpty()) return null
        val firstSps = spsList.first()
        val out = ByteArrayOutputStream(32 + spsList.sumOf { it.size + 2 } + ppsList.sumOf { it.size + 2 })
        out.write(1) // configurationVersion
        out.write(firstSps[1].toInt() and 0xFF) // AVCProfileIndication
        out.write(firstSps[2].toInt() and 0xFF) // profile_compatibility
        out.write(firstSps[3].toInt() and 0xFF) // AVCLevelIndication
        out.write(0xFF) // lengthSizeMinusOne = 3 (4-byte NAL lengths)
        out.write(0xE0 or (spsList.size and 0x1F))
        for (sps in spsList.take(31)) {
            out.write((sps.size ushr 8) and 0xFF)
            out.write(sps.size and 0xFF)
            out.write(sps)
        }
        out.write(ppsList.size.coerceAtMost(255))
        for (pps in ppsList.take(255)) {
            out.write((pps.size ushr 8) and 0xFF)
            out.write(pps.size and 0xFF)
            out.write(pps)
        }
        return out.toByteArray()
    }

    /**
     * Converts an Annex-B byte-stream sample to 4-byte big-endian length-prefixed AVCC/HVCC framing.
     */
    internal fun convertAnnexBToLengthPrefixed(data: ByteArray, length: Int = data.size): ByteArray {
        val nals = extractAnnexBNalUnits(data, length)
        if (nals.isEmpty()) return ByteArray(0)
        val total = nals.sumOf { 4 + it.size }
        val out = ByteArray(total)
        var off = 0
        for (nal in nals) {
            val sz = nal.size
            out[off] = ((sz ushr 24) and 0xFF).toByte()
            out[off + 1] = ((sz ushr 16) and 0xFF).toByte()
            out[off + 2] = ((sz ushr 8) and 0xFF).toByte()
            out[off + 3] = (sz and 0xFF).toByte()
            System.arraycopy(nal, 0, out, off + 4, sz)
            off += 4 + sz
        }
        return out
    }

    private fun normalizeAnnexBBlob(raw: ByteArray?): ByteArray {
        if (raw == null || raw.isEmpty()) return ByteArray(0)
        val nals = extractAnnexBNalUnits(raw)
        if (nals.isEmpty()) return ByteArray(0)
        val total = nals.sumOf { 4 + it.size }
        val out = ByteArray(total)
        var off = 0
        for (nal in nals) {
            out[off] = 0
            out[off + 1] = 0
            out[off + 2] = 0
            out[off + 3] = 1
            System.arraycopy(nal, 0, out, off + 4, nal.size)
            off += 4 + nal.size
        }
        return out
    }

    /**
     * Ensures an Annex-B keyframe begins with inline parameter sets (`csd-0` + `csd-1` for AVC,
     * `csd-0` VPS/SPS/PPS for HEVC) so Chromium WebCodecs `VideoDecoder` never fails with missing
     * parameter sets on MP4 streams whose `avcC`/`hvcC` sets live out-of-band.
     */
    internal fun ensureAnnexBKeyFramePrefix(
        mime: String?,
        sample: ByteArray,
        sampleLen: Int,
        csd0: ByteArray?,
        csd1: ByteArray?,
    ): Pair<ByteArray, Boolean> {
        val safeLen = min(sampleLen, sample.size)
        val low = mime?.lowercase(Locale.US).orEmpty()
        if (low != "video/avc" && low != "video/hevc") {
            return sample.copyOf(safeLen) to false
        }
        val nals = extractAnnexBNalUnits(sample, safeLen)
        val hasParamSet = if (low == "video/avc") {
            nals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
        } else {
            nals.any { it.size >= 2 && (((it[0].toInt() ushr 1) and 0x3F) == 33) }
        }
        if (hasParamSet) {
            return sample.copyOf(safeLen) to false
        }
        val p0 = normalizeAnnexBBlob(csd0)
        val p1 = if (low == "video/avc") normalizeAnnexBBlob(csd1) else ByteArray(0)
        if (p0.isEmpty() && p1.isEmpty()) {
            return sample.copyOf(safeLen) to false
        }
        val out = ByteArray(p0.size + p1.size + safeLen)
        var off = 0
        if (p0.isNotEmpty()) {
            System.arraycopy(p0, 0, out, off, p0.size)
            off += p0.size
        }
        if (p1.isNotEmpty()) {
            System.arraycopy(p1, 0, out, off, p1.size)
            off += p1.size
        }
        System.arraycopy(sample, 0, out, off, safeLen)
        return out to true
    }

    /**
     * Packs a list of demuxed compressed video samples into the little-endian binary wire batch.
     */
    internal fun packBinaryChunkBatch(
        samples: List<DemuxSample>,
        isEof: Boolean,
    ): ByteArray {
        val payloadBytes = samples.sumOf { 16 + it.payload.size }
        val buf = ByteBuffer.allocate(8 + payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(BATCH_MAGIC)
        buf.putShort(samples.size.coerceIn(0, 65535).toShort())
        buf.putShort((if (isEof) BATCH_FLAG_EOF else 0).toShort())
        for (s in samples) {
            buf.putLong(s.ptsUs)
            var flags = 0
            if (s.isKey) flags = flags or WIRE_SAMPLE_FLAG_KEY
            if (s.configPrepended) flags = flags or WIRE_SAMPLE_FLAG_CONFIG_PREPENDED
            buf.putInt(flags)
            buf.putInt(s.payload.size)
            buf.put(s.payload)
        }
        return buf.array()
    }

    private fun readByteBufferBytes(fmt: MediaFormat, key: String): ByteArray? = runCatching {
        val buf = fmt.getByteBuffer(key) ?: return@runCatching null
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        arr.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Per-render isolated demux session owned by a single `WebViewOesCompositeEffect` or
     * `captureHtmlStillBatch` lifecycle. Never shared globally across unrelated WebViews.
     */
    internal class StudioDemuxSession(
        context: Context,
        private val baseDir: File?,
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?> = emptyList(),
        private val requestCwd: String? = MediaPathResolver.currentRequestCwd(),
    ) : AutoCloseable {

        private val appContext = context.applicationContext
        val sessionId: String = nextSessionId()
        val routePrefix: String = "$DEMUX_ROUTE_PREFIX$sessionId/"
        private val closed = AtomicBoolean(false)

        private class ClipSlot(
            val clip: StudioTimelineIr.VideoClipIr,
            val probe: StudioSmartPlanner.StreamProbe?,
        ) {
            val lock = Any()
            var resolvedUri: Uri? = null
            var extractor: MediaExtractor? = null
            var retriever: MediaMetadataRetriever? = null
            var videoTrackIndex: Int = -1
            var mime: String? = null
            var codec: String? = null
            var avccDescBase64: String? = null
            var codedWidth: Int = 0
            var codedHeight: Int = 0
            var displayWidth: Int = 0
            var displayHeight: Int = 0
            var rotation: Int = 0
            var fps: Float = 30f
            var durationUs: Long = 0L
            var firstPtsUs: Long = 0L
            var colorSpace: W3cColorSpace = W3cColorSpace(null, null, null, null)
            var csd0: ByteArray? = null
            var csd1: ByteArray? = null
            var readBuf: ByteBuffer? = null
            var configLoaded: Boolean = false
            var isFirstSampleAfterSeek: Boolean = true
            var eofReached: Boolean = false

            fun releaseExtractorLocked() {
                runCatching { extractor?.release() }
                extractor = null
                readBuf = null
                videoTrackIndex = -1
                isFirstSampleAfterSeek = true
                eofReached = false
            }

            fun releaseRetrieverLocked() {
                runCatching { retriever?.release() }
                retriever = null
            }

            fun closeAll() {
                synchronized(lock) {
                    releaseExtractorLocked()
                    releaseRetrieverLocked()
                }
            }
        }

        private val slots = ConcurrentHashMap<String, ClipSlot>()
        private val orderedIds = ArrayList<String>(clips.size)

        init {
            for ((idx, clip) in clips.withIndex()) {
                if (clip.isImage) continue
                val key = clip.id.ifBlank { "video_$idx" }
                slots[key] = ClipSlot(clip = clip, probe = probes.getOrNull(idx))
                orderedIds.add(key)
            }
        }

        fun hasVideoClips(): Boolean = orderedIds.isNotEmpty()

        /**
         * Builds the lightweight JS manifest JSON injected into the unified Chromium host/tile so
         * the WebCodecs driver knows exact timeline windows, trim bounds, and speed curves at t=0.
         */
        fun buildJsClipsManifestJson(): String {
            val arr = JSONArray()
            for (key in orderedIds) {
                val slot = slots[key] ?: continue
                val c = slot.clip
                val p = slot.probe
                val durMs = StudioMedia3Pipeline.effectiveClipDurationMs(c, p)
                val obj = JSONObject()
                    .put("id", key)
                    .put("timelineStartMs", c.timelineStartMs)
                    .put("inMs", c.inMs)
                    .put("outMs", c.outMs ?: JSONObject.NULL)
                    .put("durationMs", durMs)
                    .put("speed", c.speed.toDouble())
                    .put("loop", c.loop)
                    .put("isImage", c.isImage)
                if (p != null && p.valid && p.hasVideo && p.width > 0 && p.height > 0) {
                    val (dw, dh) = StudioMedia3Pipeline.probeDisplayDimensions(p)
                    obj.put("displayWidth", dw)
                    obj.put("displayHeight", dh)
                    obj.put("rotation", ((p.rotation % 360) + 360) % 360)
                    obj.put("sourceDurationMs", p.durationMs)
                }
                if (c.speedSegments.isNotEmpty()) {
                    val segs = JSONArray()
                    for (seg in c.speedSegments) {
                        segs.put(
                            JSONObject()
                                .put("startMs", seg.startMs)
                                .put("endMs", seg.endMs)
                                .put("speed", seg.speed.toDouble()),
                        )
                    }
                    obj.put("speedSegments", segs)
                }
                arr.put(obj)
            }
            return JSONObject()
                .put("basePath", routePrefix)
                .put("clips", arr)
                .toString()
        }

        private fun resolveUriLocked(slot: ClipSlot): Uri {
            slot.resolvedUri?.let { return it }
            val resolved = MediaPathResolver.withRequestCwd(appContext, requestCwd) {
                StudioSmartPlanner.resolveMediaUri(appContext, baseDir, slot.clip.src)
            }
            slot.resolvedUri = resolved
            return resolved
        }

        private fun openExtractorLocked(slot: ClipSlot): MediaExtractor {
            slot.extractor?.let { return it }
            val uri = resolveUriLocked(slot)
            val ext = MediaExtractor()
            try {
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    ext.setDataSource(uri.path!!)
                } else {
                    ext.setDataSource(appContext, uri, null)
                }
                var vTrack = -1
                var vFmt: MediaFormat? = null
                for (i in 0 until ext.trackCount) {
                    val fmt = ext.getTrackFormat(i)
                    val m = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (m.startsWith("video/")) {
                        vTrack = i
                        vFmt = fmt
                        break
                    }
                }
                if (vTrack < 0 || vFmt == null) {
                    throw IllegalStateException("No video track found in ${slot.clip.src}")
                }
                ext.selectTrack(vTrack)
                slot.extractor = ext
                slot.videoTrackIndex = vTrack
                if (!slot.configLoaded) {
                    populateMetadataLocked(slot, vFmt)
                    slot.firstPtsUs = probeFirstPtsUsLocked(ext)
                }
                val maxIn = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    runCatching { vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                } else {
                    0
                }
                val bufCap = max(512 * 1024, maxIn.coerceIn(0, 8 * 1024 * 1024))
                slot.readBuf = ByteBuffer.allocate(bufCap)
                slot.isFirstSampleAfterSeek = true
                slot.eofReached = false
                return ext
            } catch (t: Throwable) {
                runCatching { ext.release() }
                throw t
            }
        }

        /**
         * Metadata-only peek of up to 16 initial samples (without reading payload bytes) to find
         * the track's minimum non-negative presentation timestamp (handles B-frame ctts offsets
         * like 33.3ms / 66.7ms on Android/iOS H.264/HEVC recordings), then rewinds to 0.
         */
        private fun probeFirstPtsUsLocked(ext: MediaExtractor): Long {
            return try {
                ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var minPts = Long.MAX_VALUE
                var count = 0
                while (count < 16) {
                    val ts = ext.sampleTime
                    if (ts < 0L) break
                    if (ts < minPts) minPts = ts
                    count++
                    if (!ext.advance()) break
                }
                ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                if (minPts != Long.MAX_VALUE && minPts > 0L) minPts else 0L
            } catch (_: Throwable) {
                runCatching { ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                0L
            }
        }

        private fun populateMetadataLocked(slot: ClipSlot, fmt: MediaFormat) {
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else (slot.probe?.width ?: 0)
            val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else (slot.probe?.height ?: 0)
            val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                ((fmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
            } else {
                ((slot.probe?.rotation ?: 0) % 360 + 360) % 360
            }
            val dispW = if (rot == 90 || rot == 270) h else w
            val dispH = if (rot == 90 || rot == 270) w else h
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                fmt.getLong(MediaFormat.KEY_DURATION)
            } else {
                (slot.probe?.durationMs ?: 0L) * 1000L
            }
            val fpsVal = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                    ?: runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull()
                    ?: (slot.probe?.frameRate ?: 30f)
            } else {
                slot.probe?.frameRate?.takeIf { it > 0f } ?: 30f
            }
            val profile = if (fmt.containsKey(MediaFormat.KEY_PROFILE)) {
                fmt.getInteger(MediaFormat.KEY_PROFILE)
            } else {
                slot.probe?.profile ?: -1
            }
            val cStd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            } else {
                slot.probe?.colorStandard ?: -1
            }
            val cTrf = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else {
                slot.probe?.colorTransfer ?: -1
            }
            val cRng = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
            } else {
                slot.probe?.colorRange ?: -1
            }
            val csd0 = readByteBufferBytes(fmt, "csd-0")
            val csd1 = readByteBufferBytes(fmt, "csd-1")
            val bitDepth = when {
                cTrf == 6 || cTrf == 7 -> 10
                (slot.probe?.bitDepth ?: 8) >= 10 -> 10
                else -> 8
            }
            slot.mime = mime
            slot.csd0 = csd0
            slot.csd1 = csd1
            slot.codec = buildWebCodecsCodecString(mime, csd0, profile, bitDepth)
            slot.avccDescBase64 = if (mime.equals("video/avc", ignoreCase = true)) {
                buildAvccDescription(csd0, csd1)?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
            } else {
                null
            }
            slot.codedWidth = w
            slot.codedHeight = h
            slot.displayWidth = dispW
            slot.displayHeight = dispH
            slot.rotation = rot
            slot.fps = if (fpsVal > 0f && fpsVal.isFinite()) fpsVal else 30f
            slot.durationUs = durUs.coerceAtLeast(0L)
            slot.colorSpace = mapColorSpaceToW3c(cStd, cTrf, cRng)
            slot.configLoaded = true
        }

        private fun handleConfig(slot: ClipSlot): WebResourceResponse {
            val json = synchronized(slot.lock) {
                if (closed.get()) return statusResp(410, "Gone")
                openExtractorLocked(slot)
                val c = slot.clip
                val obj = JSONObject()
                    .put("clipId", c.id)
                    .put("mime", slot.mime ?: "")
                    .put("codec", slot.codec ?: JSONObject.NULL)
                    .put("avccDescriptionBase64", slot.avccDescBase64 ?: JSONObject.NULL)
                    .put("codedWidth", slot.codedWidth)
                    .put("codedHeight", slot.codedHeight)
                    .put("displayWidth", slot.displayWidth)
                    .put("displayHeight", slot.displayHeight)
                    .put("rotation", slot.rotation)
                    .put("fps", slot.fps.toDouble())
                    .put("durationUs", slot.durationUs)
                    .put("firstPtsUs", slot.firstPtsUs)
                    .put("colorPrimaries", slot.colorSpace.primaries ?: JSONObject.NULL)
                    .put("colorTransfer", slot.colorSpace.transfer ?: JSONObject.NULL)
                    .put("colorMatrix", slot.colorSpace.matrix ?: JSONObject.NULL)
                    .put("colorFullRange", slot.colorSpace.fullRange ?: JSONObject.NULL)
                    .put("timelineStartMs", c.timelineStartMs)
                    .put("inMs", c.inMs)
                    .put("outMs", c.outMs ?: JSONObject.NULL)
                    .put("durationMs", StudioMedia3Pipeline.effectiveClipDurationMs(c, slot.probe))
                    .put("speed", c.speed.toDouble())
                    .put("loop", c.loop)
                obj.toString()
            }
            val bytes = json.toByteArray(Charsets.UTF_8)
            return WebResourceResponse(
                "application/json",
                "UTF-8",
                200,
                "OK",
                mapOf(
                    "Content-Length" to bytes.size.toString(),
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                ),
                ByteArrayInputStream(bytes),
            )
        }

        private fun handleChunks(slot: ClipSlot, url: Uri): WebResourceResponse {
            val seekUs = url.getQueryParameter("seekUs")?.toLongOrNull()
            val maxSamples = (url.getQueryParameter("maxSamples")?.toIntOrNull() ?: 24).coerceIn(1, 64)
            val maxBytes = (url.getQueryParameter("maxBytes")?.toIntOrNull() ?: (3 * 1024 * 1024)).coerceIn(64 * 1024, 12 * 1024 * 1024)
            val useAvcc = url.getQueryParameter("format").equals("avcc", ignoreCase = true)

            val batchBytes = synchronized(slot.lock) {
                if (closed.get()) return statusResp(410, "Gone")
                val ext = openExtractorLocked(slot)
                if (seekUs != null) {
                    ext.seekTo(seekUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    slot.isFirstSampleAfterSeek = true
                    slot.eofReached = false
                }
                val baos = ByteArrayOutputStream(min(maxBytes, 256 * 1024) + 1024)
                val hdr16 = ByteArray(16)
                // Reserve 8-byte batch header; patched after all samples are written.
                baos.write(hdr16, 0, 8)
                var sampleCount = 0
                var totalPayloadBytes = 0
                var eof = slot.eofReached
                while (!eof && sampleCount < maxSamples) {
                    val sampleTimeUs = ext.sampleTime
                    if (sampleTimeUs < 0L) {
                        eof = true
                        slot.eofReached = true
                        break
                    }
                    var buf = slot.readBuf ?: ByteBuffer.allocate(512 * 1024).also { slot.readBuf = it }
                    var readLen = -1
                    while (true) {
                        buf.clear()
                        try {
                            readLen = ext.readSampleData(buf, 0)
                            break
                        } catch (_: IllegalArgumentException) {
                            val nextCap = buf.capacity() * 2
                            if (nextCap > 16 * 1024 * 1024) {
                                throw IllegalStateException("Compressed video frame exceeds 16MB limit")
                            }
                            buf = ByteBuffer.allocate(nextCap)
                            slot.readBuf = buf
                        }
                    }
                    if (readLen < 0) {
                        eof = true
                        slot.eofReached = true
                        break
                    }
                    val rawFlags = ext.sampleFlags
                    val isKey = ((rawFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) || slot.isFirstSampleAfterSeek
                    slot.isFirstSampleAfterSeek = false
                    val rawArr = buf.array()
                    var wireFlags = if (isKey) WIRE_SAMPLE_FLAG_KEY else 0
                    val payloadBytes: ByteArray
                    val payloadLen: Int
                    if (useAvcc) {
                        payloadBytes = convertAnnexBToLengthPrefixed(rawArr, readLen)
                        payloadLen = payloadBytes.size
                    } else if (isKey) {
                        val (prefixed, prepended) = ensureAnnexBKeyFramePrefix(slot.mime, rawArr, readLen, slot.csd0, slot.csd1)
                        if (prepended) wireFlags = wireFlags or WIRE_SAMPLE_FLAG_CONFIG_PREPENDED
                        payloadBytes = prefixed
                        payloadLen = prefixed.size
                    } else {
                        // Zero-copy write directly from slot.readBuf for delta frames (95%+ of stream).
                        payloadBytes = rawArr
                        payloadLen = readLen
                    }
                    // Write 16-byte little-endian sample header (ptsUs: int64, flags: uint32, len: uint32)
                    hdr16[0] = (sampleTimeUs and 0xFF).toByte()
                    hdr16[1] = ((sampleTimeUs ushr 8) and 0xFF).toByte()
                    hdr16[2] = ((sampleTimeUs ushr 16) and 0xFF).toByte()
                    hdr16[3] = ((sampleTimeUs ushr 24) and 0xFF).toByte()
                    hdr16[4] = ((sampleTimeUs ushr 32) and 0xFF).toByte()
                    hdr16[5] = ((sampleTimeUs ushr 40) and 0xFF).toByte()
                    hdr16[6] = ((sampleTimeUs ushr 48) and 0xFF).toByte()
                    hdr16[7] = ((sampleTimeUs ushr 56) and 0xFF).toByte()
                    hdr16[8] = (wireFlags and 0xFF).toByte()
                    hdr16[9] = ((wireFlags ushr 8) and 0xFF).toByte()
                    hdr16[10] = ((wireFlags ushr 16) and 0xFF).toByte()
                    hdr16[11] = ((wireFlags ushr 24) and 0xFF).toByte()
                    hdr16[12] = (payloadLen and 0xFF).toByte()
                    hdr16[13] = ((payloadLen ushr 8) and 0xFF).toByte()
                    hdr16[14] = ((payloadLen ushr 16) and 0xFF).toByte()
                    hdr16[15] = ((payloadLen ushr 24) and 0xFF).toByte()
                    baos.write(hdr16, 0, 16)
                    if (payloadLen > 0) {
                        baos.write(payloadBytes, 0, payloadLen)
                    }
                    sampleCount++
                    totalPayloadBytes += payloadLen
                    val advanced = ext.advance()
                    if (!advanced) {
                        eof = true
                        slot.eofReached = true
                    }
                    if (totalPayloadBytes >= maxBytes) break
                }
                val out = baos.toByteArray()
                val clampedCount = sampleCount.coerceIn(0, 65535)
                val batchFlags = if (eof) BATCH_FLAG_EOF else 0
                out[0] = (BATCH_MAGIC and 0xFF).toByte()
                out[1] = ((BATCH_MAGIC ushr 8) and 0xFF).toByte()
                out[2] = ((BATCH_MAGIC ushr 16) and 0xFF).toByte()
                out[3] = ((BATCH_MAGIC ushr 24) and 0xFF).toByte()
                out[4] = (clampedCount and 0xFF).toByte()
                out[5] = ((clampedCount ushr 8) and 0xFF).toByte()
                out[6] = (batchFlags and 0xFF).toByte()
                out[7] = ((batchFlags ushr 8) and 0xFF).toByte()
                out
            }
            return WebResourceResponse(
                "application/octet-stream",
                null,
                200,
                "OK",
                mapOf(
                    "Content-Length" to batchBytes.size.toString(),
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                ),
                ByteArrayInputStream(batchBytes),
            )
        }

        /**
         * Universal fallback frame endpoint ONLY invoked when WebView lacks `VideoDecoder` or
         * rejects an archaic codec (e.g. MPEG-4 Part 2 / H.263). Keeps 100% unified Chromium Z-order
         * and opaque VirtualDisplay rendering without ever showing a black frame.
         */
        private fun handleFallbackFrame(slot: ClipSlot, url: Uri): WebResourceResponse {
            val ptsUs = (url.getQueryParameter("ptsUs")?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val maxDim = (url.getQueryParameter("maxDim")?.toIntOrNull() ?: 1920).coerceIn(128, 3840)
            val jpegBytes = synchronized(slot.lock) {
                if (closed.get()) return statusResp(410, "Gone")
                val mmr = slot.retriever ?: MediaMetadataRetriever().also { r ->
                    val uri = resolveUriLocked(slot)
                    if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        r.setDataSource(uri.path!!)
                    } else {
                        r.setDataSource(appContext, uri)
                    }
                    slot.retriever = r
                }
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && slot.displayWidth > 0 && slot.displayHeight > 0) {
                    val scale = min(1.0, maxDim.toDouble() / max(slot.displayWidth, slot.displayHeight).toDouble())
                    val sw = (slot.displayWidth * scale).toInt().coerceAtLeast(2)
                    val sh = (slot.displayHeight * scale).toInt().coerceAtLeast(2)
                    runCatching { mmr.getScaledFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST, sw, sh) }.getOrNull()
                        ?: runCatching { mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST) }.getOrNull()
                } else {
                    runCatching { mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST) }.getOrNull()
                } ?: runCatching { mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }.getOrNull()
                    ?: return statusResp(404, "Frame Unavailable")
                try {
                    val out = ByteArrayOutputStream(64 * 1024)
                    bmp.compress(Bitmap.CompressFormat.JPEG, 94, out)
                    out.toByteArray()
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
            return WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                mapOf(
                    "Content-Length" to jpegBytes.size.toString(),
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                ),
                ByteArrayInputStream(jpegBytes),
            )
        }

        fun intercept(request: WebResourceRequest): WebResourceResponse? {
            val url = request.url ?: return null
            if (!url.host.equals(WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
                return null
            }
            val path = url.path ?: return null
            if (!path.startsWith(routePrefix)) return null
            if (closed.get()) return statusResp(410, "Gone")
            val rest = path.removePrefix(routePrefix)
            val slash = rest.indexOf('/')
            if (slash <= 0 || slash >= rest.length - 1) return statusResp(400, "Bad Request")
            val clipId = Uri.decode(rest.substring(0, slash))
            val action = rest.substring(slash + 1)
            val slot = slots[clipId] ?: return statusResp(404, "Unknown Clip")
            return try {
                when (action) {
                    "config" -> handleConfig(slot)
                    "chunks" -> handleChunks(slot, url)
                    "fallback-frame" -> handleFallbackFrame(slot, url)
                    "close" -> {
                        slot.closeAll()
                        statusResp(200, "OK")
                    }
                    else -> statusResp(404, "Unknown Action")
                }
            } catch (t: Throwable) {
                val msg = (t.message ?: t.javaClass.simpleName).toByteArray(Charsets.UTF_8)
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    500,
                    "Internal Server Error",
                    mapOf(
                        "Content-Length" to msg.size.toString(),
                        "Cache-Control" to "no-store",
                        "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                    ),
                    ByteArrayInputStream(msg),
                )
            }
        }

        private fun statusResp(code: Int, reason: String): WebResourceResponse =
            WebResourceResponse(
                "text/plain",
                "UTF-8",
                code,
                reason,
                mapOf(
                    "Content-Length" to "0",
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                ),
                ByteArrayInputStream(ByteArray(0)),
            )

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            for (slot in slots.values) {
                slot.closeAll()
            }
        }
    }

    /**
     * Converts raw DTS-ordered container sample timestamps (which may be non-monotonic due to
     * B-frame pyramids) into a strictly ascending, deduplicated timeline PTS array in microseconds.
     *
     * Supports constant slow-motion (`speed in (0, 1)`) by scaling `(p - baseUs) / speed`, which
     * is the exact inverse of `StudioClockWebCodecsJs.computeClipWindowState`.
     */
    internal fun normalizeClipPtsUs(
        rawSamplePtsUs: List<Long>,
        inUs: Long,
        endUs: Long?,
        clipStartTimelineUs: Long,
        speed: Float = 1f,
    ): LongArray {
        if (rawSamplePtsUs.isEmpty()) return LongArray(0)
        val sorted = ArrayList<Long>(rawSamplePtsUs.size)
        for (p in rawSamplePtsUs) {
            if (p >= 0L) sorted.add(p)
        }
        if (sorted.isEmpty()) return LongArray(0)
        sorted.sort()
        val dedup = ArrayList<Long>(sorted.size)
        var prev = Long.MIN_VALUE
        for (p in sorted) {
            if (p != prev) {
                dedup.add(p)
                prev = p
            }
        }
        val baseUs = if (inUs > 0L) inUs else dedup.first()
        val maxUs = if (endUs != null) {
            if (inUs > 0L) endUs else baseUs + endUs
        } else {
            null
        }
        val safeSpeed = if (speed.isFinite() && speed > 0.01f) speed.toDouble() else 1.0
        val useSpeedScale = kotlin.math.abs(safeSpeed - 1.0) >= 0.005
        val out = ArrayList<Long>(dedup.size)
        var lastOut = Long.MIN_VALUE
        for (p in dedup) {
            if (inUs > 0L && p < inUs) continue
            if (maxUs != null && p > maxUs) break
            val deltaUs = (p - baseUs).coerceAtLeast(0L)
            val scaledDeltaUs = if (useSpeedScale) {
                kotlin.math.round(deltaUs.toDouble() / safeSpeed).toLong()
            } else {
                deltaUs
            }
            val tlPts = clipStartTimelineUs + scaledDeltaUs
            if (tlPts > lastOut) {
                out.add(tlPts)
                lastOut = tlPts
            }
        }
        return out.toLongArray()
    }

    internal data class VfrTimelineInterval(
        val startUs: Long,
        val endUs: Long,
        val ptsUs: LongArray,
        val loop: Boolean = false,
        val spanUs: Long = 0L,
        val priorityFps: Float = 30f,
    )

    /**
     * Pure-JVM timeline VFR clock composer: merges native VFR clip intervals (including slow-mo,
     * looped clips, and overlapping PiP/split-screen tracks via highest-fps primary selection)
     * with CFR [fallbackFps] ticks for any leading/inter-clip/trailing gaps, image clips, or
     * sped-up clip intervals, then optionally slices and rebases to `[segmentOffsetUs, segmentOffsetUs + segmentDurationUs)`.
     */
    internal fun composeTimelineVfrPtsUs(
        totalDurationUs: Long,
        fallbackFps: Int,
        vfrIntervals: List<VfrTimelineInterval>,
        segmentOffsetUs: Long = 0L,
        segmentDurationUs: Long = totalDurationUs,
    ): LongArray {
        val safeTotalUs = totalDurationUs.coerceAtLeast(1_000L)
        val safeFps = fallbackFps.coerceIn(1, 120)
        val stepUs = (1_000_000.0 / safeFps.toDouble())
        val minStepUs = kotlin.math.round(stepUs).toLong().coerceAtLeast(1_000L)

        // Resolve overlaps by sorting by (startUs, -priorityFps) and carving non-overlapping spans.
        val sorted = vfrIntervals
            .filter { it.endUs > it.startUs && it.ptsUs.isNotEmpty() && it.startUs < safeTotalUs }
            .sortedWith(compareBy<VfrTimelineInterval> { it.startUs }.thenByDescending { it.priorityFps })

        val full = ArrayList<Long>(512)
        var lastEmitted = Long.MIN_VALUE

        fun emitCfrRange(fromUs: Long, toUs: Long) {
            val start = fromUs.coerceAtLeast(0L)
            val end = toUs.coerceAtMost(safeTotalUs)
            if (end <= start) return
            var k = 0L
            while (true) {
                val t = start + kotlin.math.round(k.toDouble() * stepUs).toLong()
                if (t >= end) break
                if (t > lastEmitted) {
                    full.add(t)
                    lastEmitted = t
                }
                k++
            }
        }

        var cursorUs = 0L
        for (iv in sorted) {
            val ivStart = iv.startUs.coerceIn(0L, safeTotalUs)
            val ivEnd = iv.endUs.coerceIn(0L, safeTotalUs)
            if (ivEnd <= cursorUs) continue
            if (ivStart > cursorUs) {
                emitCfrRange(cursorUs, ivStart)
                cursorUs = ivStart
            }
            val effectiveStart = cursorUs
            if (iv.loop) {
                val cycleSpanUs = iv.spanUs.coerceAtLeast(minStepUs)
                var cycleOffsetUs = 0L
                while (ivStart + cycleOffsetUs < ivEnd) {
                    var emittedInCycle = false
                    for (rawP in iv.ptsUs) {
                        val p = rawP + cycleOffsetUs
                        if (p < effectiveStart) continue
                        if (p >= ivEnd) break
                        if (p > lastEmitted) {
                            full.add(p)
                            lastEmitted = p
                            emittedInCycle = true
                        }
                    }
                    cycleOffsetUs += cycleSpanUs
                    if (!emittedInCycle && ivStart + cycleOffsetUs >= ivEnd) break
                }
            } else {
                for (p in iv.ptsUs) {
                    if (p < effectiveStart) continue
                    if (p >= ivEnd) break
                    if (p > lastEmitted) {
                        full.add(p)
                        lastEmitted = p
                    }
                }
                // Guard against containers whose audio track outlasts the video stream
                // (e.g. 10s audio, 8s video): fill any >2-frame gap before ivEnd at fallbackFps
                // so HTML overlays never freeze in the trailing tail.
                val tailStart = if (lastEmitted >= effectiveStart) lastEmitted + minStepUs else effectiveStart
                if (tailStart + minStepUs < ivEnd) {
                    emitCfrRange(tailStart, ivEnd)
                }
            }
            cursorUs = ivEnd
        }
        if (cursorUs < safeTotalUs) {
            emitCfrRange(cursorUs, safeTotalUs)
        }
        if (full.isEmpty()) {
            full.add(0L)
        }

        val segStart = segmentOffsetUs.coerceIn(0L, safeTotalUs)
        val segEnd = (segStart + segmentDurationUs.coerceAtLeast(1_000L)).coerceAtMost(safeTotalUs)
        if (segStart == 0L && segEnd >= safeTotalUs) {
            return full.toLongArray()
        }
        val sliced = ArrayList<Long>(full.size)
        var prevSliced = Long.MIN_VALUE
        for (p in full) {
            if (p < segStart) continue
            if (p >= segEnd) break
            val rebased = (p - segStart).coerceAtLeast(0L)
            if (rebased > prevSliced) {
                sliced.add(rebased)
                prevSliced = rebased
            }
        }
        if (sliced.isEmpty()) {
            sliced.add(0L)
        }
        return sliced.toLongArray()
    }

    /**
     * Zero-decode metadata-only PTS scan using Android `MediaExtractor` (`sampleTime` + `advance()`
     * without reading any payload bytes). Returns the exact sorted timeline PTS table for all
     * non-sped-up real-footage clips (1x, slow-mo, looped, gapped, mixed with images, overlapping
     * PiP/split-screen, and segmented renders), filling non-VFR spans at [fallbackFps].
     */
    internal fun extractTimelineVideoPtsUs(
        context: Context,
        baseDir: File?,
        sortedClipPairs: List<Pair<StudioTimelineIr.VideoClipIr, StudioSmartPlanner.StreamProbe?>>,
        totalDurationMs: Long,
        fallbackFps: Int = 30,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = totalDurationMs,
        requestCwd: String? = MediaPathResolver.currentRequestCwd(),
    ): LongArray? {
        if (sortedClipPairs.isEmpty()) return null
        val appContext = context.applicationContext
        val maxSamplesPerClip = 120_000
        val intervals = ArrayList<VfrTimelineInterval>(sortedClipPairs.size)

        for ((clip, probe) in sortedClipPairs) {
            if (clip.isImage || probe == null || !probe.valid || !probe.hasVideo) continue
            if (StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments) || clip.speedSegments.isNotEmpty()) {
                continue
            }
            val uri = try {
                MediaPathResolver.withRequestCwd(appContext, requestCwd) {
                    StudioSmartPlanner.resolveMediaUri(appContext, baseDir, clip.src)
                }
            } catch (_: Throwable) {
                return null
            }
            val safeSpeed = if (clip.speed.isFinite() && clip.speed > 0.01f) clip.speed else 1f
            val inUs = clip.inMs.coerceAtLeast(0L) * 1000L
            val timelineDurMs = StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe).coerceAtLeast(1L)
            val sourceSpanMs = when {
                clip.outMs != null && clip.outMs > clip.inMs -> clip.outMs - clip.inMs
                clip.loop && probe.durationMs > clip.inMs -> probe.durationMs - clip.inMs
                else -> kotlin.math.ceil(timelineDurMs.toDouble() * safeSpeed.toDouble()).toLong().coerceAtLeast(1L)
            }
            val endUs = if (inUs > 0L) inUs + sourceSpanMs * 1000L else sourceSpanMs * 1000L
            val scanStopUs = endUs + 2_000_000L
            val rawPts = ArrayList<Long>(256)
            val ext = MediaExtractor()
            try {
                if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    ext.setDataSource(uri.path!!)
                } else {
                    ext.setDataSource(appContext, uri, null)
                }
                var vTrack = -1
                for (i in 0 until ext.trackCount) {
                    val m = ext.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                    if (m.startsWith("video/")) {
                        vTrack = i
                        break
                    }
                }
                if (vTrack < 0) return null
                ext.selectTrack(vTrack)
                if (inUs > 0L) {
                    ext.seekTo((inUs - 1_500_000L).coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                } else {
                    ext.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }
                var count = 0
                while (count < maxSamplesPerClip) {
                    val ts = ext.sampleTime
                    if (ts < 0L) break
                    rawPts.add(ts)
                    count++
                    if (ts > scanStopUs) break
                    if (!ext.advance()) break
                }
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { ext.release() }
            }
            val clipStartUs = clip.timelineStartMs.coerceAtLeast(0L) * 1000L
            val clipEndUs = clipStartUs + timelineDurMs * 1000L
            val normalized = normalizeClipPtsUs(
                rawSamplePtsUs = rawPts,
                inUs = inUs,
                endUs = endUs,
                clipStartTimelineUs = clipStartUs,
                speed = safeSpeed,
            )
            if (normalized.isEmpty()) return null
            val loopCycleTimelineUs = if (clip.loop) {
                kotlin.math.round((sourceSpanMs * 1000.0) / safeSpeed.toDouble()).toLong().coerceAtLeast(1_000L)
            } else {
                0L
            }
            val effFps = if (probe.frameRate.isFinite() && probe.frameRate > 1f) {
                if (safeSpeed < 0.99f) probe.frameRate * safeSpeed else probe.frameRate
            } else {
                fallbackFps.toFloat()
            }
            intervals.add(
                VfrTimelineInterval(
                    startUs = clipStartUs,
                    endUs = clipEndUs,
                    ptsUs = normalized,
                    loop = clip.loop,
                    spanUs = loopCycleTimelineUs,
                    priorityFps = effFps,
                ),
            )
        }

        if (intervals.isEmpty()) return null
        val composed = composeTimelineVfrPtsUs(
            totalDurationUs = totalDurationMs.coerceAtLeast(1L) * 1000L,
            fallbackFps = fallbackFps,
            vfrIntervals = intervals,
            segmentOffsetUs = segmentOffsetMs.coerceAtLeast(0L) * 1000L,
            segmentDurationUs = segmentDurationMs.coerceAtLeast(1L) * 1000L,
        )
        return if (composed.size >= 2) composed else null
    }
}
