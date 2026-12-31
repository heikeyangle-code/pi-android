package app.pi.bridge.studio.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Base64
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.studio.PiStudioEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Native Android hardware & asset handlers backing the official `@hyperframes/studio-server`
 * and Pi Agent's live WebMCP bridge.
 *
 * Registered under `/app/studio/editor/` on `DeviceBridgeRouter`:
 *  - `thumbnail`: Android `MediaMetadataRetriever` / `BitmapFactory` / `PiStudioEngine.still`
 *                 (also powers exact full-resolution PNG freeze-frame extraction)
 *  - `audio_peaks`: Android `MediaExtractor` + `MediaCodec` (`MediaAnalyzerEngine.analyzeAudio`)
 *  - `audio_loudness`: Native ITU-R BS.1770-5 integrated LUFS & true-peak measurement
 *  - `audio_pcm`: Hardware `MediaExtractor` + `MediaCodec` resampled IEEE float32 PCM decode
 *  - `fonts`: Scans Android `/system/fonts`, `/product/fonts`, `/system_ext/fonts`
 *  - `export_progress`: Receives real-time render progress updates for native floating/bubble UI
 *  - `registry`: All 461 offline bundled HyperFrames blocks (`StudioRegistryUnpacker`)
 *  - `webmcp`: Invokes any of the 12 official upstream Studio WebMCP tools live in the open WebView
 */
object StudioBridgeHandlers {

    /**
     * Live UI hook registered while Studio WebView is ready; returns JSON result for
     * WebMCP `list` or `call` operations. Null when Studio is closed or not ready.
     */
    @Volatile
    var liveWebMcpExecutor: ((action: String, toolName: String?, argsJson: String) -> JSONObject)? = null

    /**
     * Live UI hook receiving real-time export progress ticks from `studio-server.bundle.mjs`.
     */
    @Volatile
    var onExportProgress: ((isRunning: Boolean, progress: Int, stage: String) -> Unit)? = null

    @Volatile
    private var cachedSystemFonts: Map<String, File>? = null

    private val VIDEO_EXTS = setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")
    private val FONT_EXTS = setOf("ttf", "otf", "ttc")
    private const val MAX_PCM_BYTES = 24 * 1024 * 1024 // 24 MiB safety cap (~125s mono 48kHz f32)
    private const val MAX_FONT_FILE_BYTES = 24 * 1024 * 1024

