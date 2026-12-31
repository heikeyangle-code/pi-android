package app.pi.bridge.studio.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Native Android hardware & asset handlers backing the official `@hyperframes/studio-server`
 * and Pi Agent's live WebMCP bridge.
 *
 * Registered under `/app/studio/editor/` on `DeviceBridgeRouter`:
 *  - `thumbnail`: Android `MediaMetadataRetriever` / `BitmapFactory` / `PiStudioEngine.still`
 *  - `audio_peaks`: Android `MediaExtractor` + `MediaCodec` (`MediaAnalyzerEngine.analyzeAudio`)
 *  - `registry`: All 461 offline bundled HyperFrames blocks (`StudioRegistryUnpacker`)
 *  - `webmcp`: Invokes any of the 12 official upstream Studio WebMCP tools live in the open WebView
 */
object StudioBridgeHandlers {

    /**
     * Live UI hook registered while Studio WebView is open; returns JSON string result for
     * WebMCP `list` or `call` operations. Null when Studio is closed.
     */
    @Volatile
    var liveWebMcpExecutor: ((action: String, toolName: String?, argsJson: String) -> JSONObject)? = null

    fun handleThumbnail(context: Context, params: JSONObject): JSONObject {
        val kind = params.optString("kind", "media").lowercase()
        val rawWidth = params.optInt("width", 240).coerceAtLeast(64)
        val rawHeight = params.optInt("height", 135).coerceAtLeast(64)
        val longEdge = max(rawWidth, rawHeight)
        val scale = if (longEdge > 1280) 1280.0 / longEdge.toDouble() else 1.0
        val targetWidth = (rawWidth * scale).roundToInt().coerceIn(64, 1280)
        val targetHeight = (rawHeight * scale).roundToInt().coerceIn(64, 1280)

        if (kind == "composition") {
            val rawDir = params.optString("projectDir", "").trim()
            val compPath = params.optString("compPath", "index.html").trim().ifEmpty { "index.html" }
            val seekSec = params.optDouble("seekSec", 0.5).coerceAtLeast(0.0)
            val timeMs = (seekSec * 1000.0).roundToLong().coerceAtLeast(0L)
            val format = if (params.optString("format", "jpeg") == "png") "png" else "jpg"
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
                    .put("mime", if (format == "png") "image/png" else "image/jpeg")
                    .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .put("bytes", bytes.size)
            } finally {
                runCatching { outFile.delete() }
            }
        }

        val rawPath = params.optString("path", "").trim()
        val mediaFile = MediaPathResolver.resolveExistingFile(context, rawPath)

        val ext = mediaFile.extension.lowercase()
        val bitmap: Bitmap? = if (ext in setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(mediaFile.absolutePath)
                val seekUs = (params.optDouble("seekSec", 0.25) * 1_000_000.0).toLong().coerceAtLeast(0L)
                val rawBmp = retriever.getFrameAtTime(seekUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L)
                rawBmp?.let { scaleDown(it, targetWidth) }
            } finally {
                runCatching { retriever.release() }
            }
        } else {
            decodeScaledImage(mediaFile, targetWidth)
        }

        if (bitmap == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法解码缩略图：${mediaFile.name}"))
        }
        return try {
            val out = ByteArrayOutputStream(24 * 1024)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            val bytes = out.toByteArray()
            JSONObject()
                .put("mime", "image/jpeg")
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
                    "视频工作室（Studio）当前未打开。请先在 App 顶栏菜单打开视频工作室后再调用实时编辑器工具。",
                ),
            )
        val action = params.optString("action", "call").lowercase()
        val toolName = params.optString("tool", "").trim().takeIf { it.isNotEmpty() }
        val argsObj = params.optJSONObject("arguments") ?: JSONObject()
        return executor(action, toolName, argsObj.toString())
    }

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
            inPreferredConfig = Bitmap.Config.RGB_565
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
