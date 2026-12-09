package app.pi.bridge.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/**
 * Standards-compliant UTF-8 XMP metadata reader & writer for JPEG, PNG, and WebP.
 *
 * Android's `androidx.exifinterface.media.ExifInterface` encodes string attributes as US-ASCII
 * and replaces any UTF-8 multi-byte character (`byte < 32` signed) with `'?'`. Storing Unicode
 * values in a standard Adobe XMP packet (JPEG APP1 `http://ns.adobe.com/xap/1.0/\0`, PNG `iTXt`
 * `XML:com.adobe.xmp`, WebP RIFF `XMP ` chunk) preserves Chinese / Emoji / arbitrary UTF-8 100%
 * losslessly and is natively read by Android, macOS, Windows, Lightroom, and ExifTool.
 */
object MediaExifUtf8 {

    private val JPEG_XMP_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val PNG_XMP_KEYWORD = "XML:com.adobe.xmp".toByteArray(StandardCharsets.US_ASCII)

    val SUPPORTED_TEXT_KEYS = setOf(
        "description",
        "artist",
        "copyright",
        "userComment",
        "software",
        "make",
        "model",
    )

    fun isPureAscii(value: String): Boolean = value.all { it.code in 0x20..0x7E }

    /**
     * Normalizes common date strings (`YYYY-MM-DD HH:MM:SS`, `YYYY-MM-DDTHH:MM:SSZ`, or
     * `YYYY:MM:DD HH:MM:SS`) into valid EXIF `YYYY:MM:DD HH:MM:SS`, or returns null if invalid.
     */
    fun normalizeExifDateTime(raw: String): String? {
        val trimmed = raw.trim()
        val m = Regex("^(\\d{4})[-:/](\\d{2})[-:/](\\d{2})(?:[T\\s](\\d{2}):(\\d{2}):(\\d{2}))?").find(trimmed)
            ?: return null
        val yyyy = m.groupValues[1]
        val mm = m.groupValues[2].toIntOrNull() ?: return null
        val dd = m.groupValues[3].toIntOrNull() ?: return null
        val hh = m.groupValues[4].ifEmpty { "00" }.toIntOrNull() ?: return null
        val mi = m.groupValues[5].ifEmpty { "00" }.toIntOrNull() ?: return null
        val ss = m.groupValues[6].ifEmpty { "00" }.toIntOrNull() ?: return null
        if (mm !in 1..12 || dd !in 1..31 || hh !in 0..23 || mi !in 0..59 || ss !in 0..59) return null
        return String.format(java.util.Locale.US, "%s:%02d:%02d %02d:%02d:%02d", yyyy, mm, dd, hh, mi, ss)
    }

    /** Reads supported UTF-8 metadata tags from the XMP packet inside [file], if present. */
    fun readXmpTags(file: File): Map<String, String> =
        runCatching { readXmpTags(file.readBytes()) }.getOrDefault(emptyMap())

    /** Reads supported UTF-8 metadata tags from raw JPEG/PNG/WebP bytes. */
    fun readXmpTags(bytes: ByteArray): Map<String, String> {
        val xml = extractXmpXml(bytes) ?: return emptyMap()
        return parseXmpXml(xml)
    }

    /**
     * Updates or removes the XMP packet in [file] in place.
     * Returns `true` if the container format is JPEG/PNG/WebP and was updated cleanly.
     */
    fun writeXmpTags(file: File, tags: Map<String, String>): Boolean {
        val original = file.readBytes()
        val xml = if (tags.isEmpty()) null else buildXmpXml(tags)
        val updated = injectXmpXml(original, xml) ?: return false
        val tmp = File(file.parentFile, "${file.name}.xmp.tmp")
        try {
            tmp.writeBytes(updated)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            return true
        } finally {
            if (tmp.exists() && tmp != file) runCatching { tmp.delete() }
        }
    }