    fun handleThumbnail(context: Context, params: JSONObject): JSONObject {
        val kind = params.optString("kind", "media").lowercase()
        val fullRes = params.optBoolean("fullRes", false)
        val exact = params.optBoolean("exact", false)
        val outFormat = params.optString("format", "jpeg").lowercase()
        val isPng = outFormat == "png"
        val rawWidth = params.optInt("width", 240).coerceAtLeast(64)
        val rawHeight = params.optInt("height", 135).coerceAtLeast(64)
        val maxEdgeCap = if (fullRes) 3840 else 1280
        val longEdge = max(rawWidth, rawHeight)
        val scale = if (longEdge > maxEdgeCap) maxEdgeCap.toDouble() / longEdge.toDouble() else 1.0
        val targetWidth = (rawWidth * scale).roundToInt().coerceIn(64, maxEdgeCap)
        val targetHeight = (rawHeight * scale).roundToInt().coerceIn(64, maxEdgeCap)

        if (kind == "composition") {
            val rawDir = params.optString("projectDir", "").trim()
            val compPath = params.optString("compPath", "index.html").trim().ifEmpty { "index.html" }
            val seekSec = params.optDouble("seekSec", 0.5).coerceAtLeast(0.0)
            val timeMs = (seekSec * 1000.0).roundToLong().coerceAtLeast(0L)
            val format = if (isPng) "png" else "jpg"
            val projectDir = MediaPathResolver.resolveExistingFile(context, rawDir)
            val outFile = File(
                context.cacheDir,
                "hf-studio-thumb-${System.nanoTime()}.$format",
            )
            return try {
                val spec = JSONObject()
                    .put("projectDir", projectDir.absolutePath)
                    .put("htmlPath", File(projectDir, compPath).absolutePath)
                    .put("timeMs", timeMs)
                    .put("width", targetWidth)
                    .put("height", targetHeight)
                    .put("format", format)
                    .put("outputPath", outFile.absolutePath)
                PiStudioEngine.still(context, spec)
                if (!outFile.isFile || outFile.length() == 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧缩略图未生成"))
                }
                val bytes = outFile.readBytes()
                JSONObject()
                    .put("mime", if (isPng) "image/png" else "image/jpeg")
                    .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .put("bytes", bytes.size)
            } finally {
                runCatching { outFile.delete() }
            }
        }

        val rawPath = params.optString("path", "").trim()
        val mediaFile = MediaPathResolver.resolveExistingFile(context, rawPath)
        val ext = mediaFile.extension.lowercase()
        val bitmap: Bitmap? = if (ext in VIDEO_EXTS) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(mediaFile.absolutePath)
                val seekUs = (params.optDouble("seekSec", 0.25) * 1_000_000.0).toLong().coerceAtLeast(0L)
                val rawBmp = if (exact) {
                    retriever.getFrameAtTime(seekUs, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(seekUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(0L)
                } else {
                    retriever.getFrameAtTime(seekUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(0L)
                }
                rawBmp?.let { bmp ->
                    if (fullRes) scaleDown(bmp, 3840) else scaleDown(bmp, targetWidth)
                }
            } finally {
                runCatching { retriever.release() }
            }
        } else {
            decodeScaledImage(mediaFile, if (fullRes) 3840 else targetWidth)
        }

        if (bitmap == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法解码缩略图：${mediaFile.name}"))
        }
        return try {
            val out = ByteArrayOutputStream(if (isPng) 128 * 1024 else 24 * 1024)
            if (isPng) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } else {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            val bytes = out.toByteArray()
            JSONObject()
                .put("mime", if (isPng) "image/png" else "image/jpeg")
                .put("width", bitmap.width)
                .put("height", bitmap.height)
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
        } finally {
            bitmap.recycle()
        }
    }

    fun handleAudioPeaks(context: Context, params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        val mode = params.optString("mode", "waveform").lowercase()
        val mediaFile = MediaPathResolver.resolveExistingFile(context, rawPath)
        val buckets = if (mode == "peaks") 400 else 600
        val report = MediaAnalyzerEngine.analyzeAudio(
            context = context,
            source = mediaFile.absolutePath,
            waveformBuckets = buckets,
            computeBeats = false,
        )
        val peaks = report.waveformPeaks
        val arr = JSONArray()
        for (p in peaks) {
            arr.put(((p.coerceIn(0f, 1f) * 1000f).roundToInt()) / 1000.0)
        }
        return if (mode == "peaks") {
            val durationSec = (report.durationMs / 1000.0).coerceAtLeast(0.05)
            val binSec = (durationSec / peaks.size.coerceAtLeast(1)).coerceAtLeast(0.05)
            JSONObject()
                .put("binSeconds", binSec)
                .put("bins", arr)
                .put("durationMs", report.durationMs)
        } else {
            JSONObject()
                .put("peaks", arr)
                .put("durationMs", report.durationMs)
                .put("sampleRate", report.sampleRate)
        }
    }

    fun handleAudioLoudness(context: Context, params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        val mediaFile = MediaPathResolver.resolveExistingFile(context, rawPath)
        val mediaStartSec = params.optDouble("mediaStart", 0.0)
            .takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val durationSec = if (params.has("duration") && !params.isNull("duration")) {
            params.optDouble("duration", -1.0).takeIf { it.isFinite() && it > 0.0 } ?: -1.0
        } else {
            -1.0
        }
        val startMs = if (mediaStartSec > 0.0) (mediaStartSec * 1000.0).roundToLong() else -1L
        val endMs = if (durationSec > 0.0) {
            (startMs.coerceAtLeast(0L) + (durationSec * 1000.0).roundToLong()).coerceAtLeast(1L)
        } else {
            -1L
        }
        val report = MediaAnalyzerEngine.analyzeAudio(
            context = context,
            source = mediaFile.absolutePath,
            startMs = startMs,
            endMs = endMs,
            waveformBuckets = 64,
            computeBeats = false,
        )
        return JSONObject()
            .put("integratedLufs", report.integratedLufs)
            .put("truePeakDbfs", report.truePeakDbtp)
            .put("samplePeakDbfs", report.samplePeakDbfs)
            .put("loudnessRangeLu", report.loudnessRangeLu)
            .put("durationMs", report.durationMs)
    }

    fun handleAudioPcm(context: Context, params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        val mediaFile = MediaPathResolver.resolveExistingFile(context, rawPath)
        val targetRate = params.optInt("rate", 48_000).let { if (it == 24_000) 24_000 else 48_000 }
        val keepAllChannels = params.optString("channels", "mono").equals("all", ignoreCase = true)

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(mediaFile.absolutePath)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) {
                return JSONObject().put("noAudio", true)
            }
            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: return JSONObject().put("noAudio", true)
            var srcRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            } else {
                48_000
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                1
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val outChannels = if (keepAllChannels) srcChannels.coerceIn(1, 2) else 1
            val pcmOut = ByteArrayOutputStream(64 * 1024)
            val f32Buf = ByteBuffer.allocate(4 * outChannels).order(ByteOrder.LITTLE_ENDIAN)
            val info = MediaCodec.BufferInfo()

            var inputDone = false
            var outputDone = false
            var resamplePhase = 0.0
            val prevFrame = FloatArray(outChannels)
            var hasPrevFrame = false

            while (!outputDone && pcmOut.size() < MAX_PCM_BYTES) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = decoder.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val slice = outBuf.duplicate().apply {
                                position(info.offset)
                                limit(info.offset + info.size)
                                order(ByteOrder.LITTLE_ENDIAN)
                            }
                            val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                            val frameBytes = bytesPerSample * srcChannels
                            val frameCount = if (frameBytes > 0) info.size / frameBytes else 0
                            val curFrame = FloatArray(outChannels)
                            val step = srcRate.toDouble() / targetRate.toDouble()

                            fun readSampleFloat(): Float = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                slice.float.coerceIn(-1f, 1f)
                            } else {
                                (slice.short.toFloat() / 32768f).coerceIn(-1f, 1f)
                            }

