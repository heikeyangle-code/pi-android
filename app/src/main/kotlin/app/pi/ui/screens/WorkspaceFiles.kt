package app.pi.ui.screens

import app.pi.i18n.tr
import app.pi.packages.PiConfigFiles
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.runtime.GuestWorkspacePath
import app.pi.ui.blocks.argString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import androidx.compose.runtime.Immutable

/** File classification used by both the directory browser and [WorkspaceViewer]. */
internal enum class WorkspaceEntryKind {
    Directory,
    Text,
    Html,
    Svg,
    Image,
    Media,
    Pdf,
    Archive,
    Binary,
}

/** One entry in a directory listing or recursive search hit. */
@Immutable
internal data class WorkspaceEntry(
    val name: String,
    val path: String,
    val kind: WorkspaceEntryKind,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val childCount: Int,
    val childCountCapped: Boolean = false,
) {
    val isDirectory: Boolean get() = kind == WorkspaceEntryKind.Directory
}

/** One entry previewed inside a ZIP / JAR / APK / AAR archive. */
@Immutable
internal data class ArchiveEntryInfo(
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val compressedBytes: Long,
)

/** Outcome of opening a file in [WorkspaceViewer]. */
@Immutable
internal sealed interface WorkspaceOpen {
    data class Text(
        val lines: List<String>,
        val totalLines: Int?,
        val truncated: Boolean,
        val charsetName: String = "UTF-8",
        val hasMore: Boolean = false,
        val fileBytes: Long = 0L,
        val longLinesClipped: Boolean = false,
    ) : WorkspaceOpen

    data object Image : WorkspaceOpen
    data object Media : WorkspaceOpen
    data object Pdf : WorkspaceOpen
    data class Svg(val sizeBytes: Long) : WorkspaceOpen

    data class Archive(
        val entries: List<ArchiveEntryInfo>,
        val totalEntries: Int,
        val truncated: Boolean,
        val canExtract: Boolean,
        val sizeBytes: Long,
    ) : WorkspaceOpen

    data class Binary(val sizeBytes: Long, val typeLabel: String) : WorkspaceOpen
    data class Failed(val reason: String, val detail: String?) : WorkspaceOpen
}

/** Pure-Kotlin host file operations for the Workspace browser & viewer (all I/O called on Dispatchers.IO). */
internal object WorkspaceFiles {

    /** Initial line batch for streaming text view; large files load incrementally in steps of [TEXT_CHUNK_STEP]. */
    const val INITIAL_TEXT_LINES = 500
    const val TEXT_CHUNK_STEP = 500
    const val LARGE_BYTES = 1_000_000L
    const val MAX_TEXT_LINES = 10_000
    const val MAX_LINE_DISPLAY_CHARS = 2_000
    private const val MAX_LINE_SKIP_SCAN = 256 * 1024
    private const val INITIAL_TEXT_CHAR_BUDGET = 128 * 1024
    private const val MAX_TEXT_CHAR_BUDGET = 512 * 1024
    const val EDIT_MAX_BYTES = 512_000L
    const val CHILD_COUNT_CAP = 500

    private const val SNIFF_BYTES = 8_192
    private const val COUNT_CAP = 200_000
    private const val COUNT_BUDGET_CHARS = 32 * 1024 * 1024
    private const val COUNT_CHUNK_CHARS = 8 * 1024
    private const val MAX_ZIP_ENTRIES = 4_000
    private const val MAX_ZIP_BYTES = 256L * 1024L * 1024L
    private const val MAX_ARCHIVE_PREVIEW_ENTRIES = 400
    private const val MAX_PROPERTIES_VISITS = 15_000

