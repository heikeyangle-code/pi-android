package app.pi.bridge

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.Locale

/**
 * Shared app-level helpers for MIME resolution, saving files to the public Download
 * folder, and launching the Android share sheet. Used by UI surfaces (`PiImageViewer`,
 * `WorkspaceViewer`, `SessionExportDelivery`, `DiagnosticsReport`) independently of the
 * agent device bridge.
 */
object AppFileExport {

    private val TEXT_SUFFIXES: Set<String> = setOf(
        "kt", "kts", "java", "scala", "groovy", "gradle", "ts", "tsx", "jsx", "mjs", "cjs", "js",
        "py", "pyi", "rb", "go", "rs", "cc", "cxx", "hpp", "hxx", "cs", "php", "swift",
        "lua", "pl", "pm", "r", "jl", "dart", "sh", "bash", "zsh", "fish", "ps1", "bat",
        "vue", "svelte", "astro",
        "jsonl", "ndjson", "jsonc", "json5", "yaml", "yml", "toml", "ini", "cfg", "conf",
        "properties", "env", "editorconfig", "gitignore", "gitattributes", "dockerignore",
        "npmrc", "csv", "tsv", "sql", "proto", "graphql", "gql", "hcl", "tf", "tfvars",
        "nix", "mk", "cmake", "patch", "diff",
        "md", "markdown", "mdx", "rst", "adoc", "tex", "bib", "log", "srt", "vtt", "mmd",
        "agsl", "glsl", "frag", "vert",
    )

    private const val MIME_SNIFF_BYTES = 512

    fun mimeTypeForFileName(name: String): String {
        val suffix = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (suffix.isEmpty()) return "*/*"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(suffix)
            ?: if (suffix in TEXT_SUFFIXES) "text/plain" else "*/*"
    }

    fun mimeTypeForFile(file: File): String {
        val byName = mimeTypeForFileName(file.name)
        if (byName != "*/*") return byName
        val head = runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(MIME_SNIFF_BYTES)
                val read = input.read(buffer)
                if (read <= 0) ByteArray(0) else buffer.copyOf(read)
            }
        }.getOrNull() ?: return "*/*"
        return if (head.any { it == 0.toByte() }) "application/octet-stream" else "text/plain"
    }

    fun share(context: Context, text: String, subject: String?, url: String?): JSONObject {
        val body = when {
            url == null -> text
            text.isEmpty() -> url
            else -> "$text\n$url"
        }
        if (body.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "分享内容为空。"))
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, body)
            if (!subject.isNullOrEmpty()) putExtra(Intent.EXTRA_SUBJECT, subject)
        }
        val chooser = Intent.createChooser(send, subject ?: "分享").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(chooser)
        } catch (error: Exception) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "无法打开分享面板：${error.message}"),
            )
        }
        return JSONObject().put("ok", true)
    }

    fun export(
        context: Context,
        name: String,
        text: String?,
        base64: String?,
        mimeType: String,
        sourceFile: File? = null,
    ): JSONObject {
        val safeName = sanitizeName(name)
        val memoryBytes: ByteArray? = when {
            sourceFile != null -> null
            base64 != null -> runCatching { android.util.Base64.decode(base64, android.util.Base64.DEFAULT) }
                .getOrElse {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "base64 无法解码：${it.message}"),
                    )
                }
            text != null -> text.toByteArray(Charsets.UTF_8)
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "导出需要 content、base64 或文件路径之一。"),
            )
        }
        if (sourceFile != null) {
            runCatching { sourceFile.inputStream().close() }.onFailure { error ->
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.ERROR,
                        reason = "读不到要导出的文件：${error.message}",
                        hint = "文件可能已经被删掉或改名，重新打开一次再导出。",
                    ),
                )
            }
        }
        val byteCount: Long = sourceFile?.length() ?: memoryBytes?.size?.toLong() ?: 0L
        if (byteCount == 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "导出内容为空。"))
        }
        val writePayload: (OutputStream) -> Unit = { stream ->
            if (sourceFile != null) {
                sourceFile.inputStream().use { input -> input.copyTo(stream) }
            } else {
                stream.write(requireNotNull(memoryBytes))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = resolver.insert(collection, values)
                ?: throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.ERROR,
                        reason = "无法在 Download 创建「$safeName」。",
                        hint = "请确认存储空间充足、不在受限工作资料中。",
                    ),
                )
            try {
                resolver.openOutputStream(uri)?.use { stream -> writePayload(stream) }
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法打开输出流。"))
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                if (error is DeviceActionException) throw error
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, "写入 Download 失败：${error.message}"),
                )
            }
            return JSONObject().apply {
                put("uri", uri.toString())
                put("displayName", safeName)
                put("location", "Download")
                put("bytes", byteCount)
                put("mimeType", mimeType)
            }
        }

        @Suppress("DEPRECATION")
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val target = File(directory, safeName)
        return try {
            directory.mkdirs()
            target.outputStream().use { stream -> writePayload(stream) }
            JSONObject().apply {
                put("uri", Uri.fromFile(target).toString())
                put("displayName", safeName)
                put("location", "Download")
                put("bytes", byteCount)
                put("mimeType", mimeType)
                put("legacyPath", true)
            }
        } catch (_: Exception) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Android ${Build.VERSION.RELEASE} 写 Download 需存储权限。",
                    hint = "请在系统设置中授予存储权限后重试。",
                ),
            )
        }
    }

    internal fun sanitizeName(name: String): String {
        val cleaned = name.trim().replace('\\', '/').substringAfterLast('/')
            .replace("..", "_")
            .trim()
        val safe = if (cleaned.isEmpty() || cleaned.startsWith(".")) "pi-export-${System.currentTimeMillis()}.txt" else cleaned
        return if (safe.length <= 120) safe else safe.take(120)
    }
}
