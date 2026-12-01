package app.pi.bridge

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Native Android MediaStore + MediaMetadataRetriever engine:
 *  - Query device images, videos, and audio with structured metadata.
 *  - Inspect resolution, rotation, duration, FPS, bitrate, tracks, and HDR color transfer.
 *  - Extract scaled keyframes directly into the Linux guest workspace so multimodal models
 *    can inspect footage before editing.
 *  - Copy MediaStore assets into the workspace, or publish rendered MP4/PNG/JPG/M4A files
 *    back into the system Gallery via MediaStore (`IS_PENDING` on API 29+).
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
        val cap = limit.coerceIn(1, 1000)
        val skip = offset.coerceAtLeast(0)
        val items = ArrayList<JSONObject>()

        when (kind) {
            "image", "images", "photo" -> queryCollection(
                context,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "image",
                query,
                album,
                cap + skip,
                items,
            )
            "video", "videos" -> queryCollection(
                context,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "video",
                query,
                album,
                cap + skip,
                items,
            )
            "audio", "music" -> queryCollection(
                context,
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                "audio",
                query,
                album,
                cap + skip,
                items,
            )
            "all" -> {
                val perType = (cap + skip).coerceAtMost(1000)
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
        if (mediaType == "video" || mediaType == "audio") {
            projection.add(MediaStore.MediaColumns.DURATION)
        }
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
                val durIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DURATION)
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
            // MediaFormat.COLOR_TRANSFER_ST2084 (6) or COLOR_TRANSFER_HLG (7) indicate HDR video.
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

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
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

            val frames = JSONArray()
            for ((idx, ms) in times.withIndex()) {
                val us = ms.coerceAtLeast(0L) * 1000L
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        us,
                        if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetMaxWidth,
                        targetMaxWidth,
                    )
                } else {
                    retriever.getFrameAtTime(us, if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { raw ->
                        scaleDown(raw, targetMaxWidth)
                    }
                } ?: continue

                val file = File(outDir, "frame_${idx}_${ms}ms.$ext")
                FileOutputStream(file).use { stream ->
                    bmp.compress(compressFormat, quality, stream)
                }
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
