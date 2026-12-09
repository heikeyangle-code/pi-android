package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaExifUtf8
import app.pi.bridge.media.PiMuxerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure-JVM regression test suite covering MediaBridge audit fixes retained in Media v4:
 * - PiMuxerFactory WebM format sanitization
 * - MediaPathResolver app-data alias symmetry
 * - Music-aware SilenceSpeechDetector VAD
 * - UTF-8 / CJK EXIF+XMP round-trip across JPEG/PNG/WebP
 * - MediaLibraryEngine sortBy normalization
 */
@OptIn(UnstableApi::class)
class MediaBridgeAuditFixesTest {

    @Test
    fun `Lab G1 - PiMuxerFactory sanitizeWebmTrackFormat prevents WebmElements NPE and EBML color crashes`() {
        val rawOpus = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_OPUS)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()
        val fixedOpus = PiMuxerFactory.sanitizeWebmTrackFormat(rawOpus)
        assertEquals("und", fixedOpus.language)
        assertEquals(1, fixedOpus.initializationData.size)
        val head = fixedOpus.initializationData[0]
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))

        val brokenColor = ColorInfo.Builder()
            .setColorSpace(Format.NO_VALUE)
            .setColorRange(C.COLOR_RANGE_LIMITED)
            .setColorTransfer(Format.NO_VALUE)
            .build()
        val rawVp9 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(1080)
            .setHeight(1920)
            .setColorInfo(brokenColor)
            .build()
        val fixedVp9 = PiMuxerFactory.sanitizeWebmTrackFormat(rawVp9)
        assertEquals("und", fixedVp9.language)
        assertNotNull(fixedVp9.colorInfo)
        assertEquals(C.COLOR_SPACE_BT709, fixedVp9.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, fixedVp9.colorInfo!!.colorRange)
        assertEquals(C.COLOR_TRANSFER_SDR, fixedVp9.colorInfo!!.colorTransfer)
    }

    @Test
    fun `MediaPathResolver expands app data aliases symmetrically across allow and block lists`() {
        val allowed = listOf("/data/user/0/app.pi/files/projects")
        val blocked = listOf("/data/user/0/app.pi/files/rootfs/root/.pi/agent/auth.json")

        assertTrue(
            MediaPathResolver.isWithinAllowedRoots("/data/data/app.pi/files/projects/demo/out.mp4", allowed),
        )
        assertTrue(
            MediaPathResolver.isPathBlocked("/data/data/app.pi/files/rootfs/root/.pi/agent/auth.json", blocked),
        )
        assertTrue(
            MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/.pi/agent/auth.json", blocked),
        )
    }

    @Test
    fun `SilenceSpeechDetector distinguishes continuous instrumental music from speech`() {
        val sr = 48_000
        val seconds = 4
        val totalFrames = sr * seconds
        val musicDetector = AudioDspMath.SilenceSpeechDetector(sampleRate = sr, speechDetectionMode = "auto")
        val energyDetector = AudioDspMath.SilenceSpeechDetector(sampleRate = sr, speechDetectionMode = "energy")

        for (i in 0 until totalFrames) {
            val t = i.toDouble() / sr
            val sample = 0.28 * sin(2.0 * PI * 110.0 * t) +
                0.18 * sin(2.0 * PI * 440.0 * t) +
                0.14 * sin(2.0 * PI * 880.0 * t) +
                0.16 * sin(2.0 * PI * 5200.0 * t)
            musicDetector.pushMonoSample(sample)
            energyDetector.pushMonoSample(sample)
        }
        val musicRes = musicDetector.finish(seconds * 1000L)
        assertTrue("Continuous full-band music should be flagged isLikelyMusic", musicRes.isLikelyMusic)
        assertTrue("Auto mode must not classify pure music as speechRanges", musicRes.speechRanges.isEmpty())
        assertTrue("Active ranges should still report the music span", musicRes.activeRanges.isNotEmpty())

        val energyRes = energyDetector.finish(seconds * 1000L)
        assertTrue("Explicit energy mode preserves energy-based ranges", energyRes.speechRanges.isNotEmpty())

        val silent = AudioDspMath.SilenceSpeechDetector(sampleRate = sr)
        repeat(sr) { silent.pushMonoSample(0.0) }
        val silentRes = silent.finish(1000L)
        assertTrue(silentRes.speechRanges.isEmpty())
        assertTrue(silentRes.activeRanges.isEmpty())
    }

    @Test
    fun `MediaExifUtf8 preserves Chinese, Emoji, and XML entities across JPEG, PNG, and WebP`() {
        val sampleTags = mapOf(
            "artist" to "爸爸 & 妈妈",
            "description" to "小小的你 · 杨潇玥 <1岁成长纪录片> 🍼",
            "copyright" to "© 2026 家庭影像",
            "userComment" to "第198天 & 第319天",
            "software" to "Pi Android 影像引擎",
        )

        val tmpDir = File.createTempFile("pi_xmp_test", "").apply {
            delete()
            mkdirs()
        }
        try {
            val jpegFile = File(tmpDir, "test.jpg")
            jpegFile.writeBytes(
                byteArrayOf(
                    0xFF.toByte(), 0xD8.toByte(),
                    0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
                    0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x00,
                    0xFF.toByte(), 0xD9.toByte(),
                ),
            )
            assertTrue(MediaExifUtf8.writeXmpTags(jpegFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(jpegFile))
            assertTrue(MediaExifUtf8.writeXmpTags(jpegFile, emptyMap()))
            assertTrue(MediaExifUtf8.readXmpTags(jpegFile).isEmpty())

            val pngFile = File(tmpDir, "test.png")
            pngFile.writeBytes(buildMinimalPng())
            assertTrue(MediaExifUtf8.writeXmpTags(pngFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(pngFile))

            val webpFile = File(tmpDir, "test.webp")
            webpFile.writeBytes(buildMinimalWebp())
            assertTrue(MediaExifUtf8.writeXmpTags(webpFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(webpFile))
        } finally {
            tmpDir.deleteRecursively()
        }

        assertEquals("2026:12:06 09:30:00", MediaExifUtf8.normalizeExifDateTime("2026-12-06T09:30:00Z"))
        assertEquals("2026:12:06 00:00:00", MediaExifUtf8.normalizeExifDateTime("2026/12/06"))
        assertNull(MediaExifUtf8.normalizeExifDateTime("2026-13-45 99:99:99"))
        assertNull(MediaExifUtf8.normalizeExifDateTime("not-a-date"))
    }

    @Test
    fun `MediaLibraryEngine normalizes list sortBy aliases accurately`() {
        assertEquals("name", MediaLibraryEngine.normalizeListSortBy("displayName"))
        assertEquals("size", MediaLibraryEngine.normalizeListSortBy("sizeBytes"))
        assertEquals("duration", MediaLibraryEngine.normalizeListSortBy("durationMs"))
        assertEquals("dateTaken", MediaLibraryEngine.normalizeListSortBy("date_taken"))
        assertEquals("dateAdded", MediaLibraryEngine.normalizeListSortBy("date_added"))
        assertEquals("dateModified", MediaLibraryEngine.normalizeListSortBy(""))
        var rejectedUnknown = false
        try {
            MediaLibraryEngine.normalizeListSortBy("unknown_key")
        } catch (_: DeviceActionException) {
            rejectedUnknown = true
        }
        assertTrue("Unknown sortBy must be rejected with clear error", rejectedUnknown)
    }

    @Test
    fun `PiMuxerFactory sanitizeMp4TrackFormat populates SDR BT709 ColorInfo when unspecified`() {
        val rawAvc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1280)
            .setHeight(720)
            .build()
        val fixedAvc = PiMuxerFactory.sanitizeMp4TrackFormat(rawAvc)
        assertNotNull("MP4 video track must have explicit ColorInfo to avoid BT.601 color shift", fixedAvc.colorInfo)
        assertEquals(C.COLOR_SPACE_BT709, fixedAvc.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, fixedAvc.colorInfo!!.colorRange)
        assertEquals(C.COLOR_TRANSFER_SDR, fixedAvc.colorInfo!!.colorTransfer)
    }

    @Test
    fun `SpectralFluxBeatDetector returns 0 BPM on pure steady sine wave and strips JPEG COM segment`() {
        val sr = 48_000
        val det = AudioDspMath.SpectralFluxBeatDetector(sampleRate = sr)
        for (i in 0 until sr * 4) {
            val t = i.toDouble() / sr
            det.pushMonoSample(0.4 * sin(2.0 * PI * 440.0 * t))
        }
        val res = det.finish()
        assertEquals("Steady 440Hz sine wave must not produce a hallucinated BPM", 0.0, res.bpm, 1e-6)
        assertEquals(0.0, res.confidence, 1e-6)

        // JPEG with COM (0xFFFE) "Lavc60.31.102" segment
        val comPayload = "Lavc60.31.102".toByteArray(Charsets.US_ASCII)
        val comLen = comPayload.size + 2
        val jpegWithCom = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), (comLen shr 8).toByte(), (comLen and 0xFF).toByte()))
            write(comPayload)
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x00, 0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        val stripped = MediaExifUtf8.stripJpegCommentsBytes(jpegWithCom)
        assertNotNull("stripJpegCommentsBytes must remove COM segment", stripped)
        assertTrue(!String(stripped!!, Charsets.ISO_8859_1).contains("Lavc60.31.102"))
        assertEquals(0xFF.toByte(), stripped[0])
        assertEquals(0xD8.toByte(), stripped[1])
        assertEquals(0xFF.toByte(), stripped[stripped.size - 2])
        assertEquals(0xD9.toByte(), stripped[stripped.size - 1])
    }

    private fun buildMinimalPng(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(1).put(8).put(2).put(0).put(0).put(0).array()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
        out.write(len)
        out.write(typeBytes)
        out.write(data)
        out.write(crcBytes)
    }

    private fun buildMinimalWebp(): ByteArray {
        val vp8Payload = ByteArray(10)
        vp8Payload[3] = 0x9D.toByte()
        vp8Payload[4] = 0x01
        vp8Payload[5] = 0x2A
        vp8Payload[6] = 0x01
        vp8Payload[7] = 0x00
        vp8Payload[8] = 0x01
        vp8Payload[9] = 0x00
        val riffPayloadSize = 4 + 8 + vp8Payload.size
        return ByteBuffer.allocate(8 + riffPayloadSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII))
            .putInt(riffPayloadSize)
            .put("WEBP".toByteArray(Charsets.US_ASCII))
            .put("VP8 ".toByteArray(Charsets.US_ASCII))
            .putInt(vp8Payload.size)
            .put(vp8Payload)
            .array()
    }
}