                            for (f in 0 until frameCount) {
                                if (pcmOut.size() >= MAX_PCM_BYTES) break
                                if (outChannels == 1) {
                                    var sum = 0f
                                    for (ch in 0 until srcChannels) {
                                        sum += readSampleFloat()
                                    }
                                    curFrame[0] = sum / srcChannels.toFloat()
                                } else {
                                    var left = 0f
                                    var right = 0f
                                    for (ch in 0 until srcChannels) {
                                        val s = readSampleFloat()
                                        if (ch == 0) left = s else if (ch == 1) right = s
                                    }
                                    curFrame[0] = left
                                    curFrame[1] = if (srcChannels >= 2) right else left
                                }

                                if (srcRate == targetRate) {
                                    f32Buf.clear()
                                    for (ch in 0 until outChannels) f32Buf.putFloat(curFrame[ch])
                                    pcmOut.write(f32Buf.array(), 0, 4 * outChannels)
                                } else {
                                    if (!hasPrevFrame) {
                                        System.arraycopy(curFrame, 0, prevFrame, 0, outChannels)
                                        hasPrevFrame = true
                                    }
                                    while (resamplePhase < 1.0 && pcmOut.size() < MAX_PCM_BYTES) {
                                        val frac = resamplePhase.toFloat()
                                        f32Buf.clear()
                                        for (ch in 0 until outChannels) {
                                            val interp = prevFrame[ch] + (curFrame[ch] - prevFrame[ch]) * frac
                                            f32Buf.putFloat(interp.coerceIn(-1f, 1f))
                                        }
                                        pcmOut.write(f32Buf.array(), 0, 4 * outChannels)
                                        resamplePhase += step
                                    }
                                    resamplePhase -= 1.0
                                    System.arraycopy(curFrame, 0, prevFrame, 0, outChannels)
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val bytes = pcmOut.toByteArray()
            return JSONObject()
                .put("sampleRate", targetRate)
                .put("channels", outChannels)
                .put("bytes", bytes.size)
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    fun handleSystemFonts(params: JSONObject): JSONObject {
        val action = params.optString("action", "list").lowercase()
        val fontMap = getOrScanSystemFonts()
        if (action == "file") {
            val requested = params.optString("family", "").trim()
            if (requested.isEmpty()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 family 参数"))
            }
            val file = fontMap[requested]
                ?: fontMap.entries.firstOrNull { it.key.equals(requested, ignoreCase = true) }?.value
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "未找到系统字体：$requested"))
            if (!file.isFile || !file.canRead()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "系统字体不可读：${file.name}"))
            }
            if (file.length() > MAX_FONT_FILE_BYTES) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "系统字体文件过大：${file.name}"))
            }
            val bytes = file.readBytes()
            return JSONObject()
                .put("family", requested)
                .put("format", file.extension.lowercase())
                .put("bytes", bytes.size)
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        val arr = JSONArray()
        for (family in fontMap.keys.sortedBy { it.lowercase() }) {
            arr.put(family)
        }
        return JSONObject().put("fonts", arr).put("count", fontMap.size)
    }

    fun handleExportProgress(params: JSONObject): JSONObject {
        val isRunning = params.optBoolean("isRunning", false)
        val progress = params.optInt("progress", 0).coerceIn(0, 100)
        val stage = params.optString("stage", "").trim()
        onExportProgress?.invoke(isRunning, progress, stage)
        return JSONObject().put("ok", true)
    }

    fun handleRegistry(context: Context, params: JSONObject): JSONObject {
        val action = params.optString("action", "list").lowercase()
        if (action == "install") {
            val rawDir = params.optString("projectDir", "").trim()
            val blockName = params.optString("blockName", "").trim()
            if (rawDir.isEmpty() || blockName.isEmpty()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 projectDir 或 blockName"))
            }
            val projectDir = MediaPathResolver.resolveExistingFile(context, rawDir)
            val res = StudioRegistryUnpacker.installRegistryItem(context, projectDir, blockName)
            if (!res.ok) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, res.error ?: "安装模块失败"))
            }
            val catalogItem = StudioRegistryUnpacker.loadCatalog(context).firstOrNull { it.name == blockName }
            return JSONObject()
                .put("ok", true)
                .put("written", JSONArray(res.filesWritten))
                .put("entryRelativePath", res.entryRelativePath ?: "")
                .put("block", catalogItemToJson(catalogItem, blockName))
        }

        val items = StudioRegistryUnpacker.loadCatalog(context)
        val arr = JSONArray()
        for (item in items) {
            arr.put(catalogItemToJson(item, item.name))
        }
        return JSONObject().put("items", arr).put("count", items.size)
    }

    fun handleWebMcp(params: JSONObject): JSONObject {
        val executor = liveWebMcpExecutor
            ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.NOT_FOUND,
                    "视频工作室（Studio）当前未打开或尚未就绪。请先在 App 顶栏菜单打开视频工作室后再调用实时编辑器工具。",
                ),
            )
        val action = params.optString("action", "call").lowercase()
        val toolName = params.optString("tool", "").trim().takeIf { it.isNotEmpty() }
        val argsObj = params.optJSONObject("arguments") ?: JSONObject()
        return executor(action, toolName, argsObj.toString())
    }

    private fun getOrScanSystemFonts(): Map<String, File> {
        cachedSystemFonts?.let { return it }
        val found = LinkedHashMap<String, File>()
        val fontDirs = listOf(
            File("/system/fonts"),
            File("/product/fonts"),
            File("/system_ext/fonts"),
        )
        for (dir in fontDirs) {
            val files = dir.listFiles() ?: continue
            files.sortBy { it.name }
            for (file in files) {
                if (!file.isFile || !file.canRead()) continue
                val ext = file.extension.lowercase()
                if (ext !in FONT_EXTS) continue
                val family = extractFontFamilyName(file) ?: deriveFamilyFromFilename(file.nameWithoutExtension)
                if (family.isBlank()) continue
                val existing = found[family]
                if (existing == null || isPreferredRegularFont(file.name, existing.name)) {
                    found[family] = file
                }
            }
        }
        cachedSystemFonts = found
        return found
    }

    private fun isPreferredRegularFont(candidate: String, current: String): Boolean {
        val cLower = candidate.lowercase()
        val curLower = current.lowercase()
        val candRegular = cLower.contains("regular") && !cLower.contains("italic")
        val curRegular = curLower.contains("regular") && !curLower.contains("italic")
        return candRegular && !curRegular
    }

    private fun deriveFamilyFromFilename(stem: String): String {
        val cleaned = stem
            .replace(Regex("-(Regular|Bold|Italic|BoldItalic|Medium|Light|Thin|Black|Condensed|Variable).*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned
    }

    /**
     * Lightweight SFNT `name` table reader (supports TTF/OTF and TTC offset 0) extracting
     * nameID 16 (Typographic Family) or nameID 1 (Font Family) without native JNI dependencies.
     */
    private fun extractFontFamilyName(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 16) return@use null
            val tag = ByteArray(4)
            raf.readFully(tag)
            val tagStr = String(tag, Charsets.US_ASCII)
            val sfntOffset = if (tagStr == "ttcf") {
                raf.seek(12)
                raf.readInt().toLong() and 0xFFFFFFFFL
            } else {
                0L
            }
            if (sfntOffset + 12 > len) return@use null
            raf.seek(sfntOffset + 4)
            val numTables = raf.readUnsignedShort()
            raf.seek(sfntOffset + 12)

            var nameOffset = -1L
            var nameLength = 0L
            val recTag = ByteArray(4)
            for (i in 0 until numTables) {
                if (raf.filePointer + 16 > len) break
                raf.readFully(recTag)
                raf.skipBytes(4) // checksum
                val offset = raf.readInt().toLong() and 0xFFFFFFFFL
                val tableLen = raf.readInt().toLong() and 0xFFFFFFFFL
                if (String(recTag, Charsets.US_ASCII) == "name") {
                    nameOffset = offset
                    nameLength = tableLen
                    break
                }
            }
            if (nameOffset < 0 || nameOffset + 6 > len || nameLength <= 6) return@use null

            raf.seek(nameOffset)
            raf.skipBytes(2) // format
            val count = raf.readUnsignedShort().coerceAtMost(512)
            val stringStorageOffset = nameOffset + raf.readUnsignedShort().toLong()

            var preferred: String? = null
            var fallback: String? = null
            for (i in 0 until count) {
                val recPos = nameOffset + 6 + i * 12L
                if (recPos + 12 > len) break
                raf.seek(recPos)
                val platformId = raf.readUnsignedShort()
                val encodingId = raf.readUnsignedShort()
                val languageId = raf.readUnsignedShort()
                val nameId = raf.readUnsignedShort()
                val strLen = raf.readUnsignedShort()
                val strOff = raf.readUnsignedShort()
                if (nameId != 1 && nameId != 16) continue
                if (strLen <= 0 || strLen > 256) continue
                val absStrPos = stringStorageOffset + strOff
                if (absStrPos + strLen > len) continue

                raf.seek(absStrPos)
                val raw = ByteArray(strLen)
                raf.readFully(raw)
                val decoded = when {
                    platformId == 3 || platformId == 0 -> String(raw, Charsets.UTF_16BE)
                    platformId == 1 && encodingId == 0 -> String(raw, Charsets.ISO_8859_1)
                    else -> continue
                }.trim()
                if (decoded.isEmpty() || decoded.startsWith(".")) continue
                if (nameId == 16 && (platformId == 3 && languageId == 0x0409)) {
                    return@use decoded
                }
                if (nameId == 16 && preferred == null) {
                    preferred = decoded
                } else if (nameId == 1 && fallback == null) {
                    fallback = decoded
                }
            }
            preferred ?: fallback
        }
    }.getOrNull()

    private fun catalogItemToJson(item: StudioCatalogItem?, fallbackName: String): JSONObject {
        if (item == null) {
            return JSONObject()
                .put("name", fallbackName)
                .put("title", fallbackName)
                .put("type", "hyperframes:component")
                .put("description", "")
                .put("tags", JSONArray())
        }
        return JSONObject()
            .put("name", item.name)
            .put("title", item.title)
            .put("type", item.rawType)
            .put("description", item.description)
            .put("tags", JSONArray(item.tags))
            .put("preview", item.previewUrl)
    }

    private fun decodeScaledImage(file: File, maxWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (maxWidth > 1280) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return scaleDown(decoded, maxWidth)
    }

    private fun scaleDown(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth || src.width <= 0) return src
        val ratio = maxWidth.toFloat() / src.width.toFloat()
        val h = (src.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, maxWidth, h, true)
        if (scaled !== src) src.recycle()
        return scaled
    }
}
