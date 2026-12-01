package app.pi.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.PiPaths
import java.io.File

/**
 * Resolves paths supplied by the Linux guest agent (guest absolute paths, workspace-relative
 * paths, `/sdcard/...`, or `content://` URIs) into host [File]s or [Uri]s, and maps host
 * output paths back to guest-visible paths.
 */
object MediaPathResolver {

    private fun roots(context: Context): GuestPathRoots {
        val paths = PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        )
        return GuestPathRoots(
            rootfs = paths.rootfs.absolutePath,
            agentDir = paths.agentDir.absolutePath,
            workspaceHost = DeviceWorkspace.shellPath(),
            storage = "/storage/emulated/0",
        )
    }

    /** True when [raw] is a `content://` or `file://` URI string. */
    fun isContentUri(raw: String): Boolean = raw.trim().startsWith("content://", ignoreCase = true)

    /** Resolves an existing input source to a [Uri] (either `content://` or `file://`). */
    fun resolveInputUri(context: Context, raw: String): Uri {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少输入路径或 URI。"))
        }
        if (isContentUri(trimmed)) return Uri.parse(trimmed)
        if (trimmed.startsWith("file://", ignoreCase = true)) {
            val file = File(Uri.parse(trimmed).path ?: "")
            if (file.isFile) return Uri.fromFile(file)
        }
        val file = resolveExistingFile(context, trimmed)
        return Uri.fromFile(file)
    }

    /** Resolves an existing input file on the Android host filesystem. */
    fun resolveExistingFile(context: Context, raw: String): File {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "文件路径不能为空。"))
        }
        val direct = File(trimmed)
        if (direct.isFile) return direct
        val candidates = GuestPathMapping.candidates(listOf(trimmed), roots(context))
        for (candidate in candidates) {
            val f = File(candidate)
            if (f.isFile) return f
        }
        throw DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.NOT_FOUND,
                reason = "找不到文件：$trimmed",
                hint = "请传入工作区内的相对路径、guest 绝对路径或 MediaStore content:// URI。",
            ),
        )
    }

    /**
     * Resolves an output file path (creating parent directories if needed).
     * Relative paths resolve inside the active workspace; guest paths map to host paths.
     */
    fun resolveOutputFile(context: Context, raw: String?, defaultName: String): File {
        val trimmed = raw?.trim().orEmpty()
        val target = if (trimmed.isEmpty()) {
            val base = DeviceWorkspace.shellPath()?.let { File(it) }
                ?: File(context.cacheDir, "pi-media-out")
            File(base, defaultName)
        } else {
            val r = roots(context)
            val mapped = GuestPathMapping.candidates(listOf(trimmed), r).firstOrNull()
            if (mapped != null) File(mapped) else File(trimmed)
        }
        target.parentFile?.mkdirs()
        return target
    }

    /** Resolves an output directory (creating it if needed). */
    fun resolveOutputDir(context: Context, raw: String?, defaultSubdir: String): File {
        val trimmed = raw?.trim().orEmpty()
        val dir = if (trimmed.isEmpty()) {
            val base = DeviceWorkspace.shellPath()?.let { File(it) }
                ?: File(context.cacheDir, "pi-media-out")
            File(base, defaultSubdir)
        } else {
            val mapped = GuestPathMapping.candidates(listOf(trimmed), roots(context)).firstOrNull()
            if (mapped != null) File(mapped) else File(trimmed)
        }
        dir.mkdirs()
        return dir
    }

    /** Maps a host [File] back to the Linux guest path so the agent can read/inspect it directly. */
    fun toGuestPath(context: Context, hostFile: File): String {
        val paths = PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        )
        return GuestWorkspacePath.hostToGuest(
            paths.rootfs.absolutePath,
            hostFile.absolutePath,
        )
    }

    /**
     * Decodes a workspace file path or MediaStore `content://` URI into a [Bitmap] using
     * Android 9+ [ImageDecoder] (auto-EXIF orientation, native HEIF/WebP/HDR support, single-pass
     * target scaling) with a bounded [BitmapFactory] fallback for API 26–27.
     */
    fun decodeBitmap(
        context: Context,
        rawSource: String,
        maxSide: Int = 4096,
        allowHardware: Boolean = false,
    ): Bitmap {
        val uri = resolveInputUri(context, rawSource)
        val limit = maxSide.coerceIn(64, 8192)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = if (uri.scheme == "file") {
                ImageDecoder.createSource(File(requireNotNull(uri.path)))
            } else {
                ImageDecoder.createSource(context.contentResolver, uri)
            }
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = if (allowHardware) {
                    ImageDecoder.ALLOCATOR_HARDWARE
                } else {
                    ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val srcW = info.size.width
                val srcH = info.size.height
                val longest = maxOf(srcW, srcH)
                if (longest > limit && srcW > 0 && srcH > 0) {
                    val scale = limit.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (srcW * scale).toInt().coerceAtLeast(1),
                        (srcH * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        }

        // API 26–27 fallback: two-pass BitmapFactory with power-of-two subsampling.
        fun open() = if (uri.scheme == "file") {
            File(requireNotNull(uri.path)).inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法打开图片：$rawSource"))
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > limit) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return open().use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码图片：$rawSource"))
    }
}