    internal fun buildXmpXml(tags: Map<String, String>): String {
        val sb = StringBuilder(512)
        sb.append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
        sb.append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n")
        sb.append("  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n")
        sb.append("    <rdf:Description rdf:about=\"\"")
        sb.append(" xmlns:dc=\"http://purl.org/dc/elements/1.1/\"")
        sb.append(" xmlns:exif=\"http://ns.adobe.com/exif/1.0/\"")
        sb.append(" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\"")
        sb.append(" xmlns:tiff=\"http://ns.adobe.com/tiff/1.0/\">\n")

        tags["description"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">")
            sb.append(escapeXml(v))
            sb.append("</rdf:li></rdf:Alt></dc:description>\n")
        }
        tags["artist"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <dc:creator><rdf:Seq><rdf:li>")
            sb.append(escapeXml(v))
            sb.append("</rdf:li></rdf:Seq></dc:creator>\n")
        }
        tags["copyright"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <dc:rights><rdf:Alt><rdf:li xml:lang=\"x-default\">")
            sb.append(escapeXml(v))
            sb.append("</rdf:li></rdf:Alt></dc:rights>\n")
        }
        tags["userComment"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <exif:UserComment><rdf:Alt><rdf:li xml:lang=\"x-default\">")
            sb.append(escapeXml(v))
            sb.append("</rdf:li></rdf:Alt></exif:UserComment>\n")
        }
        tags["software"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <xmp:CreatorTool>").append(escapeXml(v)).append("</xmp:CreatorTool>\n")
        }
        tags["make"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <tiff:Make>").append(escapeXml(v)).append("</tiff:Make>\n")
        }
        tags["model"]?.takeIf { it.isNotEmpty() }?.let { v ->
            sb.append("      <tiff:Model>").append(escapeXml(v)).append("</tiff:Model>\n")
        }

        sb.append("    </rdf:Description>\n")
        sb.append("  </rdf:RDF>\n")
        sb.append("</x:xmpmeta>\n")
        sb.append("<?xpacket end=\"w\"?>")
        return sb.toString()
    }

    internal fun parseXmpXml(xml: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun extractLangOrList(tag: String): String? {
            val block = Regex("<$tag\\b[^>]*>([\\s\\S]*?)</$tag>").find(xml)?.groupValues?.get(1) ?: return null
            val li = Regex("<rdf:li\\b[^>]*>([\\s\\S]*?)</rdf:li>").find(block)?.groupValues?.get(1)
            val raw = (li ?: block).trim()
            return unescapeXml(raw).takeIf { it.isNotEmpty() }
        }
        fun extractSimple(tag: String): String? {
            val elem = Regex("<$tag\\b[^>]*>([\\s\\S]*?)</$tag>").find(xml)?.groupValues?.get(1)?.trim()
            if (!elem.isNullOrEmpty()) return unescapeXml(elem)
            val attr = Regex("\\b$tag\\s*=\\s*\"([^\"]*)\"").find(xml)?.groupValues?.get(1)?.trim()
            return attr?.let { unescapeXml(it) }?.takeIf { it.isNotEmpty() }
        }

        extractLangOrList("dc:description")?.let { out["description"] = it }
        extractLangOrList("dc:creator")?.let { out["artist"] = it }
        extractLangOrList("dc:rights")?.let { out["copyright"] = it }
        extractLangOrList("exif:UserComment")?.let { out["userComment"] = it }
        extractSimple("xmp:CreatorTool")?.let { out["software"] = it }
        extractSimple("tiff:Make")?.let { out["make"] = it }
        extractSimple("tiff:Model")?.let { out["model"] = it }
        return out
    }

    internal fun extractXmpXml(bytes: ByteArray): String? = when {
        isJpeg(bytes) -> extractJpegXmp(bytes)
        isPng(bytes) -> extractPngXmp(bytes)
        isWebp(bytes) -> extractWebpXmp(bytes)
        else -> null
    }

    internal fun injectXmpXml(bytes: ByteArray, xml: String?): ByteArray? = when {
        isJpeg(bytes) -> injectJpegXmp(bytes, xml?.toByteArray(StandardCharsets.UTF_8))
        isPng(bytes) -> injectPngXmp(bytes, xml?.toByteArray(StandardCharsets.UTF_8))
        isWebp(bytes) -> injectWebpXmp(bytes, xml?.toByteArray(StandardCharsets.UTF_8))
        else -> null
    }

    // -------------------------------------------------------------- JPEG ----

    private fun isJpeg(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private fun extractJpegXmp(b: ByteArray): String? {
        var pos = 2
        while (pos + 4 <= b.size) {
            if (b[pos] != 0xFF.toByte()) break
            while (pos < b.size && b[pos] == 0xFF.toByte()) pos++
            if (pos >= b.size) break
            val marker = b[pos++].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break // SOS / EOI
            if (marker == 0x01 || marker in 0xD0..0xD7) continue // standalone markers
            if (pos + 2 > b.size) break
            val segLen = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > b.size) break
            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            if (marker == 0xE1 && payloadLen > JPEG_XMP_PREFIX.size && startsWith(b, payloadStart, JPEG_XMP_PREFIX)) {
                return String(b, payloadStart + JPEG_XMP_PREFIX.size, payloadLen - JPEG_XMP_PREFIX.size, StandardCharsets.UTF_8)
            }
            pos += segLen
        }
        return null
    }

    private fun injectJpegXmp(b: ByteArray, xmpBytes: ByteArray?): ByteArray? {
        if (xmpBytes != null && JPEG_XMP_PREFIX.size + xmpBytes.size + 2 > 0xFFFF) return null
        val out = ByteArrayOutputStream(b.size + (xmpBytes?.size ?: 0) + 64)
        out.write(0xFF)
        out.write(0xD8)

        fun writeXmpSegment() {
            if (xmpBytes == null) return
            val segLen = 2 + JPEG_XMP_PREFIX.size + xmpBytes.size
            out.write(0xFF)
            out.write(0xE1)
            out.write((segLen ushr 8) and 0xFF)
            out.write(segLen and 0xFF)
            out.write(JPEG_XMP_PREFIX)
            out.write(xmpBytes)
        }

        var pos = 2
        var inserted = false
        while (pos < b.size) {
            if (b[pos] != 0xFF.toByte()) {
                if (!inserted) {
                    writeXmpSegment()
                    inserted = true
                }
                out.write(b, pos, b.size - pos)
                break
            }
            val markerStart = pos
            while (pos < b.size && b[pos] == 0xFF.toByte()) pos++
            if (pos >= b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            val marker = b[pos++].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                if (!inserted) {
                    writeXmpSegment()
                    inserted = true
                }
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(b, markerStart, pos - markerStart)
                continue
            }
            if (pos + 2 > b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            val segLen = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            val isOldXmp = marker == 0xE1 &&
                payloadLen >= JPEG_XMP_PREFIX.size &&
                startsWith(b, payloadStart, JPEG_XMP_PREFIX)
            if (!isOldXmp) {
                // Keep APP0 (JFIF) and EXIF APP1 ahead of XMP; insert XMP right before any later segment.
                val isHeadApp = marker == 0xE0 || marker == 0xE1
                if (!isHeadApp && !inserted) {
                    writeXmpSegment()
                    inserted = true
                }
                out.write(b, markerStart, (pos + segLen) - markerStart)
            }
            pos += segLen
        }
        return out.toByteArray()
    }

    /** Removes all JPEG COM (`0xFFFE`) comment segments (e.g. `Lavc60.31.102`) in place. */
    fun stripJpegComments(file: File): Boolean {
        val original = runCatching { file.readBytes() }.getOrNull() ?: return false
        if (!isJpeg(original)) return false
        val stripped = stripJpegCommentsBytes(original) ?: return false
        if (stripped.size == original.size) return false
        val tmp = File(file.parentFile, "${file.name}.com.tmp")
        return try {
            tmp.writeBytes(stripped)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true
        } finally {
            if (tmp.exists() && tmp != file) runCatching { tmp.delete() }
        }
    }

    internal fun stripJpegCommentsBytes(b: ByteArray): ByteArray? {
        if (!isJpeg(b)) return null
        val out = ByteArrayOutputStream(b.size)
        out.write(0xFF)
        out.write(0xD8)
        var pos = 2
        while (pos < b.size) {
            if (b[pos] != 0xFF.toByte()) {
                out.write(b, pos, b.size - pos)
                break
            }
            val markerStart = pos
            while (pos < b.size && b[pos] == 0xFF.toByte()) pos++
            if (pos >= b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            val marker = b[pos++].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(b, markerStart, pos - markerStart)
                continue
            }
            if (pos + 2 > b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            val segLen = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > b.size) {
                out.write(b, markerStart, b.size - markerStart)
                break
            }
            if (marker != 0xFE) {
                out.write(b, markerStart, (pos + segLen) - markerStart)
            }
            pos += segLen
        }
        return out.toByteArray()
    }

    // --------------------------------------------------------------- PNG ----

    private fun isPng(b: ByteArray): Boolean =
        b.size >= 8 && startsWith(b, 0, PNG_SIG)

    private fun extractPngXmp(b: ByteArray): String? {
        var pos = 8
        while (pos + 12 <= b.size) {
            val len = readIntBE(b, pos)
            if (len < 0 || pos + 12 + len > b.size) break
            val type = String(b, pos + 4, 4, StandardCharsets.US_ASCII)
            val dataStart = pos + 8
            if (type == "iTXt" && len > PNG_XMP_KEYWORD.size + 5 && startsWith(b, dataStart, PNG_XMP_KEYWORD)) {
                val nul1 = dataStart + PNG_XMP_KEYWORD.size
                if (b[nul1] == 0.toByte()) {
                    val compFlag = b[nul1 + 1].toInt() and 0xFF
                    // Skip compressionMethod byte, languageTag\0, translatedKeyword\0
                    var p = nul1 + 3
                    val end = dataStart + len
                    while (p < end && b[p] != 0.toByte()) p++
                    p++ // skip NUL after languageTag
                    while (p < end && b[p] != 0.toByte()) p++
                    p++ // skip NUL after translatedKeyword
                    if (p <= end) {
                        val raw = b.copyOfRange(p, end)
                        return if (compFlag == 1) {
                            runCatching {
                                InflaterInputStream(ByteArrayInputStream(raw)).use { zis ->
                                    val maxBytes = 2 * 1024 * 1024
                                    val out = java.io.ByteArrayOutputStream()
                                    val buf = ByteArray(8192)
                                    var total = 0
                                    while (true) {
                                        val n = zis.read(buf)
                                        if (n <= 0) break
                                        total += n
                                        if (total > maxBytes) return@runCatching null
                                        out.write(buf, 0, n)
                                    }
                                    out.toString(StandardCharsets.UTF_8.name())
                                }
                            }.getOrNull()
                        } else {
                            String(raw, StandardCharsets.UTF_8)
                        }
                    }
                }
            }
            pos += 12 + len
        }
        return null
    }

    private fun injectPngXmp(b: ByteArray, xmpBytes: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream(b.size + (xmpBytes?.size ?: 0) + 64)
        out.write(b, 0, 8)

        fun writeXmpChunk() {
            if (xmpBytes == null) return
            val payload = ByteArrayOutputStream(PNG_XMP_KEYWORD.size + 5 + xmpBytes.size)
            payload.write(PNG_XMP_KEYWORD)
            payload.write(0) // NUL after keyword
            payload.write(0) // compressionFlag = 0 (uncompressed)
            payload.write(0) // compressionMethod = 0
            payload.write(0) // empty languageTag NUL
            payload.write(0) // empty translatedKeyword NUL
            payload.write(xmpBytes)
            val data = payload.toByteArray()
            val typeBytes = "iTXt".toByteArray(StandardCharsets.US_ASCII)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value.toInt()
            writeIntBE(out, data.size)
            out.write(typeBytes)
            out.write(data)
            writeIntBE(out, crc)
        }

        var pos = 8
        var inserted = false
        while (pos + 12 <= b.size) {
            val len = readIntBE(b, pos)
            if (len < 0 || pos + 12 + len > b.size) {
                out.write(b, pos, b.size - pos)
                break
            }
            val type = String(b, pos + 4, 4, StandardCharsets.US_ASCII)
            val dataStart = pos + 8
            val isOldXmp = type == "iTXt" &&
                len > PNG_XMP_KEYWORD.size + 1 &&
                startsWith(b, dataStart, PNG_XMP_KEYWORD) &&
                b[dataStart + PNG_XMP_KEYWORD.size] == 0.toByte()
            if (!isOldXmp) {
                out.write(b, pos, 12 + len)
                if (type == "IHDR" && !inserted) {
                    writeXmpChunk()
                    inserted = true
                }
            }
            pos += 12 + len
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------- WebP ----

    private fun isWebp(b: ByteArray): Boolean =
        b.size >= 16 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()

    private fun extractWebpXmp(b: ByteArray): String? {
        var pos = 12
        while (pos + 8 <= b.size) {
            val fourCc = String(b, pos, 4, StandardCharsets.US_ASCII)
            val chunkSize = readIntLE(b, pos + 4)
            if (chunkSize < 0 || pos + 8 + chunkSize > b.size) break
            if (fourCc == "XMP ") {
                return String(b, pos + 8, chunkSize, StandardCharsets.UTF_8)
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
        return null
    }

    private fun injectWebpXmp(b: ByteArray, xmpBytes: ByteArray?): ByteArray? {
        data class Chunk(val fourCc: String, val data: ByteArray)
        val chunks = ArrayList<Chunk>()
        var pos = 12
        while (pos + 8 <= b.size) {
            val fourCc = String(b, pos, 4, StandardCharsets.US_ASCII)
            val chunkSize = readIntLE(b, pos + 4)
            if (chunkSize < 0 || pos + 8 + chunkSize > b.size) return null
            if (fourCc != "XMP ") {
                chunks.add(Chunk(fourCc, b.copyOfRange(pos + 8, pos + 8 + chunkSize)))
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
        if (chunks.isEmpty()) return null

        val hasVp8x = chunks[0].fourCc == "VP8X" && chunks[0].data.size >= 10
        if (xmpBytes != null) {
            if (hasVp8x) {
                val vp8x = chunks[0].data.copyOf()
                vp8x[0] = (vp8x[0].toInt() or 0x04).toByte() // XMP flag bit
                chunks[0] = Chunk("VP8X", vp8x)
            } else {
                val dims = probeWebpSimpleDimensions(chunks[0].fourCc, chunks[0].data) ?: return null
                val vp8x = ByteArray(10)
                var flags = 0x04 // XMP
                if (chunks[0].fourCc == "VP8L" && dims.third) flags = flags or 0x10 // Alpha
                vp8x[0] = flags.toByte()
                val wMinus1 = (dims.first - 1).coerceAtLeast(0)
                val hMinus1 = (dims.second - 1).coerceAtLeast(0)
                vp8x[4] = (wMinus1 and 0xFF).toByte()
                vp8x[5] = ((wMinus1 ushr 8) and 0xFF).toByte()
                vp8x[6] = ((wMinus1 ushr 16) and 0xFF).toByte()
                vp8x[7] = (hMinus1 and 0xFF).toByte()
                vp8x[8] = ((hMinus1 ushr 8) and 0xFF).toByte()
                vp8x[9] = ((hMinus1 ushr 16) and 0xFF).toByte()
                chunks.add(0, Chunk("VP8X", vp8x))
            }
            chunks.add(Chunk("XMP ", xmpBytes))
        } else if (hasVp8x) {
            val vp8x = chunks[0].data.copyOf()
            vp8x[0] = (vp8x[0].toInt() and 0x04.inv()).toByte()
            chunks[0] = Chunk("VP8X", vp8x)
        }

        val body = ByteArrayOutputStream(b.size + (xmpBytes?.size ?: 0) + 32)
        body.write("WEBP".toByteArray(StandardCharsets.US_ASCII))
        for (c in chunks) {
            body.write(c.fourCc.toByteArray(StandardCharsets.US_ASCII))
            writeIntLE(body, c.data.size)
            body.write(c.data)
            if ((c.data.size and 1) == 1) body.write(0)
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream(8 + bodyBytes.size)
        out.write("RIFF".toByteArray(StandardCharsets.US_ASCII))
        writeIntLE(out, bodyBytes.size)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    /** Returns Triple(width, height, hasAlpha) for a simple VP8 / VP8L bitstream chunk. */
    private fun probeWebpSimpleDimensions(fourCc: String, data: ByteArray): Triple<Int, Int, Boolean>? {
        return when (fourCc) {
            "VP8 " -> {
                if (data.size < 10) return null
                // Lossy keyframe start code: 9D 01 2A at bytes 3..5
                if ((data[3].toInt() and 0xFF) != 0x9D ||
                    (data[4].toInt() and 0xFF) != 0x01 ||
                    (data[5].toInt() and 0xFF) != 0x2A
                ) {
                    return null
                }
                val w = ((data[6].toInt() and 0xFF) or ((data[7].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((data[8].toInt() and 0xFF) or ((data[9].toInt() and 0xFF) shl 8)) and 0x3FFF
                if (w <= 0 || h <= 0) null else Triple(w, h, false)
            }
            "VP8L" -> {
                if (data.size < 5 || (data[0].toInt() and 0xFF) != 0x2F) return null
                val bits = (data[1].toInt() and 0xFF) or
                    ((data[2].toInt() and 0xFF) shl 8) or
                    ((data[3].toInt() and 0xFF) shl 16) or
                    ((data[4].toInt() and 0xFF) shl 24)
                val w = (bits and 0x3FFF) + 1
                val h = ((bits ushr 14) and 0x3FFF) + 1
                val alpha = ((bits ushr 28) and 1) != 0
                Triple(w, h, alpha)
            }
            else -> null
        }
    }

    // ----------------------------------------------------------- Helpers ----

    private fun escapeXml(s: String): String = buildString(s.length + 16) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun unescapeXml(s: String): String {
        if (!s.contains('&')) return s
        val numericReplaced = Regex("&#(?:x([0-9a-fA-F]+)|(\\d+));").replace(s) { m ->
            val cp = if (m.groupValues[1].isNotEmpty()) {
                m.groupValues[1].toIntOrNull(16)
            } else {
                m.groupValues[2].toIntOrNull(10)
            }
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        return numericReplaced
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun startsWith(buf: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset < 0 || offset + prefix.size > buf.size) return false
        for (i in prefix.indices) {
            if (buf[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun readIntBE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun writeIntBE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }
}
