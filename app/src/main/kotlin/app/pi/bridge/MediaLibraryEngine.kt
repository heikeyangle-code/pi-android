package app.pi.bridge

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Native Android MediaStore + MediaMetadataRetriever + MediaExtractor engine:
 *  - Query device images, videos, and audio with structured metadata.
 *  - Inspect resolution, rotation, duration, FPS, bitrate, per-track codec/audio/subtitle metadata, and HDR color transfer.
 *  - Extract scaled keyframes directly into the Linux guest workspace so multimodal models
 *    can inspect footage before editing.
 *  - Copy MediaStore assets into the workspace, or publish rendered MP4/PNG/JPG/M4A files
 *    back into the system Gallery via MediaStore (`IS_PENDING` on API 29+).
 */
object MediaLibraryEngine {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val ALL_PER_TYPE_MAX_CAP = 5000

    fun list(
        context: Context,
        type: String,
        query: String?,
        album: String?,
        limit: Int,
        offset: Int,
    ): JSONObject {
        val kind = type.trim().lowercase().ifEmpty { "all" }
        val cap = limit.coerceIn(1, 1000)
        val skip = offset.coerceAtLeast(0)
        val items = ArrayList<JSONObject>()

        val sliced: List<JSONObject>
        val hasMore: Boolean

        when (kind) {
            "image", "images", "photo" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "image",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    out = items,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "video", "videos" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "video",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    out = items,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "audio", "music" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "audio",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    out = items,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "all" -> {
                val perType = (cap + skip + 1).coerceAtMost(ALL_PER_TYPE_MAX_CAP)
                queryCollection(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", query, album, perType, 0, items)
                queryCollection(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", query, album, perType, 0, items)
                queryCollection(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio", query, album, perType, 0, items)
                items.sortByDescending { it.optLong("dateModifiedSec", 0L) }
                sliced = items.drop(skip).take(cap)
                hasMore = items.size > skip + sliced.size
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的媒体类型：$type（支持 all / video / image / audio）"),
            )
        }

        return JSONObject().apply {
            put("type", kind)
            put("count", sliced.size)
            put("offset", skip)
            put("hasMore", hasMore)
            put("items", JSONArray(sliced))
        }
    }

    private fun queryCollection(
        context: Context,
        collection: Uri,
        mediaType: String,
        query: String?,
        album: String?,
        limitRows: Int,
        offsetRows: Int,
        out: MutableList<JSONObject>,
    ) {
        val bucketColumn: String? = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
            mediaType == "image" -> MediaStore.Images.Media.BUCKET_DISPLAY_NAME
            mediaType == "video" -> MediaStore.Video.Media.BUCKET_DISPLAY_NAME
            else -> null
        }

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
        if (mediaType == "video" || mediaType == "audio") {
            projection.add(MediaStore.MediaColumns.DURATION)
        }
        if (bucketColumn != null) {
            projection.add(bucketColumn)
        }

        val selections = ArrayList<String>()
        val args = ArrayList<String>()
        val q = query?.trim().orEmpty()
        if (q.isNotEmpty()) {
            selections.add("${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'")
            args.add("%${escapeLike(q)}%")
        }
        val alb = album?.trim().orEmpty()
        if (alb.isNotEmpty() && bucketColumn != null) {
            selections.add("$bucketColumn LIKE ? ESCAPE '\\'")
            args.add("%${escapeLike(alb)}%")
        }

        val selection = if (selections.isEmpty()) null else selections.joinToString(" AND ")
        val selectionArgs = if (args.isEmpty()) null else args.toTypedArray()

        val useBundlePaging = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val cursor = if (useBundlePaging) {
            val queryArgs = Bundle().apply {
                if (selection != null) putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                if (selectionArgs != null) putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                putInt(ContentResolver.QUERY_ARG_LIMIT, limitRows)
                if (offsetRows > 0) putInt(ContentResolver.QUERY_ARG_OFFSET, offsetRows)
            }
            context.contentResolver.query(collection, projection.toTypedArray(), queryArgs, null)
        } else {
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            context.contentResolver.query(collection, projection.toTypedArray(), selection, selectionArgs, sortOrder)
        }

        cursor?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val wIdx = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val hIdx = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            val durIdx = c.getColumnIndex(MediaStore.MediaColumns.DURATION)
            val bucketIdx = if (bucketColumn != null) c.getColumnIndex(bucketColumn) else -1

            if (!useBundlePaging && offsetRows > 0) {
                if (!c.moveToPosition(offsetRows - 1)) return
            }

            var count = 0
            while (c.moveToNext() && count < limitRows) {
                val id = c.getLong(idIdx)
                val uri = ContentUris.withAppendedId(collection, id)
                val obj = JSONObject().apply {
                    put("id", id)
                    put("mediaType", mediaType)
                    put("uri", uri.toString())
                    if (nameIdx >= 0) put("displayName", c.getString(nameIdx) ?: "")
                    if (mimeIdx >= 0) put("mimeType", c.getString(mimeIdx) ?: "")
                    if (sizeIdx >= 0) put("sizeBytes", c.getLong(sizeIdx))
                    if (modIdx >= 0) put("dateModifiedSec", c.getLong(modIdx))
                    if (wIdx >= 0 && !c.isNull(wIdx)) put("width", c.getInt(wIdx))
                    if (hIdx >= 0 && !c.isNull(hIdx)) put("height", c.getInt(hIdx))
                    if (durIdx >= 0 && !c.isNull(durIdx)) put("durationMs", c.getLong(durIdx))
                    if (bucketIdx >= 0 && !c.isNull(bucketIdx)) put("album", c.getString(bucketIdx))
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
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, "无法解码图片尺寸或图片已损坏：$source"),
                )
            }
            val rotation = readImageExifRotation(context, uri)
            val sizeBytes = resolveSize(context, uri)
            return JSONObject().apply {
                put("source", source)
                put("uri", uri.toString())
                put("kind", "image")
                put("mimeType", opts.outMimeType ?: mime)
                put("width", opts.outWidth)
                put("height", opts.outHeight)
                put("rotation", rotation)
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
            val isHdr = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
            val estimatedFps = if (frameCount != null && durationMs > 0L) {
                (frameCount * 1000.0) / durationMs.toDouble()
            } else {
                null
            }
            val tracks = extractTracksMetadata(context, uri)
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
                put("tracks", tracks)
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
        quality: Int? = null,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val outDir = MediaPathResolver.resolveOutputDir(context, outputDir, "media-frames")
        val targetMaxWidth = maxWidth.coerceIn(128, 3840)

        val fmt = format.trim().lowercase()
        val (ext, compressFormat, defaultQuality) = when (fmt) {
            "png" -> Triple("png", Bitmap.CompressFormat.PNG, 100)
            "webp" -> {
                val webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                Triple("webp", webpFmt, 86)
            }
            "jpeg", "jpg", "" -> Triple("jpg", Bitmap.CompressFormat.JPEG, 86)
            else -> Triple("jpg", Bitmap.CompressFormat.JPEG, 86)
        }
        val compressQuality = (quality ?: defaultQuality).coerceIn(1, 100)

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val displayW = if (rot == 90 || rot == 270) rawH else rawW
            val displayH = if (rot == 90 || rot == 270) rawW else rawH
            val (dstW, dstH) = if (displayW > 0 && displayH > 0) {
                if (displayW <= targetMaxWidth) {
                    displayW to displayH
                } else {
                    val scale = targetMaxWidth.toDouble() / displayW.toDouble()
                    targetMaxWidth to (displayH * scale).toInt().coerceAtLeast(1)
                }
            } else {
                targetMaxWidth to (targetMaxWidth * 2)
            }

            val times = when {
                timestampsMs.isNotEmpty() -> timestampsMs.take(120)
                intervalMs > 0L && durationMs > 0L -> {
                    val step = intervalMs.coerceAtLeast(100L)
                    val list = ArrayList<Long>()
                    var cur = 0L
                    while (cur <= durationMs && list.size < 120) {
                        list.add(cur)
                        cur += step
                    }
                    list
                }
                durationMs > 0L -> listOf(0L, durationMs / 3, (durationMs * 2) / 3, (durationMs - 100L).coerceAtLeast(0L)).distinct()
                else -> listOf(0L)
            }

            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val frames = JSONArray()
            for ((idx, ms) in times.withIndex()) {
                val us = ms.coerceAtLeast(0L) * 1000L
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, option, dstW, dstH)
                } else {
                    retriever.getFrameAtTime(us, option)?.let { raw ->
                        scaleDown(raw, targetMaxWidth)
                    }
                } ?: continue

                val file = File(outDir, "frame_${idx}_${ms}ms.$ext")
                val w: Int
                val h: Int
                try {
                    BufferedOutputStream(FileOutputStream(file), COPY_BUFFER_BYTES).use { stream ->
                        bmp.compress(compressFormat, compressQuality, stream)
                    }
                    w = bmp.width
                    h = bmp.height
                } finally {
                    bmp.recycle()
                }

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
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "抽帧失败：${error.message}"),
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun importToWorkspace(context: Context, sourceUri: String, destPath: String?): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, sourceUri)
        val fallbackName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "media_${System.currentTimeMillis()}"
        val destFile = MediaPathResolver.resolveOutputFile(context, destPath, AppFileExport.sanitizeName(fallbackName))
        try {
            openStream(context, uri).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, COPY_BUFFER_BYTES)
                }
            }
        } catch (error: Exception) {
            runCatching { if (destFile.exists()) destFile.delete() }
            if (error is DeviceActionException) throw error
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "导入媒体到工作区失败：${error.message}"),
            )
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
        val albumName = sanitizeAlbumName(album)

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
                    file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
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
        val targetDir = File(Environment.getExternalStoragePublicDirectory(baseDir), albumName)
        var target: File? = null
        return try {
            targetDir.mkdirs()
            val outFile = resolveUniqueFile(targetDir, safeName)
            target = outFile
            file.inputStream().use { input ->
                FileOutputStream(outFile).use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(outFile.absolutePath),
                arrayOf(mime),
                null,
            )
            JSONObject().apply {
                put("uri", Uri.fromFile(outFile).toString())
                put("displayName", outFile.name)
                put("mimeType", mime)
                put("location", outFile.absolutePath)
                put("bytes", outFile.length())
            }
        } catch (error: SecurityException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Android ${Build.VERSION.RELEASE} 写入相册需要存储权限：${error.message}",
                    hint = "请在系统设置中授予存储权限后重试。",
                ),
            )
        } catch (error: IOException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "写入系统相册失败：${error.message}"),
            )
        }
    }

    private fun extractTracksMetadata(context: Context, uri: Uri): JSONArray {
        val result = JSONArray()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val count = extractor.trackCount
            for (index in 0 until count) {
                val fmt = extractor.getTrackFormat(index)
                val mime = if (fmt.containsKey(MediaFormat.KEY_MIME)) {
                    fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                } else {
                    ""
                }
                val lowerMime = mime.lowercase()
                val trackType = when {
                    lowerMime.startsWith("video/") -> "video"
                    lowerMime.startsWith("audio/") -> "audio"
                    lowerMime.startsWith("text/") ||
                        lowerMime.contains("sub") ||
                        lowerMime.contains("caption") ||
                        lowerMime.contains("cea-608") ||
                        lowerMime.contains("cea-708") ||
                        lowerMime.contains("ttml") ||
                        lowerMime.contains("pgs") -> "subtitle"
                    else -> "other"
                }
                val codec = codecNameFromMime(lowerMime)
                val bitrate = readIntOrNull(fmt, MediaFormat.KEY_BIT_RATE)?.takeIf { it > 0 }
                val frameRate = readNumericOrNull(fmt, MediaFormat.KEY_FRAME_RATE)?.takeIf { it > 0.0 }
                val sampleRate = readIntOrNull(fmt, MediaFormat.KEY_SAMPLE_RATE)?.takeIf { it > 0 }
                val channelCount = readIntOrNull(fmt, MediaFormat.KEY_CHANNEL_COUNT)?.takeIf { it > 0 }
                val language = if (fmt.containsKey(MediaFormat.KEY_LANGUAGE)) {
                    runCatching { fmt.getString(MediaFormat.KEY_LANGUAGE)?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }

                result.put(
                    JSONObject().apply {
                        put("index", index)
                        put("type", trackType)
                        put("mime", mime)
                        put("codec", codec)
                        if (bitrate != null) put("bitrate", bitrate)
                        if (frameRate != null) put("frameRate", Math.round(frameRate * 100.0) / 100.0)
                        if (sampleRate != null) put("sampleRate", sampleRate)
                        if (channelCount != null) put("channelCount", channelCount)
                        if (language != null) put("language", language)
                    },
                )
            }
        } catch (_: Exception) {
            // Fall back to empty tracks array if container demuxing is unsupported by MediaExtractor.
        } finally {
            runCatching { extractor.release() }
        }
        return result
    }

    private fun codecNameFromMime(lowerMime: String): String = when (lowerMime) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> "h264"
        MediaFormat.MIMETYPE_VIDEO_HEVC -> "h265"
        MediaFormat.MIMETYPE_VIDEO_VP8 -> "vp8"
        MediaFormat.MIMETYPE_VIDEO_VP9 -> "vp9"
        MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "mpeg4"
        "video/av01" -> "av1"
        MediaFormat.MIMETYPE_AUDIO_AAC -> "aac"
        MediaFormat.MIMETYPE_AUDIO_MPEG -> "mp3"
        MediaFormat.MIMETYPE_AUDIO_OPUS -> "opus"
        MediaFormat.MIMETYPE_AUDIO_VORBIS -> "vorbis"
        MediaFormat.MIMETYPE_AUDIO_FLAC -> "flac"
        MediaFormat.MIMETYPE_AUDIO_AC3 -> "ac3"
        MediaFormat.MIMETYPE_AUDIO_EAC3 -> "eac3"
        MediaFormat.MIMETYPE_AUDIO_RAW -> "pcm"
        MediaFormat.MIMETYPE_TEXT_SUBRIP -> "srt"
        MediaFormat.MIMETYPE_TEXT_VTT -> "webvtt"
        MediaFormat.MIMETYPE_TEXT_CEA_608 -> "cea608"
        "text/cea-708" -> "cea708"
        else -> lowerMime.substringAfter('/', lowerMime)
    }

    private fun readIntOrNull(format: MediaFormat, key: String): Int? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getInteger(key) }
            .recoverCatching { format.getLong(key).toInt() }
            .getOrNull()
    }

    private fun readNumericOrNull(format: MediaFormat, key: String): Double? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getFloat(key).toDouble() }
            .recoverCatching { format.getInteger(key).toDouble() }
            .getOrNull()
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

    private fun readImageExifRotation(context: Context, uri: Uri): Int {
        val orientation = runCatching {
            openStream(context, uri).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
            ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
            ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
            else -> 0
        }
    }

    private fun sanitizeAlbumName(album: String?): String {
        val raw = album?.trim().orEmpty()
        if (raw.isEmpty()) return "Pi"
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F || ch in "/\\:*?\"<>|") {
                sb.append('_')
            } else {
                sb.append(ch)
            }
        }
        val cleaned = sb.toString()
            .replace("..", "_")
            .trim('.', ' ', '_')
            .take(64)
        return cleaned.ifEmpty { "Pi" }
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        val initial = File(dir, fileName)
        if (!initial.exists()) return initial
        val dotIdx = fileName.lastIndexOf('.')
        val (stem, ext) = if (dotIdx > 0 && dotIdx < fileName.length - 1) {
            fileName.substring(0, dotIdx) to fileName.substring(dotIdx)
        } else {
            fileName to ""
        }
        var index = 1
        while (index < 10_000) {
            val candidate = File(dir, "${stem}_$index$ext")
            if (!candidate.exists()) return candidate
            index++
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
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