    private val IMAGE_SUFFIXES = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "avif",
    )

    private val AUDIO_SUFFIXES = setOf(
        "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac",
    )

    private val MEDIA_SUFFIXES = AUDIO_SUFFIXES + setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "3gp",
    )

    private val ZIP_READABLE_ARCHIVE_SUFFIXES = setOf(
        "zip", "jar", "apk", "aar",
    )

    private val OTHER_BINARY_SUFFIXES = setOf(
        "so", "dylib", "dll", "a", "o", "class", "dex", "wasm",
        "gz", "tgz", "bz2", "xz", "zst", "7z", "rar", "tar",
        "ttf", "otf", "woff", "woff2", "db", "sqlite", "sqlite3", "bin", "dat",
        "keystore", "jks", "p12", "pfx", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
    )

    private val TEXT_SUFFIXES = setOf(
        "txt", "md", "markdown", "mdx", "rst", "adoc", "log", "csv", "tsv",
        "kt", "kts", "java", "groovy", "gradle", "scala",
        "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs",
        "py", "pyi", "rb", "php", "pl", "lua", "r", "swift", "dart", "ex", "exs", "erl",
        "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "m", "mm", "rs", "go", "zig", "nim",
        "cs", "fs", "vb", "v", "sv", "vhd", "asm", "s",
        "sh", "bash", "zsh", "fish", "bat", "cmd", "ps1", "awk", "sed",
        "json", "jsonc", "jsonl", "ndjson", "yaml", "yml", "toml", "xml", "xsl", "xsd", "plist",
        "ini", "cfg", "conf", "properties", "env", "dotenv", "editorconfig", "gitignore", "gitattributes",
        "dockerignore", "npmrc", "nvmrc", "bashrc", "zshrc", "profile",
        "css", "scss", "sass", "less", "styl", "sql", "graphql", "gql", "proto", "thrift", "aidl",
        "glsl", "frag", "vert", "agsl", "wgsl", "hlsl", "tex", "bib", "diff", "patch", "lock", "pro",
        "cmake", "mk", "mak", "nix", "tf", "hcl",
    )

    private val TEXT_BASENAMES = setOf(
        "makefile", "dockerfile", "containerfile", "rakefile", "gemfile", "podfile", "procfile",
        "cmakelists.txt", "license", "copying", "notice", "readme", "changelog", "authors",
        "gradlew", "mvnw", "agents.md", "claude.md",
    )

    fun isAudioOnly(file: File): Boolean =
        file.name.substringAfterLast('.', "").lowercase(Locale.US) in AUDIO_SUFFIXES

    fun isMarkdown(file: File): Boolean {
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext == "md" || ext == "markdown" || ext == "mdx"
    }

    fun isZipFile(file: File): Boolean =
        file.isFile && file.name.lowercase(Locale.US).endsWith(".zip")

    fun editableAsText(kind: WorkspaceEntryKind): Boolean =
        kind == WorkspaceEntryKind.Text || kind == WorkspaceEntryKind.Html || kind == WorkspaceEntryKind.Svg

    /**
     * Lists a directory with O(1) suffix classification (zero per-file byte reads) and
     * bounded child counting (capped at [CHILD_COUNT_CAP]) so large directories open instantly.
     */
    fun list(dir: File): Result<List<WorkspaceEntry>> = runCatching {
        val children = dir.listFiles()
            ?: throw java.io.FileNotFoundException(tr("无法读取目录：${dir.absolutePath}", "Unable to read directory: ${dir.absolutePath}"))
        val base = dir.absolutePath.trimEnd('/')
        children
            .map { child ->
                val rel = child.absolutePath.removePrefix(base).trimStart('/')
                entryOf(child, rel, sniffContent = false)
            }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
    }

    private fun countChildrenCapped(dir: File): Pair<Int, Boolean> = runCatching {
        var count = 0
        var capped = false
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (unused in stream) {
                count++
                if (count >= CHILD_COUNT_CAP) {
                    capped = true
                    break
                }
            }
        }
        count to capped
    }.getOrElse {
        val fallback = dir.list()?.size ?: 0
        fallback.coerceAtMost(CHILD_COUNT_CAP) to (fallback >= CHILD_COUNT_CAP)
    }

    private fun entryOf(file: File, relativePath: String, sniffContent: Boolean): WorkspaceEntry {
        val isDir = file.isDirectory
        val (childCount, capped) = if (isDir) countChildrenCapped(file) else (0 to false)
        return WorkspaceEntry(
            name = file.name,
            path = relativePath,
            kind = if (isDir) WorkspaceEntryKind.Directory else kindOf(file, sniffContent = sniffContent),
            sizeBytes = if (isDir) 0L else file.length(),
            modifiedAt = file.lastModified(),
            childCount = childCount,
            childCountCapped = capped,
        )
    }

    /**
     * Classifies [file]. By default (`sniffContent = false`) uses O(1) extension/name lookup so
     * directory listings never open files. Pass `sniffContent = true` when opening an individual file.
     */
    fun kindOf(file: File, sniffContent: Boolean = true): WorkspaceEntryKind {
        val name = file.name.lowercase(Locale.US)
        val suffix = name.substringAfterLast('.', "")
        if (suffix == "svg") return WorkspaceEntryKind.Svg
        if (suffix == "pdf") return WorkspaceEntryKind.Pdf
        if (suffix in IMAGE_SUFFIXES) return WorkspaceEntryKind.Image
        if (app.pi.bridge.media.CompositionDraftStore.isCompositionDraftFile(name)) return WorkspaceEntryKind.Media
        if (suffix in MEDIA_SUFFIXES) return WorkspaceEntryKind.Media
        if (suffix == "html" || suffix == "htm") return WorkspaceEntryKind.Html
        if (suffix in ZIP_READABLE_ARCHIVE_SUFFIXES) return WorkspaceEntryKind.Archive
        if (suffix in OTHER_BINARY_SUFFIXES) return WorkspaceEntryKind.Binary
        if (suffix in TEXT_SUFFIXES || name in TEXT_BASENAMES) return WorkspaceEntryKind.Text
        if (!sniffContent) return WorkspaceEntryKind.Text
        return if (looksBinary(file)) WorkspaceEntryKind.Binary else WorkspaceEntryKind.Text
    }

    /** Detects text encoding (UTF-8 / UTF-16 BOM / GB18030) or returns null when bytes look binary. */
    internal fun detectTextCharset(sample: ByteArray, length: Int): Charset? {
        if (length <= 0) return Charsets.UTF_8
        // UTF-8 BOM
        if (length >= 3 && sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte()) {
            return Charsets.UTF_8
        }
        // UTF-16 LE / BE BOM — valid text despite NUL bytes
        if (length >= 2) {
            val b0 = sample[0].toInt() and 0xFF
            val b1 = sample[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
        }
        var controlCount = 0
        for (i in 0 until length) {
            val b = sample[i].toInt() and 0xFF
            if (b == 0) return null
            if (b < 0x09 || (b in 0x0E..0x1F && b != 0x1B)) controlCount++
        }
        if (controlCount * 10 > length) return null
        val utf8Valid = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(sample, 0, length))
            true
        } catch (_: Exception) {
            false
        }
        if (utf8Valid) return Charsets.UTF_8
        return runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.ISO_8859_1)
    }

    private fun sniffFileCharset(file: File): Charset? = runCatching {
        if (file.length() == 0L) return@runCatching Charsets.UTF_8
        FileInputStream(file).use { input ->
            val buf = ByteArray(SNIFF_BYTES)
            val read = input.read(buf)
            if (read <= 0) Charsets.UTF_8 else detectTextCharset(buf, read)
        }
    }.getOrDefault(Charsets.UTF_8)

    private fun looksBinary(file: File): Boolean = sniffFileCharset(file) == null

    fun binaryLabel(file: File): String {
        val suffix = file.name.substringAfterLast('.', "").uppercase(Locale.US)
        return if (suffix.isEmpty()) tr("无后缀", "No extension") else tr("$suffix 文件", "$suffix file")
    }

    /**
     * Opens a file for [WorkspaceViewer]. Supports chunked streaming text (default 500 lines,
     * expandable on demand), Image, Media (ExoPlayer), Pdf (PdfRenderer), Svg (AndroidSVG),
     * Archive (ZIP/JAR/APK/AAR listing), and Binary fallback.
     */
    fun open(file: File, kind: WorkspaceEntryKind, maxLines: Int = INITIAL_TEXT_LINES): WorkspaceOpen {
        if (!file.isFile) {
            return WorkspaceOpen.Failed(
                reason = tr("这个文件已经不在了，可能被重命名或删掉。", "This file no longer exists. It may have been renamed or deleted."),
                detail = "java.io.FileNotFoundException: ${file.absolutePath}",
            )
        }
        val effectiveKind = if (kind == WorkspaceEntryKind.Text) kindOf(file, sniffContent = true) else kind
        return when (effectiveKind) {
            WorkspaceEntryKind.Image -> WorkspaceOpen.Image
            WorkspaceEntryKind.Media -> WorkspaceOpen.Media
            WorkspaceEntryKind.Pdf -> WorkspaceOpen.Pdf
            WorkspaceEntryKind.Svg -> WorkspaceOpen.Svg(file.length())
            WorkspaceEntryKind.Archive -> listArchiveEntries(file)
            WorkspaceEntryKind.Binary -> WorkspaceOpen.Binary(file.length(), binaryLabel(file))
            WorkspaceEntryKind.Text, WorkspaceEntryKind.Html, WorkspaceEntryKind.Directory ->
                openText(file, maxLines = maxLines)
        }
    }

    /**
     * Streams up to [maxLines] lines from [file] with automatic charset detection (UTF-8 / UTF-16 / GB18030).
     * Never pulls multi-megabyte files completely into memory.
     */
    fun openText(file: File, maxLines: Int = INITIAL_TEXT_LINES): WorkspaceOpen {
        if (!file.isFile) {
            return WorkspaceOpen.Failed(
                reason = tr("这个文件已经不在了，可能被重命名或删掉。", "This file no longer exists. It may have been renamed or deleted."),
                detail = "java.io.FileNotFoundException: ${file.absolutePath}",
            )
        }
        val size = file.length()
        val limit = maxLines.coerceIn(50, MAX_TEXT_LINES)
        return runCatching {
            val charset = sniffFileCharset(file) ?: return@runCatching WorkspaceOpen.Binary(size, binaryLabel(file))
            val lines = ArrayList<String>(limit.coerceAtMost(512))
            val charBudget = (limit.toLong() * 256L)
                .coerceIn(INITIAL_TEXT_CHAR_BUDGET.toLong(), MAX_TEXT_CHAR_BUDGET.toLong())
                .toInt()
            var totalChars = 0
            var hasMore = false
            var longLinesClipped = false
            BufferedInputStream(FileInputStream(file)).use { bis ->
                // Skip UTF-8 / UTF-16 BOM if present so first line has no invisible U+FEFF character.
                bis.mark(4)
                val b0 = bis.read()
                val b1 = bis.read()
                val b2 = bis.read()
                val skip = when {
                    charset == Charsets.UTF_8 && b0 == 0xEF && b1 == 0xBB && b2 == 0xBF -> 3
                    (charset == Charsets.UTF_16LE && b0 == 0xFF && b1 == 0xFE) ||
                        (charset == Charsets.UTF_16BE && b0 == 0xFE && b1 == 0xFF) -> 2
                    else -> 0
                }
                bis.reset()
                if (skip > 0) bis.skip(skip.toLong())
                BufferedReader(InputStreamReader(bis, charset)).use { reader ->
                    while (lines.size < limit && totalChars < charBudget) {
                        val readRes = readBoundedLine(reader, MAX_LINE_DISPLAY_CHARS, MAX_LINE_SKIP_SCAN) ?: break
                        lines.add(readRes.text)
                        totalChars += readRes.text.length
                        if (readRes.clipped) longLinesClipped = true
                        if (readRes.hitScanLimit) {
                            hasMore = true
                            break
                        }
                    }
                    if (!hasMore && (lines.size >= limit || totalChars >= charBudget) && reader.read() != -1) {
                        hasMore = true
                    }
                }
            }
            val totalLines = if (!hasMore) {
                lines.size
            } else if (size <= LARGE_BYTES * 8 && !longLinesClipped) {
                countLines(file)
            } else {
                null
            }
            WorkspaceOpen.Text(
                lines = lines,
                totalLines = totalLines,
                truncated = hasMore || longLinesClipped,
                charsetName = charset.name(),
                hasMore = hasMore,
                fileBytes = size,
                longLinesClipped = longLinesClipped,
            )
        }.getOrElse { error ->
            WorkspaceOpen.Failed(
                reason = tr("读不到这个文件：", "Unable to read this file: ") + (error.message ?: error::class.java.simpleName),
                detail = error.stackTraceToString(),
            )
        }
    }

    private data class BoundedLineResult(
        val text: String,
        val clipped: Boolean,
        val hitScanLimit: Boolean,
    )

    /**
     * Reads one line while bounding both retained characters ([maxChars]) and skipped tail characters
     * ([maxSkipScan]), preventing OOM and main-thread layout ANRs on minified multi-MB JSON/JSONL files.
     */
    private fun readBoundedLine(
        reader: BufferedReader,
        maxChars: Int,
        maxSkipScan: Int,
    ): BoundedLineResult? {
        val first = reader.read()
        if (first == -1) return null
        val sb = StringBuilder(256)
        var clipped = false
        var skipped = 0
        var hitScanLimit = false
        var ch = first
        while (ch != -1 && ch != '\n'.code) {
            if (ch == '\r'.code) {
                reader.mark(1)
                val next = reader.read()
                if (next != '\n'.code && next != -1) reader.reset()
                break
            }
            if (sb.length < maxChars) {
                sb.append(ch.toChar())
            } else {
                clipped = true
                skipped++
                if (skipped >= maxSkipScan) {
                    hitScanLimit = true
                    break
                }
            }
            ch = reader.read()
        }
        if (clipped) {
            val suffix = if (hitScanLimit) {
                tr(" …（超长单行已截断）", " … (long line truncated)")
            } else {
                tr(" …（已省略 $skipped 字符）", " … (+$skipped chars)")
            }
            sb.append(suffix)
        }
        return BoundedLineResult(text = sb.toString(), clipped = clipped, hitScanLimit = hitScanLimit)
    }

    /** Safely lists entries inside a ZIP / JAR / APK / AAR file without extracting anything to disk. */
    fun listArchiveEntries(file: File, limit: Int = MAX_ARCHIVE_PREVIEW_ENTRIES): WorkspaceOpen {
        val size = file.length()
        return runCatching {
            val preview = ArrayList<ArchiveEntryInfo>(limit.coerceAtMost(128))
            var total = 0
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    total++
                    if (preview.size < limit) {
                        preview.add(
                            ArchiveEntryInfo(
                                path = entry.name,
                                isDirectory = entry.isDirectory,
                                sizeBytes = entry.size.coerceAtLeast(0L),
                                compressedBytes = entry.compressedSize.coerceAtLeast(0L),
                            ),
                        )
                    }
                }
            }
            preview.sortWith(compareBy({ !it.isDirectory }, { it.path.lowercase(Locale.US) }))
            WorkspaceOpen.Archive(
                entries = preview,
                totalEntries = total,
                truncated = total > preview.size,
                canExtract = isZipFile(file),
                sizeBytes = size,
            )
        }.getOrElse {
            WorkspaceOpen.Binary(size, binaryLabel(file))
        }
    }

    /** Recursive filename search (skips `.git` / `node_modules` unless [includeIgnored] is true). */
    fun searchRecursive(
        root: File,
        query: String,
        includeIgnored: Boolean = false,
        limit: Int = 120,
    ): List<WorkspaceEntry> {
        val q = query.trim()
        if (q.isEmpty() || !root.isDirectory) return emptyList()
        val base = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath).trimEnd('/')
        val results = ArrayList<WorkspaceEntry>(limit.coerceAtMost(64))
        val queue = ArrayDeque<File>()
        queue.add(root)
        var visited = 0
        val maxVisits = 8_000
        while (queue.isNotEmpty() && results.size < limit && visited < maxVisits) {
            val dir = queue.removeFirst()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (results.size >= limit || visited >= maxVisits) break
                visited++
                val isLink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                val isDir = !isLink && child.isDirectory
                if (isDir && !includeIgnored && (child.name == ".git" || child.name == "node_modules")) continue
                val full = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                val rel = if (full.startsWith("$base/")) full.removePrefix("$base/") else child.name
                if (child.name.contains(q, ignoreCase = true) || rel.contains(q, ignoreCase = true)) {
                    results.add(entryOf(child, rel, sniffContent = false))
                }
                if (isDir) queue.add(child)
            }
        }
        return results.sortedWith(compareBy({ !it.isDirectory }, { it.path.lowercase(Locale.US) }))
    }

    fun duplicate(source: File): Result<File> = runCatching {
        if (!source.exists()) throw java.io.FileNotFoundException(tr("源文件不存在。", "Source does not exist."))
        val parent = source.parentFile ?: throw java.io.IOException(tr("无法确定目标目录。", "Unable to determine parent directory."))
        val target = uniqueCopyTarget(parent, source.name, source.isDirectory)
        if (!source.isDirectory && WorkspacePiWrite.isPiJsonTarget(target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        copyNoFollow(source, target)
        target
    }

    fun uniqueCopyTarget(parent: File, originalName: String, isDirectory: Boolean): File {
        val dot = if (isDirectory) -1 else originalName.lastIndexOf('.')
        val stem = if (dot > 0) originalName.substring(0, dot) else originalName
        val ext = if (dot > 0) originalName.substring(dot) else ""
        var candidate = File(parent, "$stem copy$ext")
        var n = 2
        while (candidate.exists()) {
            candidate = File(parent, "$stem copy $n$ext")
            n++
        }
        return candidate
    }

    fun uniqueImportTarget(parent: File, originalName: String): File {
        val clean = originalName.replace('/', '_').replace('\\', '_').trim().ifEmpty { "imported_file" }
        var candidate = File(parent, clean)
        if (!candidate.exists()) return candidate
        val dot = clean.lastIndexOf('.')
        val stem = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        var n = 1
        while (candidate.exists()) {
            candidate = File(parent, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    private fun copyNoFollow(source: File, target: File) {
        val srcPath = source.toPath()
        if (Files.isSymbolicLink(srcPath)) {
            val linkTarget = Files.readSymbolicLink(srcPath)
            Files.createSymbolicLink(target.toPath(), linkTarget)
            return
        }
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw java.io.IOException(tr("无法创建目标文件夹：${target.name}", "Unable to create folder: ${target.name}"))
            }
            source.listFiles()?.forEach { child ->
                copyNoFollow(child, File(target, child.name))
            }
        } else {
            source.inputStream().use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (source.canExecute()) target.setExecutable(true, true)
        }
    }

    private fun isAncestorOrSame(ancestor: File, candidate: File): Boolean {
        val a = runCatching { ancestor.canonicalPath }.getOrDefault(ancestor.absolutePath).trimEnd('/')
        val c = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath).trimEnd('/')
        return c == a || c.startsWith("$a/")
    }

    fun copyTo(source: File, destDir: File): Result<File> = runCatching {
        if (!source.exists()) throw java.io.FileNotFoundException(tr("源文件不存在。", "Source does not exist."))
        if (!destDir.isDirectory) throw java.io.IOException(tr("目标位置不是有效目录。", "Destination is not a valid folder."))
        if (source.isDirectory && isAncestorOrSame(source, destDir)) {
            throw java.io.IOException(tr("不能把文件夹复制到它自身或子目录里。", "Cannot copy a folder into itself or a subfolder."))
        }
        val direct = File(destDir, source.name)
        val target = if (!direct.exists()) direct else uniqueCopyTarget(destDir, source.name, source.isDirectory)
        if (!source.isDirectory && WorkspacePiWrite.isPiJsonTarget(target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        copyNoFollow(source, target)
        target
    }

    fun moveTo(source: File, destDir: File): Result<File> = runCatching {
        if (!source.exists()) throw java.io.FileNotFoundException(tr("源文件不存在。", "Source does not exist."))
        if (!destDir.isDirectory) throw java.io.IOException(tr("目标位置不是有效目录。", "Destination is not a valid folder."))
        val srcParent = source.parentFile?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        val dstPath = runCatching { destDir.canonicalPath }.getOrDefault(destDir.absolutePath)
        if (srcParent != null && srcParent == dstPath) {
            throw java.io.IOException(tr("已在当前目录中，无需移动。", "Already in this folder."))
        }
        if (source.isDirectory && isAncestorOrSame(source, destDir)) {
            throw java.io.IOException(tr("不能把文件夹移动到它自身或子目录里。", "Cannot move a folder into itself or a subfolder."))
        }
        val direct = File(destDir, source.name)
        val target = if (!direct.exists()) direct else uniqueImportTarget(destDir, source.name)
        if (!source.isDirectory && WorkspacePiWrite.isPiJsonImport(source, target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        if (source.renameTo(target)) return@runCatching target
        copyNoFollow(source, target)
        delete(source).getOrThrow()
        target
    }

    fun zipEntries(sources: List<File>, destDir: File, archiveName: String): Result<File> = runCatching {
        if (sources.isEmpty()) throw java.io.IOException(tr("没有可压缩的条目。", "No items selected to compress."))
        if (!destDir.isDirectory) throw java.io.IOException(tr("目标目录不可用。", "Destination directory is unavailable."))
        val baseClean = archiveName.trim().ifEmpty { "archive" }
        val fileName = if (baseClean.lowercase(Locale.US).endsWith(".zip")) baseClean else "$baseClean.zip"
        nameProblem(fileName)?.let { throw java.io.IOException(it) }
        val outFile = uniqueImportTarget(destDir, fileName)
        val outCanonical = runCatching { outFile.canonicalPath }.getOrDefault(outFile.absolutePath)
        var entryCount = 0
        var totalBytes = 0L
        val buffer = ByteArray(32 * 1024)
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zos ->
                fun addRecursive(file: File, entryPath: String) {
                    val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                    if (canon == outCanonical) return
                    val isLink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
                    if (isLink) return
                    if (entryCount >= MAX_ZIP_ENTRIES) {
                        throw java.io.IOException(tr("压缩条目超过上限（$MAX_ZIP_ENTRIES 项）。", "Too many entries to compress (limit $MAX_ZIP_ENTRIES)."))
                    }
                    if (file.isDirectory) {
                        val dirEntry = if (entryPath.endsWith("/")) entryPath else "$entryPath/"
                        val children = file.listFiles()
                        if (children == null || children.isEmpty()) {
                            entryCount++
                            zos.putNextEntry(ZipEntry(dirEntry))
                            zos.closeEntry()
                        } else {
                            children.sortedBy { it.name.lowercase(Locale.US) }.forEach { child ->
                                addRecursive(child, dirEntry + child.name)
                            }
                        }
                    } else if (file.isFile) {
                        entryCount++
                        zos.putNextEntry(ZipEntry(entryPath))
                        file.inputStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                totalBytes += read
                                if (totalBytes > MAX_ZIP_BYTES) {
                                    throw java.io.IOException(tr("压缩总大小超过 256 MB 上限。", "Archive size exceeds 256 MB safety limit."))
                                }
                                zos.write(buffer, 0, read)
                            }
                        }
                        zos.closeEntry()
                    }
                }
                sources.forEach { src ->
                    if (src.exists()) addRecursive(src, src.name)
                }
            }
            outFile
        } catch (t: Throwable) {
            outFile.delete()
            throw t
        }
    }

    fun unzipTo(zipFile: File, destDir: File): Result<Int> = runCatching {
        if (!zipFile.isFile) throw java.io.FileNotFoundException(tr("压缩包不存在。", "Archive does not exist."))
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            throw java.io.IOException(tr("无法创建解压目标目录。", "Unable to create destination directory."))
        }
        // Fail closed on canonicalization errors — never fall back to raw absolutePath.
        val destCanonical = destDir.canonicalPath.trimEnd('/')
        var extracted = 0
        var totalBytes = 0L
        val buffer = ByteArray(32 * 1024)
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (extracted >= MAX_ZIP_ENTRIES) {
                    throw java.io.IOException(tr("压缩包条目超过上限（$MAX_ZIP_ENTRIES 项）。", "Archive exceeds entry limit ($MAX_ZIP_ENTRIES)."))
                }
                val name = entry.name.replace('\\', '/').trimStart('/')
                if (name.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                if (name.split('/').any { it == ".." }) {
                    throw java.io.IOException(tr("检测到不安全的压缩包路径（已拦截 Zip-Slip）：$name", "Blocked unsafe archive path (Zip-Slip): $name"))
                }
                val outFile = File(destDir, name)
                val outCanonical = outFile.canonicalPath
                if (outCanonical != destCanonical && !outCanonical.startsWith("$destCanonical/")) {
                    throw java.io.IOException(tr("检测到不安全的压缩包路径（已拦截 Zip-Slip）：$name", "Blocked unsafe archive path (Zip-Slip): $name"))
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            if (totalBytes > MAX_ZIP_BYTES) {
                                throw java.io.IOException(tr("解压体积超过 256 MB 安全上限。", "Extracted size exceeds 256 MB safety limit."))
                            }
                            fos.write(buffer, 0, read)
                        }
                    }
                }
                extracted++
                zis.closeEntry()
            }
        }
        extracted
    }

    fun searchContent(
        root: File,
        query: String,
        includeIgnored: Boolean = false,
        maxHits: Int = 80,
    ): List<ContentHit> {
        val q = query.trim()
        if (q.isEmpty() || !root.isDirectory) return emptyList()
        val base = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath).trimEnd('/')
        val hits = ArrayList<ContentHit>(maxHits.coerceAtMost(64))
        val queue = ArrayDeque<File>()
        queue.add(root)
        var visitedFiles = 0
        val maxFiles = 2_000
        while (queue.isNotEmpty() && hits.size < maxHits && visitedFiles < maxFiles) {
            val dir = queue.removeFirst()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (hits.size >= maxHits || visitedFiles >= maxFiles) break
                val isLink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                if (isLink) continue
                if (child.isDirectory) {
                    if (!includeIgnored && (child.name == ".git" || child.name == "node_modules")) continue
                    queue.add(child)
                    continue
                }
                visitedFiles++
                if (!child.isFile || child.length() == 0L || child.length() > LARGE_BYTES) continue
                val kind = kindOf(child, sniffContent = true)
                if (!editableAsText(kind)) continue
                val full = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                val rel = if (full.startsWith("$base/")) full.removePrefix("$base/") else child.name
                var perFile = 0
                runCatching {
                    val charset = sniffFileCharset(child) ?: Charsets.UTF_8
                    child.bufferedReader(charset).use { reader ->
                        var lineNo = 0
                        while (hits.size < maxHits && perFile < 3) {
                            val line = reader.readLine() ?: break
                            lineNo++
                            val idx = line.indexOf(q, ignoreCase = true)
                            if (idx >= 0) {
                                perFile++
                                val snippet = buildContentSnippet(line, idx, q.length)
                                hits.add(
                                    ContentHit(
                                        path = rel,
                                        lineNumber = lineNo,
                                        preview = snippet,
                                        entry = entryOf(child, rel, sniffContent = false),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        return hits
    }

    private fun buildContentSnippet(line: String, matchIdx: Int, queryLen: Int): String {
        val trimmed = line.trim()
        if (trimmed.length <= 120) return trimmed
        val leadTrimmed = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val relIdx = (matchIdx - leadTrimmed).coerceAtLeast(0)
        val start = (relIdx - 32).coerceAtLeast(0)
        val end = (relIdx + queryLen + 72).coerceAtMost(trimmed.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < trimmed.length) "…" else ""
        return prefix + trimmed.substring(start, end) + suffix
    }

    fun inspectProperties(
        file: File,
        guestRootfs: File? = null,
        hostToGuest: ((File) -> String)? = null,
    ): FileProperties {
        val path = file.toPath()
        val isLink = runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)
        val symlinkTarget = if (isLink) runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() else null
        val isDir = !isLink && file.isDirectory
        val kind = if (isDir) WorkspaceEntryKind.Directory else kindOf(file, sniffContent = true)
        val guestPath = hostToGuest?.invoke(file) ?: guestRootfs?.let { GuestWorkspacePath.hostToGuest(it, file) }
        val perms = buildString(3) {
            append(if (file.canRead()) 'r' else '-')
            append(if (file.canWrite()) 'w' else '-')
            append(if (file.canExecute()) 'x' else '-')
        }
        var size = if (isDir) 0L else file.length()
        var files = 0
        var dirs = 0
        var truncated = false
        if (isDir) {
            val queue = ArrayDeque<File>()
            queue.add(file)
            var visited = 0
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
                for (child in children) {
                    visited++
                    if (visited > MAX_PROPERTIES_VISITS) {
                        truncated = true
                        queue.clear()
                        break
                    }
                    val childLink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                    if (!childLink && child.isDirectory) {
                        dirs++
                        queue.add(child)
                    } else {
                        files++
                        if (!childLink) size += child.length()
                    }
                }
            }
        }
        val lines = if (!isDir && editableAsText(kind) && size <= LARGE_BYTES) {
            countLines(file)
        } else {
            null
        }
        return FileProperties(
            name = file.name.ifEmpty { "/" },
            hostPath = file.absolutePath,
            guestPath = guestPath,
            isDirectory = isDir,
            isSymlink = isLink,
            symlinkTarget = symlinkTarget,
            kind = kind,
            sizeBytes = size,
            fileCount = files,
            dirCount = dirs,
            statsTruncated = truncated,
            lineCount = lines,
            modifiedAt = file.lastModified(),
            permissions = perms,
        )
    }

    private fun countLines(file: File): Int? = runCatching {
        var count = 0
        var consumed = 0L
        var openLine = false
        var reachedEnd = false
        file.bufferedReader().use { reader ->
            val buffer = CharArray(COUNT_CHUNK_CHARS)
            while (true) {
                if (consumed >= COUNT_BUDGET_CHARS || count >= COUNT_CAP) break
                val read = reader.read(buffer)
                if (read < 0) {
                    reachedEnd = true
                    break
                }
                consumed += read
                for (index in 0 until read) {
                    if (buffer[index] == '\n') {
                        count++
                        openLine = false
                    } else {
                        openLine = true
                    }
                }
            }
        }
        if (!reachedEnd) null else if (openLine) count + 1 else count
    }.getOrNull()

    // ------------------------------------------------------------------ Writes ----

    fun createFile(parent: File, name: String): Result<File> = runCatching {
        val target = File(parent, name)
        if (WorkspacePiWrite.isPiJsonTarget(target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$name」了。", "\"$name\" already exists in this directory."))
        target.parentFile?.mkdirs()
        if (!target.createNewFile()) throw java.io.IOException(tr("无法在这个目录里新建文件。", "Unable to create file in this directory."))
        target
    }

    fun createDir(parent: File, name: String): Result<File> = runCatching {
        val target = File(parent, name)
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$name」了。", "\"$name\" already exists in this directory."))
        if (!target.mkdirs()) throw java.io.IOException(tr("无法在这个目录里新建文件夹。", "Unable to create folder in this directory."))
        target
    }

    fun rename(file: File, newName: String): Result<File> = runCatching {
        val target = File(file.parentFile, newName)
        if (WorkspacePiWrite.isPiJsonImport(file, target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$newName」了。", "\"$newName\" already exists in this directory."))
        if (!file.renameTo(target)) throw java.io.IOException(tr("重命名失败：${file.name} → $newName", "Rename failed: ${file.name} → $newName"))
        target
    }

    fun delete(file: File): Result<Unit> = runCatching {
        val path = file.toPath()
        val isLink = Files.isSymbolicLink(path)
        if (isLink || !file.isDirectory) {
            Files.deleteIfExists(path)
        } else {
            Files.walkFileTree(
                path,
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes,
                    ): java.nio.file.FileVisitResult {
                        Files.deleteIfExists(file)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: java.nio.file.Path,
                        exc: java.io.IOException?,
                    ): java.nio.file.FileVisitResult {
                        if (exc != null) throw exc
                        Files.deleteIfExists(dir)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                },
            )
        }
        if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw java.io.IOException(tr("删除失败：${file.absolutePath}", "Delete failed: ${file.absolutePath}"))
        }
    }

    fun writeText(file: File, text: String): Result<Unit> = runCatching {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    fun save(
        file: File,
        relativePath: String,
        text: String,
        openedStamp: String? = null,
        crlf: Boolean = false,
    ): Result<Unit> = runCatching {
        val body = text.replace("\r\n", "\n").let { if (crlf) it.replace("\n", "\r\n") else it }
        WorkspacePiWrite.problem(relativePath, file, body)?.let { throw java.io.IOException(it) }
        if (!WorkspacePiWrite.isPiDocumentPath(relativePath, file)) {
            if (WorkspacePiWrite.stampChanged(openedStamp, stampOf(file))) {
                throw java.io.IOException(WorkspacePiWrite.staleStampSentence())
            }
            atomicWriteText(file, body)
            return@runCatching
        }
        val written = PiConfigFiles.withLock(file) {
            if (WorkspacePiWrite.stampChanged(openedStamp, stampOf(file))) {
                throw java.io.IOException(WorkspacePiWrite.staleStampSentence())
            }
            PiConfigFiles.write(file, body, mode600 = WorkspacePiWrite.restrictToOwner(relativePath, file))
        }
        if (!written) {
            throw java.io.IOException(tr("写盘失败：${file.name}（原子替换没有成功，磁盘上的内容没有被改）", "Write failed: ${file.name} (atomic replace failed; file on disk was not modified)"))
        }
    }

    private fun atomicWriteText(file: File, text: String) {
        val target = if (Files.isSymbolicLink(file.toPath())) file.canonicalFile else file
        val parent = target.parentFile
        parent?.mkdirs()
        val tmp = File(parent, ".${target.name}.pi-save-${System.nanoTime()}")
        try {
            tmp.writeBytes(text.toByteArray(Charsets.UTF_8))
            if (target.exists() && target.canExecute()) tmp.setExecutable(true, true)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.io.IOException) {
                runCatching {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }.getOrElse { writeText(target, text).getOrThrow() }
            } catch (_: UnsupportedOperationException) {
                writeText(target, text).getOrThrow()
            }
        } finally {
            tmp.delete()
        }
    }

    internal class EditableText(val text: String, val crlf: Boolean, val stamp: String)

    fun readForEdit(file: File): Result<EditableText> = runCatching {
        if (!file.isFile) throw java.io.IOException(tr("这个文件已经不在了。", "This file no longer exists."))
        val size = file.length()
        if (size > EDIT_MAX_BYTES) {
            throw java.io.IOException(
                tr(
                    "这个文件有 ${formatSize(size)}，超过 ${formatSize(EDIT_MAX_BYTES)}，只能查看。需要编辑可使用「用其他应用打开」。",
                    "This file is ${formatSize(size)}, over the ${formatSize(EDIT_MAX_BYTES)} editing limit. Use \"Open with another app\" to edit.",
                ),
            )
        }
        val stamp = stampOf(file)
        val bytes = file.readBytes()
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw java.io.IOException(tr("这个文件不是 UTF-8 编码，只能只读查看（保存会写坏原始编码）。", "This file is not UTF-8 encoded and is view-only (saving would corrupt its encoding)."))
        }
        var crlfCount = 0
        var lfCount = 0
        var i = 0
        while (i < decoded.length) {
            if (decoded[i] == '\n') {
                if (i > 0 && decoded[i - 1] == '\r') crlfCount++ else lfCount++
            }
            i++
        }
        EditableText(decoded.replace("\r\n", "\n"), crlf = crlfCount > lfCount, stamp = stamp)
    }

    fun stampOf(file: File): String = "${file.length()}:${file.lastModified()}"

    fun nameProblem(name: String): String? = when {
        name.isBlank() -> tr("名字不能为空。", "Name cannot be empty.")
        name == "." || name == ".." -> tr("这个名字不能用。", "This name is not allowed.")
        name.contains('/') || name.contains('\\') -> tr("名字里不能有路径分隔符。", "Name cannot contain path separators.")
        name.any { it.code < 0x20 } -> tr("名字里不能有控制字符。", "Name cannot contain control characters.")
        name != name.trim() -> tr("名字首尾不能有空格。", "Name cannot start or end with spaces.")
        else -> null
    }

    // ------------------------------------------------------------ Formatting ----

    fun formatSize(bytes: Long): String = when {
        bytes < 1_000L -> "$bytes B"
        bytes < 1_000_000L -> oneDecimal(bytes / 1_000.0) + " KB"
        bytes < 1_000_000_000L -> oneDecimal(bytes / 1_000_000.0) + " MB"
        else -> oneDecimal(bytes / 1_000_000_000.0) + " GB"
    }

    private fun oneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)

    fun formatTime(millis: Long, now: Long = System.currentTimeMillis()): String {
        if (millis <= 0L) return tr("时间未知", "Unknown time")
        val stamp = SimpleDateFormat("HH:mm", Locale.US).format(Date(millis))
        val then = Calendar.getInstance().apply { timeInMillis = millis }
        val today = Calendar.getInstance().apply { timeInMillis = now }
        val yesterday = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val dayBefore = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, -2)
        }
        val sameYear = then.get(Calendar.YEAR) == today.get(Calendar.YEAR)
        return when {
            sameDay(then, today) -> tr("今天 $stamp", "Today $stamp")
            sameDay(then, yesterday) -> tr("昨天 $stamp", "Yesterday $stamp")
            sameDay(then, dayBefore) -> tr("前天 $stamp", "2 days ago $stamp")
            sameYear -> tr(
                "${then.get(Calendar.MONTH) + 1}月${then.get(Calendar.DAY_OF_MONTH)}日 $stamp",
                SimpleDateFormat("MMM d", Locale.US).format(Date(millis)) + " $stamp",
            )
            else -> tr(
                "${then.get(Calendar.YEAR)}年${then.get(Calendar.MONTH) + 1}月" +
                    "${then.get(Calendar.DAY_OF_MONTH)}日",
                SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(millis)),
            )
        }
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    fun middleEllipsis(text: String, max: Int): String {
        if (text.length <= max) return text
        val keep = max - 1
        val head = (keep + 1) / 2
        val tail = keep / 2
        return text.take(head) + "…" + text.takeLast(tail)
    }

    // --------------------------------------------------- Session Changes ----

    fun changedFiles(
        items: List<TranscriptItem>,
        extraPaths: Set<String> = emptySet(),
        guestWorkspace: String = "",
    ): List<ProjectFile> {
        val byPath = LinkedHashMap<String, ProjectFile>()
        fun findKey(candidate: String): String {
            if (candidate in byPath) return candidate
            return byPath.keys.firstOrNull { existing ->
                sameFile(existing, candidate, guestWorkspace)
            } ?: candidate
        }
        for (item in items) {
            when (item) {
                is ToolCall -> {
                    val path = argString(item.args, "file_path", "path") ?: continue
                    val action = ProjectFileAction.of(item.toolName) ?: continue
                    if (action == ProjectFileAction.Read) continue
                    val key = findKey(path)
                    val previous = byPath[key]
                    byPath[key] = ProjectFile(
                        path = key,
                        action = action,
                        at = maxOf(item.ts, previous?.at ?: 0L),
                        added = previous?.added ?: 0,
                        removed = previous?.removed ?: 0,
                    )
                }

                is app.pi.protocol.ToolDiff -> {
                    if (item.path.isEmpty()) continue
                    val key = findKey(item.path)
                    val previous = byPath[key]
                    byPath[key] = ProjectFile(
                        path = key,
                        action = previous?.action ?: ProjectFileAction.Edited,
                        at = maxOf(item.ts, previous?.at ?: 0L),
                        added = item.added,
                        removed = item.removed,
                    )
                }

                else -> Unit
            }
        }
        extraPaths.forEach { path ->
            val key = findKey(path)
            if (byPath[key] == null) {
                byPath[key] = ProjectFile(
                    path = key,
                    action = ProjectFileAction.Edited,
                    at = System.currentTimeMillis(),
                    added = 0,
                    removed = 0,
                )
            }
        }
        return byPath.values.sortedByDescending { it.at }
    }

    fun pendingWrite(items: List<TranscriptItem>): WorkspacePendingWrite? {
        val call = items.filterIsInstance<ToolCall>().lastOrNull { item ->
            (item.toolName == "write" || item.toolName == "edit") &&
                item.status == ToolStatus.Pending
        } ?: return null
        return WorkspacePendingWrite(
            path = argString(call.args, "file_path", "path") ?: call.argsSummary,
            action = ProjectFileAction.of(call.toolName) ?: ProjectFileAction.Wrote,
            receivedLines = app.pi.ui.blocks.lineCount(call.output),
            at = call.ts,
        )
    }

    fun durationFor(items: List<TranscriptItem>, path: String, guestWorkspace: String): Long? {
        val call = items.filterIsInstance<ToolCall>().lastOrNull { item ->
            if (ProjectFileAction.of(item.toolName) == null) return@lastOrNull false
            val touched = argString(item.args, "file_path", "path") ?: return@lastOrNull false
            sameFile(path, touched, guestWorkspace)
        } ?: return null
        return call.elapsedMs
    }

    fun sameFile(relativePath: String, touchedPath: String, guestWorkspace: String): Boolean =
        workspaceRelative(relativePath, guestWorkspace) == workspaceRelative(touchedPath, guestWorkspace)

    fun workspaceRelative(path: String, guestWorkspace: String): String =
        GuestWorkspacePath.relativeToWorkspace(path, guestWorkspace)
}

@Immutable
internal data class WorkspacePendingWrite(
    val path: String,
    val action: ProjectFileAction,
    val receivedLines: Int,
    val at: Long,
)

@Immutable
internal data class ContentHit(
    val path: String,
    val lineNumber: Int,
    val preview: String,
    val entry: WorkspaceEntry,
)

@Immutable
internal data class FileProperties(
    val name: String,
    val hostPath: String,
    val guestPath: String?,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val symlinkTarget: String?,
    val kind: WorkspaceEntryKind,
    val sizeBytes: Long,
    val fileCount: Int,
    val dirCount: Int,
    val statsTruncated: Boolean,
    val lineCount: Int?,
    val modifiedAt: Long,
    val permissions: String,
)
