package app.pi.bridge

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Lean native Android MediaStore + MediaMetadataRetriever + ImageDecoder engine.
 * Replaces the bloated 2,300-line legacy MediaLibraryEngine and provides dual-system
 * native image processing (`image`) without relying on Termux-incompatible `sharp`.
 */
object MediaLibraryEngine {

    fun list(
        context: Context,
        type: String,
        query: String?,
        album: String?,
        limit: Int,
        offset: Int,
    ): JSONObject {
        val kind = type.trim().lowercase().ifEmpty { "all" }
        val cap = limit.coerceIn(1, 500)
        val skip = offset.coerceAtLeast(0)
        val items = ArrayList<JSONObject>()

        when (kind) {
            "image", "images", "photo" -> queryCollection(
                context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", query, album, cap + skip, items,
            )
            "video", "videos" -> queryCollection(
                context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", query, album, cap + skip, items,
            )
            "audio", "music" -> queryCollection(
                context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio", query, album, cap + skip, items,
            )
            "all" -> {
                val perType = (cap + skip).coerceAtMost(500)
                queryCollection(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", query, album, perType, items)
                queryCollection(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", query, album, perType, items)
                queryCollection(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio", query, album, perType, items)
                items.sortByDescending { it.optLong("dateModifiedSec", 0L) }
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的媒体类型：$type（支持 all / video / image / audio）"),
            )
        }

        val sliced = items.drop(skip).take(cap)
        return JSONObject().apply {
            put("type", kind)
            put("count", sliced.size)
            put("offset", skip)
            put("hasMore", items.size > skip + sliced.size)
            put("items", JSONArray(sliced))
        }
    }

    private fun queryCollection(
        context: Context,
        collection: Uri,
        mediaType: String,
        query: String?,
        album: String?,
        maxRows: Int,
        out: MutableList<JSONObject>,
    ) {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        if (mediaType == "image" || mediaType == "video") {
            projection.add(MediaStore.MediaColumns.WIDTH)
            projection.add(MediaStore.MediaColumns.HEIGHT)
        }
        val durationColumn = when (mediaType) {
            "video" -> MediaStore.Video.VideoColumns.DURATION
            "audio" -> MediaStore.Audio.AudioColumns.DURATION
            else -> null
        }
        if (durationColumn != null) projection.add(durationColumn)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        }

        val selections = ArrayList<String>()
        val args = ArrayList<String>()
        val q = query?.trim().orEmpty()
        if (q.isNotEmpty()) {
            selections.add("${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            args.add("%$q%")
        }
        val alb = album?.trim().orEmpty()
        if (alb.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selections.add("${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} LIKE ?")
            args.add("%$alb%")
        }

        val selection = if (selections.isEmpty()) null else selections.joinToString(" AND ")
        val selectionArgs = if (args.isEmpty()) null else args.toTypedArray()
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        context.contentResolver.query(collection, projection.toTypedArray(), selection, selectionArgs, sortOrder)
            ?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val wIdx = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val hIdx = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val durIdx = if (durationColumn != null) cursor.getColumnIndex(durationColumn) else -1
                val bucketIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                } else {
                    -1
                }

                var count = 0
                while (cursor.moveToNext() && count < maxRows) {
                    val id = cursor.getLong(idIdx)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val obj = JSONObject().apply {
                        put("id", id)
                        put("mediaType", mediaType)
                        put("uri", uri.toString())
                        if (nameIdx >= 0) put("displayName", cursor.getString(nameIdx) ?: "")
                        if (mimeIdx >= 0) put("mimeType", cursor.getString(mimeIdx) ?: "")
                        if (sizeIdx >= 0) put("sizeBytes", cursor.getLong(sizeIdx))
                        if (modIdx >= 0) put("dateModifiedSec", cursor.getLong(modIdx))
                        if (wIdx >= 0 && !cursor.isNull(wIdx)) put("width", cursor.getInt(wIdx))
                        if (hIdx >= 0 && !cursor.isNull(hIdx)) put("height", cursor.getInt(hIdx))
                        if (durIdx >= 0 && !cursor.isNull(durIdx)) put("durationMs", cursor.getLong(durIdx))
                        if (bucketIdx >= 0 && !cursor.isNull(bucketIdx)) put("album", cursor.getString(bucketIdx))
                    }
                    out.add(obj)
                    count++
                }
            }
    }

    fun inspect(context: Context, source: String): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val mime = resolveMime(context, uri, source)

        if (mime.startsWith("image/")) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(context, uri).use { BitmapFactory.decodeStream(it, null, opts) }
            val sizeBytes = resolveSize(context, uri)
            return JSONObject().apply {
                put("source", source)
                put("uri", uri.toString())
                put("kind", "image")
                put("mimeType", opts.outMimeType ?: mime)
                put("width", opts.outWidth)
                put("height", opts.outHeight)
                if (sizeBytes >= 0) put("sizeBytes", sizeBytes)
            }
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val frameCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
            } else {
                null
            }
            val colorTransfer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
            } else {
                null
            }
            val isHdr = colorTransfer == 6 || colorTransfer == 7
            val estimatedFps = if (frameCount != null && durationMs > 0L) {
                (frameCount * 1000.0) / durationMs.toDouble()
            } else {
                null
            }
            val sizeBytes = resolveSize(context, uri)

            JSONObject().apply {
                put("source", source)
                put("uri", uri.toString())
                put("kind", if (hasVideo) "video" else "audio")
                put("mimeType", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: mime)
                put("durationMs", durationMs)
                put("hasVideo", hasVideo)
                put("hasAudio", hasAudio)
                if (width != null) put("width", width)
                if (height != null) put("height", height)
                put("rotation", rotation)
                if (bitrate != null) put("bitrate", bitrate)
                if (frameCount != null) put("frameCount", frameCount)
                if (estimatedFps != null) put("fps", Math.round(estimatedFps * 100.0) / 100.0)
                put("isHdr", isHdr)
                if (sizeBytes >= 0) put("sizeBytes", sizeBytes)
            }
        } catch (error: Exception) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "无法解析媒体元数据：${error.message}"),
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun extractFrames(
        context: Context,
        source: String,
        timestampsMs: List<Long>,
        intervalMs: Long,
        exact: Boolean,
        maxWidth: Int,
        outputDir: String?,
        format: String,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val outDir = MediaPathResolver.resolveOutputDir(context, outputDir, "media-frames")
        val targetMaxWidth = maxWidth.coerceIn(128, 3840)
        val usePng = format.equals("png", ignoreCase = true)
        val ext = if (usePng) "png" else "jpg"
        val compressFormat = if (usePng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val quality = if (usePng) 100 else 86
        val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val times = when {
                timestampsMs.isNotEmpty() -> timestampsMs.take(60)
                intervalMs > 0L && durationMs > 0L -> {
                    val step = intervalMs.coerceAtLeast(100L)
                    val list = ArrayList<Long>()
                    var cur = 0L
                    while (cur <= durationMs && list.size < 60) {
                        list.add(cur)
                        cur += step
                    }
                    list
                }
                durationMs > 0L -> listOf(0L, durationMs / 3, (durationMs * 2) / 3, (durationMs - 100L).coerceAtLeast(0L)).distinct()
                else -> listOf(0L)
            }

            val frames = JSONArray()
            for ((idx, ms) in times.withIndex()) {
                val us = ms.coerceAtLeast(0L) * 1000L
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, option, targetMaxWidth, targetMaxWidth)
                } else {
                    retriever.getFrameAtTime(us, option)?.let { raw -> scaleDown(raw, targetMaxWidth) }
                } ?: continue

                val file = File(outDir, "frame_${idx}_${ms}ms.$ext")
                FileOutputStream(file).use { stream -> bmp.compress(compressFormat, quality, stream) }
                val w = bmp.width
                val h = bmp.height
                bmp.recycle()

                frames.put(
                    JSONObject().apply {
                        put("timestampMs", ms)
                        put("width", w)
                        put("height", h)
                        put("path", MediaPathResolver.toGuestPath(context, file))
                        put("hostPath", file.absolutePath)
                        put("bytes", file.length())
                    },
                )
            }
            JSONObject().apply {
                put("source", source)
                put("durationMs", durationMs)
                put("count", frames.length())
                put("frames", frames)
            }
        } catch (error: Exception) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "抽帧失败：${error.message}"))
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Native dual-system image processor backed by Android [ImageDecoder] + [Bitmap]:
     * resize, crop, rotate, and re-encode (PNG / JPG / WebP) with automatic EXIF orientation.
     * Works identically on both PRoot Ubuntu and native Termux without needing `sharp`.
     */

    /**
     * Extracts [count] evenly spaced keyframes and composites them into a single labeled
     * contact sheet JPG so multimodal models can inspect an entire video in 1 image.
     */
    fun contactSheet(
        context: Context,
        source: String,
        count: Int = 9,
        columns: Int = 3,
        cellWidth: Int = 360,
        outputPath: String? = null,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val n = count.coerceIn(1, 25)
        val cols = columns.coerceIn(1, 6)
        val cw = cellWidth.coerceIn(160, 720)
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            outputPath?.takeIf { it.isNotBlank() },
            "contact_${System.currentTimeMillis()}.jpg",
        )
        val retriever = MediaMetadataRetriever()
        val frames = ArrayList<Pair<Long, Bitmap>>()
        try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            for (i in 0 until n) {
                val ms = if (n == 1 || durationMs <= 0L) durationMs / 2 else (durationMs * i) / (n - 1)
                val us = ms.coerceAtLeast(0L) * 1000L
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, cw, cw)
                } else {
                    retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleDown(it, cw) }
                } ?: continue
                frames.add(ms to bmp)
            }
            if (frames.isEmpty()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法从视频中抽取关键帧：$source"))
            }
            val cellW = frames.maxOf { it.second.width }
            val cellH = frames.maxOf { it.second.height }
            val rows = (frames.size + cols - 1) / cols
            val sheet = Bitmap.createBitmap(cols * cellW, rows * cellH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(sheet)
                canvas.drawColor(Color.BLACK)
                val bgPaint = Paint().apply { color = Color.argb(170, 0, 0, 0) }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = (cellH * 0.08f).coerceIn(14f, 28f)
                }
                for ((idx, pair) in frames.withIndex()) {
                    val (ms, bmp) = pair
                    val x = (idx % cols) * cellW
                    val y = (idx / cols) * cellH
                    canvas.drawBitmap(bmp, x.toFloat(), y.toFloat(), null)
                    val label = String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
                    val tw = textPaint.measureText(label)
                    canvas.drawRect(x + 6f, y + 6f, x + 16f + tw, y + 14f + textPaint.textSize, bgPaint)
                    canvas.drawText(label, x + 11f, y + 8f + textPaint.textSize, textPaint)
                }
                FileOutputStream(outFile).use { sheet.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                return JSONObject().apply {
                    put("source", source)
                    put("durationMs", durationMs)
                    put("frames", frames.size)
                    put("columns", cols)
                    put("rows", rows)
                    put("width", sheet.width)
                    put("height", sheet.height)
                    put("path", MediaPathResolver.toGuestPath(context, outFile))
                    put("hostPath", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            } finally {
                sheet.recycle()
            }
        } finally {
            frames.forEach { it.second.recycle() }
            runCatching { retriever.release() }
        }
    }

    fun processImage(context: Context, spec: JSONObject): JSONObject {
        val source = spec.optString("source").trim()
        if (source.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "image 需要 source 路径或 URI。"))
        }
        val maxSide = spec.optInt("maxSide", 4096).coerceIn(64, 8192)
        val format = spec.optString("format", "jpg").trim().lowercase()
        val quality = spec.optInt("quality", 90).coerceIn(1, 100)
        val ext = when (format) {
            "png" -> "png"
            "webp" -> "webp"
            else -> "jpg"
        }
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "img_${System.currentTimeMillis()}.$ext",
        )

        var bmp = MediaPathResolver.decodeBitmap(context, source, maxSide = maxSide, allowHardware = false)
        try {
            val crop = spec.optJSONArray("crop")
            if (crop != null && crop.length() == 4) {
                val x = crop.optInt(0, 0).coerceIn(0, bmp.width - 1)
                val y = crop.optInt(1, 0).coerceIn(0, bmp.height - 1)
                val cw = crop.optInt(2, bmp.width - x).coerceIn(1, bmp.width - x)
                val ch = crop.optInt(3, bmp.height - y).coerceIn(1, bmp.height - y)
                val cropped = Bitmap.createBitmap(bmp, x, y, cw, ch)
                if (cropped !== bmp) bmp.recycle()
                bmp = cropped
            }

            val rotate = spec.optDouble("rotate", 0.0).toFloat()
            if (rotate != 0f) {
                val matrix = Matrix().apply { postRotate(rotate) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                if (rotated !== bmp) bmp.recycle()
                bmp = rotated
            }

            val targetW = spec.optInt("width", 0)
            val targetH = spec.optInt("height", 0)
            if (targetW > 0 || targetH > 0) {
                val finalW = if (targetW > 0) targetW else (bmp.width * targetH / bmp.height.coerceAtLeast(1)).coerceAtLeast(1)
                val finalH = if (targetH > 0) targetH else (bmp.height * targetW / bmp.width.coerceAtLeast(1)).coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bmp, finalW, finalH, true)
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }

            val compressFormat = when (ext) {
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                else -> Bitmap.CompressFormat.JPEG
            }
            FileOutputStream(outFile).use { stream -> bmp.compress(compressFormat, quality, stream) }
            val outW = bmp.width
            val outH = bmp.height

            return JSONObject().apply {
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                put("width", outW)
                put("height", outH)
                put("format", ext)
                put("bytes", outFile.length())
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    fun importToWorkspace(context: Context, sourceUri: String, destPath: String?): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, sourceUri)
        val fallbackName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "media_${System.currentTimeMillis()}"
        val destFile = MediaPathResolver.resolveOutputFile(context, destPath, AppFileExport.sanitizeName(fallbackName))
        openStream(context, uri).use { input ->
            FileOutputStream(destFile).use { output -> input.copyTo(output) }
        }
        return JSONObject().apply {
            put("uri", uri.toString())
            put("path", MediaPathResolver.toGuestPath(context, destFile))
            put("hostPath", destFile.absolutePath)
            put("bytes", destFile.length())
            put("mimeType", AppFileExport.mimeTypeForFile(destFile))
        }
    }

    fun saveToGallery(
        context: Context,
        sourcePath: String,
        displayName: String?,
        album: String?,
    ): JSONObject {
        val file = MediaPathResolver.resolveExistingFile(context, sourcePath)
        val safeName = AppFileExport.sanitizeName(displayName?.takeIf { it.isNotBlank() } ?: file.name)
        val mime = AppFileExport.mimeTypeForFile(file)
        val albumName = album?.trim()?.takeIf { it.isNotEmpty() } ?: "Pi"

        val (collection, baseDir) = when {
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MUSIC
            else -> {
                return AppFileExport.export(
                    context = context,
                    name = safeName,
                    text = null,
                    base64 = null,
                    mimeType = mime,
                    sourceFile = file,
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$baseDir/$albumName")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法写入系统相册：$safeName"))
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法打开相册输出流。"))
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                if (error is DeviceActionException) throw error
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "写入系统相册失败：${error.message}"))
            }
            return JSONObject().apply {
                put("uri", uri.toString())
                put("displayName", safeName)
                put("mimeType", mime)
                put("location", "$baseDir/$albumName")
                put("bytes", file.length())
            }
        }

        @Suppress("DEPRECATION")
        val targetDir = File(Environment.getExternalStoragePublicDirectory(baseDir), albumName).apply { mkdirs() }
        val target = File(targetDir, safeName)
        file.inputStream().use { input -> FileOutputStream(target).use { out -> input.copyTo(out) } }
        return JSONObject().apply {
            put("uri", Uri.fromFile(target).toString())
            put("displayName", safeName)
            put("mimeType", mime)
            put("location", target.absolutePath)
            put("bytes", target.length())
        }
    }

    /**
     * Lightweight PCM-16 peak sampler used by `PiMediaPlayer` for audio playback waveform bars.
     */
    fun extractAudioWaveformPeaks(context: Context, source: String, buckets: Int = 48): List<Float> {
        val count = buckets.coerceIn(8, 128)
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(context, uri, null)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            if (audioTrack < 0 || format == null) return emptyList()
            extractor.selectTrack(audioTrack)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else {
                1L
            }
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return emptyList()
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val peaks = FloatArray(count)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var steps = 0

            while (!outputDone && steps < 4000) {
                steps++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        val bucket = ((info.presentationTimeUs.coerceAtLeast(0L) * count) / durationUs)
                            .toInt().coerceIn(0, count - 1)
                        var localMax = 0
                        var pos = info.offset
                        val end = info.offset + info.size
                        while (pos + 1 < end) {
                            val sample = abs(outBuf.getShort(pos).toInt())
                            if (sample > localMax) localMax = sample
                            pos += 8
                        }
                        val norm = (localMax / 32767f).coerceIn(0f, 1f)
                        if (norm > peaks[bucket]) peaks[bucket] = norm
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            peaks.toList()
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun openStream(context: Context, uri: Uri) =
        if (uri.scheme == "file") {
            File(uri.path ?: "").inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法打开媒体流：$uri"))
        }

    private fun resolveMime(context: Context, uri: Uri, raw: String): String {
        if (uri.scheme == "content") {
            context.contentResolver.getType(uri)?.let { if (it.isNotBlank()) return it }
        }
        return AppFileExport.mimeTypeForFileName(uri.path ?: raw)
    }

    private fun resolveSize(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path ?: "").length()
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme != "content") return null
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    private fun scaleDown(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth) return src
        val ratio = maxWidth.toFloat() / src.width.toFloat()
        val dst = Bitmap.createScaledBitmap(src, maxWidth, (src.height * ratio).toInt().coerceAtLeast(1), true)
        if (dst !== src) src.recycle()
        return dst
    }
}
