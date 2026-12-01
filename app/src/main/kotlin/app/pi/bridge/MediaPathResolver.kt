package app.pi.bridge

import android.content.Context
import android.net.Uri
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
}
