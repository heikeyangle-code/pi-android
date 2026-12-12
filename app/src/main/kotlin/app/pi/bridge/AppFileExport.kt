package app.pi.bridge

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Base64InputStream
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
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
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_FILE_NAME_LEN = 120

    private val MODERN_MEDIA_MIMES: Map<String, String> = mapOf(
        "avif" to "image/avif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "webp" to "image/webp",
        "opus" to "audio/ogg",
    )

    fun mimeTypeForFileName(name: String): String {
        val suffix = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (suffix.isEmpty()) return "*/*"
        MODERN_MEDIA_MIMES[suffix]?.let { return it }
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
        val effectiveMime = mimeType.trim().let {
            if (it.isEmpty() || it == "*/*") "application/octet-stream" else it
        }

        when {
            sourceFile != null -> {
                runCatching { sourceFile.inputStream().close() }.onFailure { error ->
                    throw DeviceActionException(
                        DeviceDenial(
                            code = DeviceDenial.ERROR,
                            reason = "读不到要导出的文件：${error.message}",
                            hint = "文件可能已经被删掉或改名，重新打开一次再导出。",
                        ),
                    )
                }
                if (sourceFile.length() == 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "导出内容为空。"))
                }
            }
            base64 != null -> {
                if (base64.isBlank()) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "导出内容为空。"))
                }
            }
            text != null -> {
                if (text.isEmpty()) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "导出内容为空。"))
                }
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "导出需要 content、base64 或文件路径之一。"),
            )
        }

        val writePayload: (OutputStream) -> Long = { rawStream ->
            val counting = CountingOutputStream(rawStream)
            when {
                sourceFile != null -> {
                    sourceFile.inputStream().use { input ->
                        input.copyTo(counting, COPY_BUFFER_BYTES)
                    }
                }
                base64 != null -> {
                    try {
                        Base64InputStream(CharSequenceAsciiInputStream(base64), Base64.DEFAULT).use { decoded ->
                            decoded.copyTo(counting, COPY_BUFFER_BYTES)
                        }
                    } catch (error: IOException) {
                        val msg = error.message.orEmpty()
                        if (msg.contains("base-64", ignoreCase = true) || msg.contains("base64", ignoreCase = true)) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "base64 无法解码：${error.message}"),
                            )
                        }
                        throw error
                    } catch (error: IllegalArgumentException) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "base64 无法解码：${error.message}"),
                        )
                    }
                }
                else -> {
                    val buffered = BufferedOutputStream(counting, COPY_BUFFER_BYTES)
                    val writer = OutputStreamWriter(buffered, Charsets.UTF_8)
                    writer.write(requireNotNull(text))
                    writer.flush()
                    buffered.flush()
                }
            }
            counting.flush()
            if (counting.bytesWritten == 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "导出内容为空。"))
            }
            counting.bytesWritten
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, effectiveMime)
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
            val writtenBytes: Long
            try {
                writtenBytes = resolver.openOutputStream(uri)?.use { stream -> writePayload(stream) }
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
                put("bytes", writtenBytes)
                put("mimeType", effectiveMime)
            }
        }

        @Suppress("DEPRECATION")
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        var target: File? = null
        return try {
            directory.mkdirs()
            val outFile = resolveUniqueFile(directory, safeName)
            target = outFile
            val writtenBytes = outFile.outputStream().use { stream -> writePayload(stream) }
            JSONObject().apply {
                put("uri", Uri.fromFile(outFile).toString())
                put("displayName", outFile.name)
                put("location", "Download")
                put("bytes", writtenBytes)
                put("mimeType", effectiveMime)
                put("legacyPath", true)
            }
        } catch (error: DeviceActionException) {
            runCatching { target?.delete() }
            throw error
        } catch (error: SecurityException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Android ${Build.VERSION.RELEASE} 写 Download 需存储权限：${error.message}",
                    hint = "请在系统设置中授予存储权限后重试。",
                ),
            )
        } catch (error: IOException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "写入 Download 失败：${error.message}"),
            )
        } catch (error: Exception) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "写入 Download 失败：${error.message}"),
            )
        }
    }

    internal fun sanitizeName(name: String): String {
        val raw = name.trim().replace('\\', '/').substringAfterLast('/')
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F || ch in ":*?\"<>|") {
                sb.append('_')
            } else {
                sb.append(ch)
            }
        }
        val cleaned = sb.toString()
            .replace("..", "_")
            .trim()
        val safe = if (cleaned.isEmpty() || cleaned.startsWith(".")) {
            "pi-export-${System.currentTimeMillis()}.txt"
        } else {
            cleaned
        }
        if (safe.length <= MAX_FILE_NAME_LEN) return safe
        val dotIdx = safe.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < safe.length - 1) {
            val ext = safe.substring(dotIdx)
            if (ext.length <= 24) {
                val stemMax = (MAX_FILE_NAME_LEN - ext.length).coerceAtLeast(1)
                val stem = safe.substring(0, stemMax).trimEnd('.', ' ').ifEmpty { "export" }
                return stem + ext
            }
        }
        return safe.take(MAX_FILE_NAME_LEN)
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

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }
    }

    private class CharSequenceAsciiInputStream(private val seq: CharSequence) : InputStream() {
        private var pos = 0

        override fun read(): Int {
            if (pos >= seq.length) return -1
            return seq[pos++].code and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= seq.length) return -1
            val count = minOf(len, seq.length - pos)
            for (i in 0 until count) {
                b[off + i] = (seq[pos++].code and 0xFF).toByte()
            }
            return count
        }
    }
}
