package app.pi.ui.screens

import app.pi.i18n.tr
import app.pi.packages.PiConfigFiles
import app.pi.runtime.GuestWorkspacePath
import app.pi.protocol.ToolCall
import app.pi.protocol.TranscriptItem
import app.pi.protocol.ToolStatus
import app.pi.ui.blocks.argString
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 工作区目录树的一层，读在磁盘上，画在「全部文件」里。
 *
 * ## 它为什么不问引擎
 *
 * `design/ui-refactor/design-demos/workspace-final.html` 的顶栏下一行写的是
 * 「文件走宿主 File I/O，引擎没起来也能打开 · 编辑 · 删除」。工作区是 App 私有目录里的
 * 一个文件夹（`GuestWorkspacePath.RELATIVE`），所以这一层能力只有 `java.io.File`，
 * 没有 RPC、没有 root、没有 SAF。
 *
 * ## 为什么是纯 Kotlin（无 Compose、无 Context）
 *
 * 与 `ProjectResources.kt` 同一个理由：目录读取必须能脱离设备被检查，而这一层最容易
 * 悄悄编造数据（一个读失败的目录看起来与一个空目录一模一样）。所有函数只吃 `File`。
 */

/** 一个目录项长什么样，决定用哪个图标、能不能在查看器里打开。 */
internal enum class WorkspaceEntryKind {
    /** 目录：点进去。 */
    Directory,

    /** 文本：走只读文本查看器（可编辑）。 */
    Text,

    /** `.html`：走系统 WebView 渲染预览。 */
    Html,

    /**
     * 图片：查看器里直接画出来（可放大、可存到 Download）。
     *
     * 它以前落在 [Binary] 里，于是点开一张截图只有「这是二进制文件 / PNG 文件 / 2.4 MB」——
     * 而 App 有解码器、有查看器、有缩略图。判据只有一条：**我们能渲染的自己渲染，渲染不了的
     * 才交给系统**（[Binary]）。
     */
    Image,

    /** 音视频：查看器内直接使用 Jetpack Media3 ExoPlayer 原生播放。 */
    Media,

    /** 二进制：查看器不展开，只给类型与大小，并由系统里的应用去打开。 */
    Binary,
}

/**
 * 目录树里的一个条目。
 *
 * [path] 是**相对工作区根**的路径，`/` 分隔 —— 它是 pi 工具调用参数里那种拼法
 * （`ProjectFile.path`），所以「本次会话改过」的标记可以直接按它匹配。
 */
internal data class WorkspaceEntry(
    val name: String,
    val path: String,
    val kind: WorkspaceEntryKind,
    /** 0 for a directory: a directory's size would be the sum of its children. */
    val sizeBytes: Long,
    val modifiedAt: Long,
    /** Directory only. */
    val childCount: Int,
) {
    val isDirectory: Boolean get() = kind == WorkspaceEntryKind.Directory
}

/**
 * 打开一个文件的几种结局，每一种在界面上都有一个不重样的状态。
 *
 * 这是 design 稿 `binary` / `toolarge` / `viewing` 三个状态加一个失败态的数据面：
 * 图片不给字节（查看器自己按目标框采样解码）、二进制不给内容、超大文件只给前几行、
 * 读失败给原因 —— 四者都不是「空文件」。
 */
internal sealed interface WorkspaceOpen {
    /** 文本，整份（或行数封顶后截断）。 */
    data class Text(
        val lines: List<String>,
        /** null when the file was read whole and the count is therefore exact. */
        val totalLines: Int?,
        val truncated: Boolean,
    ) : WorkspaceOpen

    /**
     * 图片：**一个字节也不读**。
     *
     * 这个分支存在的全部意义就是让查看器走图片那条路而不是 [Binary]。大小与类型不在这里
     * 带一份：顶栏已经在显示 `大小 · 时间`，而类型由解码器按字节判断、由
     * `MimeTypeMap` 按后缀判断 —— 多一个没人读的字段就是第二份真相。
     */
    data object Image : WorkspaceOpen

    /** 音视频：**一个字节也不读**，交给原生 Media3 ExoPlayer 流式硬解播放。 */
    data object Media : WorkspaceOpen

    /** 二进制：不展开内容。 */
    data class Binary(val sizeBytes: Long, val typeLabel: String) : WorkspaceOpen

    /** 超大：只看前 [previewLines] 行，[omittedLines] 是没显示的那些。 */
    data class TooLarge(
        val sizeBytes: Long,
        val lines: List<String>,
        val omittedLines: Int?,
    ) : WorkspaceOpen

    /** 读失败：原因是给人看的，详情给复制。 */
    data class Failed(val reason: String, val detail: String?) : WorkspaceOpen
}

/**
 * 工作区里的文件读写。
 *
 * ## 大小与阈值（design 稿自己填的占位，见稿子底部第 8 条）
 *
 * 稿子写「超过 1 MB 只给前 25 行」，并自己注明这两个数字是占位。这里照抄这两个数，
 * 并再加一条**硬上限**（[MAX_TEXT_LINES]）：一个 50 MB 的 `.jsonl` 就算只读前 25 行也
 * 要先判断它是不是文本，所以每一条读取路径都封顶，绝不让 UI 线程之外的调用把整份文件
 * 拉进内存。
 */
internal object WorkspaceFiles {

    /** design 稿：`文件 2.4 MB。查看器不整份载入，只给前 25 行`。 */
    const val PREVIEW_LINES = 25

    /** design 稿第 8 条：这个数字是占位。1 MB 之上走「超大文件」看待。 */
    const val LARGE_BYTES = 1_000_000L

    /** 非超大文件的行数上限，防止一份巨大文件把内存拉爆。 */
    const val MAX_TEXT_LINES = 5_000

    /** 判定二进制时只看头部这么多字节。 */
    private const val SNIFF_BYTES = 8_192

    /** 行数扫描的上限：超过就报「还有更多」，不再往下数。 */
    private const val COUNT_CAP = 200_000

    /**
     * 数行数时的字符预算：32 MB。
     *
     * 一份「还有 N 行」的提示不值得为它读完一个几百 MB 的文件。读满就走 null（见
     * [countLines]），与超过 [COUNT_CAP] 时同一种答案。
     */
    private const val COUNT_BUDGET_CHARS = 32 * 1024 * 1024

    /** [countLines] 每次读的块大小。 */
    private const val COUNT_CHUNK_CHARS = 8 * 1024

    /**
     * 能渲染的图片后缀（[WorkspaceEntryKind.Image]）。
     *
     * 名单是「平台解码器画得出来」的那些：`BitmapFactory` 认 png/jpg/gif/webp/bmp，
     * `ico`/`heic`/`avif` 在较新的系统上也有解码器 —— 这里判的是**该不该交给图片查看器**，
     * 真解码不了时那一步会如实说「这张图片无法解码」（不是静默画空白）。
     *
     * 它们以前在 [BINARY_SUFFIXES] 里，所以点开一张图只有一句"这是二进制文件"。
     */
    private val IMAGE_SUFFIXES = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "avif",
    )

    private val AUDIO_SUFFIXES = setOf(
        "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac",
    )

    private val MEDIA_SUFFIXES = AUDIO_SUFFIXES + setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "3gp",
    )

    /** 已知的二进制后缀（`.so` / 压缩包 / 数据库 …）。图片与音视频分别走 [IMAGE_SUFFIXES] 与 [MEDIA_SUFFIXES]。 */
    private val BINARY_SUFFIXES = setOf(
        "so", "dylib", "dll", "a", "o", "class", "dex", "jar", "apk", "aar", "zip",
        "gz", "tgz", "bz2", "xz", "zst", "7z", "rar", "tar",
        "ttf", "otf", "woff", "woff2", "pdf", "db", "sqlite", "sqlite3", "bin", "dat",
        "keystore", "jks", "p12", "pfx",
    )

    fun isAudioOnly(file: File): Boolean =
        file.name.substringAfterLast('.', "").lowercase(Locale.US) in AUDIO_SUFFIXES

    /** A directory's newest mtime would need a walk; the board shows the directory's own. */
    fun list(dir: File): Result<List<WorkspaceEntry>> = runCatching {
        val children = dir.listFiles()
            ?: throw java.io.FileNotFoundException(tr("无法读取目录：${dir.absolutePath}", "Unable to read directory: ${dir.absolutePath}"))
        val base = dir.absolutePath
        children
            .map { child -> entryOf(child, child.absolutePath.removePrefix(base).trimStart('/')) }
            // design 稿：「目录在前」，其后各按名字排序。
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
    }

    private fun entryOf(file: File, relativePath: String): WorkspaceEntry = WorkspaceEntry(
        name = file.name,
        path = relativePath,
        kind = if (file.isDirectory) WorkspaceEntryKind.Directory else kindOf(file),
        sizeBytes = if (file.isDirectory) 0L else file.length(),
        modifiedAt = file.lastModified(),
        // `list()` 只要名字（不为每个子项建 File 对象），大目录（node_modules / .git）上快得多。
        childCount = if (file.isDirectory) file.list()?.size ?: 0 else 0,
    )

    fun kindOf(file: File): WorkspaceEntryKind {
        val name = file.name.lowercase(Locale.US)
        val suffix = name.substringAfterLast('.', "")
        if (suffix in IMAGE_SUFFIXES) return WorkspaceEntryKind.Image
        if (suffix in MEDIA_SUFFIXES) return WorkspaceEntryKind.Media
        if (suffix == "html" || suffix == "htm") return WorkspaceEntryKind.Html
        if (suffix in BINARY_SUFFIXES) return WorkspaceEntryKind.Binary
        return if (looksBinary(file)) WorkspaceEntryKind.Binary else WorkspaceEntryKind.Text
    }

    private fun looksBinary(file: File): Boolean = runCatching {
        // 空文件不可能是二进制，省一次打开。
        if (file.length() == 0L) return@runCatching false
        file.inputStream().use { input ->
            val buffer = ByteArray(SNIFF_BYTES)
            val read = input.read(buffer)
            if (read <= 0) return@use false
            for (index in 0 until read) {
                if (buffer[index] == 0.toByte()) return@use true
            }
            false
        }
    }.getOrDefault(false)

    /**
     * 二进制文件在查看器里的类型标签：后缀大写，没有后缀就说「无后缀」。
     *
     * 图片不再走这里（[WorkspaceEntryKind.Image] 有自己的查看器），所以它只有一个读者 ——
     * 给图片也贴一个「PNG 文件」的标签，才是把"能渲染"说成"打不开"。
     */
    fun binaryLabel(file: File): String {
        val suffix = file.name.substringAfterLast('.', "").uppercase(Locale.US)
        return if (suffix.isEmpty()) tr("无后缀", "No extension") else tr("$suffix 文件", "$suffix file")
    }

    /**
     * 这个条目能不能用**文本编辑器**改：[WorkspaceEntryKind.Text] 与 [WorkspaceEntryKind.Html]
     * （HTML 默认渲染预览，点「编辑」才进源码编辑态；新建的空 .html 之前因此既白屏又改不了）。
     *
     * 判据写在这里，因为查看器的顶栏与行菜单的「编辑」都问它；各判一次就会出现
     * 「菜单里有编辑、点开却没有编辑键」，或者更糟 —— 把图片/二进制当 UTF-8 文本写回去。
     * HTML 由 WebView 渲染，改它要走编辑态就绕开了渲染；目录根本不进查看器。
     */
    fun editableAsText(kind: WorkspaceEntryKind): Boolean =
        kind == WorkspaceEntryKind.Text || kind == WorkspaceEntryKind.Html

    fun isMarkdown(file: File): Boolean {
        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext == "md" || ext == "markdown" || ext == "mdx"
    }

    /**
     * 递归搜索项目内匹配 [query] 的文件与目录（跳过 `.git` / `node_modules`，除非 [includeIgnored] 为真）。
     * 严格限制返回数量与遍历上限，防止在超大目录上拖慢 IO。
     */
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
                val isLink = runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                val isDir = !isLink && child.isDirectory
                if (isDir && !includeIgnored && (child.name == ".git" || child.name == "node_modules")) continue
                val full = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                val rel = if (full.startsWith("$base/")) full.removePrefix("$base/") else child.name
                if (child.name.contains(q, ignoreCase = true) || rel.contains(q, ignoreCase = true)) {
                    results.add(entryOf(child, rel))
                }
                if (isDir) queue.add(child)
            }
        }
        return results.sortedWith(compareBy({ !it.isDirectory }, { it.path.lowercase(Locale.US) }))
    }

    /**
     * 在同目录创建副本（不跟随符号链接）。自动避开重名（`foo copy.kt`、`foo copy 2.kt`）。
     */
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
        if (java.nio.file.Files.isSymbolicLink(srcPath)) {
            val linkTarget = java.nio.file.Files.readSymbolicLink(srcPath)
            java.nio.file.Files.createSymbolicLink(target.toPath(), linkTarget)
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

    private const val MAX_ZIP_ENTRIES = 4_000
    private const val MAX_ZIP_BYTES = 256L * 1024L * 1024L
    private const val MAX_PROPERTIES_VISITS = 15_000

    fun isZipFile(file: File): Boolean =
        file.isFile && file.name.lowercase(Locale.US).endsWith(".zip")

    private fun isAncestorOrSame(ancestor: File, candidate: File): Boolean {
        val a = runCatching { ancestor.canonicalPath }.getOrDefault(ancestor.absolutePath).trimEnd('/')
        val c = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath).trimEnd('/')
        return c == a || c.startsWith("$a/")
    }

    /**
     * 将文件或目录复制到目标目录（不跟随符号链接，自动防重名、拦截父目录复制到子目录的死循环）。
     */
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

    /**
     * 将文件或目录移动到目标目录（优先原子 `renameTo`，跨文件系统自动退化为无跟随复制 + 删除）。
     */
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

    /**
     * 将一个或多个文件/目录打包为 ZIP 压缩包（不跟随符号链接，自动避开重名与输出文件自身）。
     */
    fun zipEntries(sources: List<File>, destDir: File, archiveName: String): Result<File> = runCatching {
        if (sources.isEmpty()) throw java.io.IOException(tr("没有可压缩的条目。", "No items selected to compress."))
        if (!destDir.isDirectory) throw java.io.IOException(tr("目标目录不可用。", "Destination directory is unavailable."))
        val baseClean = archiveName.trim().ifEmpty { "archive" }
        val fileName = if (baseClean.lowercase(Locale.US).endsWith(".zip")) baseClean else "$baseClean.zip"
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
                    val isLink = runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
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

    /**
     * 将 ZIP 文件安全解压到目标目录（严格校验 Zip-Slip 规范路径，限制条目数与总解压体积）。
     */
    fun unzipTo(zipFile: File, destDir: File): Result<Int> = runCatching {
        if (!zipFile.isFile) throw java.io.FileNotFoundException(tr("压缩包不存在。", "Archive does not exist."))
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            throw java.io.IOException(tr("无法创建解压目标目录。", "Unable to create destination directory."))
        }
        val destCanonical = runCatching { destDir.canonicalPath }.getOrDefault(destDir.absolutePath).trimEnd('/')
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
                val outFile = File(destDir, name)
                val outCanonical = runCatching { outFile.canonicalPath }.getOrDefault(outFile.absolutePath)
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

    /**
     * 在项目/目录内搜索文本文件内容（跳过二进制、符号链接、超过 1 MB 的大文件以及默认忽略目录）。
     * 单文件最多返回 3 条命中，避免单份超长压缩脚本占满整个结果列表。
     */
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
                val isLink = runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                if (isLink) continue
                if (child.isDirectory) {
                    if (!includeIgnored && (child.name == ".git" || child.name == "node_modules")) continue
                    queue.add(child)
                    continue
                }
                visitedFiles++
                if (!child.isFile || child.length() == 0L || child.length() > LARGE_BYTES) continue
                val kind = kindOf(child)
                if (kind != WorkspaceEntryKind.Text && kind != WorkspaceEntryKind.Html) continue
                val full = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                val rel = if (full.startsWith("$base/")) full.removePrefix("$base/") else child.name
                var perFile = 0
                runCatching {
                    child.bufferedReader().use { reader ->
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
                                        entry = entryOf(child, rel),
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

    /**
     * 读取文件或目录的详细属性（含宿主/容器路径、权限、递归体积与子项数、文本行数）。
     */
    fun inspectProperties(file: File, guestRootfs: File? = null): FileProperties {
        val path = file.toPath()
        val isLink = runCatching { java.nio.file.Files.isSymbolicLink(path) }.getOrDefault(false)
        val symlinkTarget = if (isLink) runCatching { java.nio.file.Files.readSymbolicLink(path).toString() }.getOrNull() else null
        val isDir = !isLink && file.isDirectory
        val kind = if (isDir) WorkspaceEntryKind.Directory else kindOf(file)
        val guestPath = guestRootfs?.let { GuestWorkspacePath.hostToGuest(it, file) }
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
                    val childLink = runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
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
        val lines = if (!isDir && (kind == WorkspaceEntryKind.Text || kind == WorkspaceEntryKind.Html) && size <= LARGE_BYTES) {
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

    /**
     * 读一个文本文件，按 design 稿的三档分流：整份 / 只预览前 25 行 / 二进制。
     *
     * 调用方保证这跑在 IO 线程（`withContext(Dispatchers.IO)`）。
     */
    fun open(file: File, kind: WorkspaceEntryKind): WorkspaceOpen {
        if (!file.isFile) {
            return WorkspaceOpen.Failed(
                reason = tr("这个文件已经不在了，可能被重命名或删掉。", "This file no longer exists. It may have been renamed or deleted."),
                detail = "java.io.FileNotFoundException: ${file.absolutePath}\n  (No such file or directory)",
            )
        }
        // 图片**不在这里读**：查看器按自己的目标框采样解码（`decodePiImageFile`），
        // 这里读一遍就等于一张 4000px 的截图先在内存里躺一份。
        if (kind == WorkspaceEntryKind.Image) return WorkspaceOpen.Image
        if (kind == WorkspaceEntryKind.Media) return WorkspaceOpen.Media
        if (kind == WorkspaceEntryKind.Binary) {
            return WorkspaceOpen.Binary(file.length(), binaryLabel(file))
        }
        val size = file.length()
        return runCatching {
            if (size > LARGE_BYTES) {
                val head = file.bufferedReader().use { reader ->
                    buildList {
                        repeat(PREVIEW_LINES) {
                            val line = reader.readLine() ?: return@repeat
                            add(line)
                        }
                    }
                }
                WorkspaceOpen.TooLarge(
                    sizeBytes = size,
                    lines = head,
                    omittedLines = countLines(file)?.minus(head.size),
                )
            } else {
                val lines = file.readLines()
                if (lines.size > MAX_TEXT_LINES) {
                    WorkspaceOpen.Text(lines.take(MAX_TEXT_LINES), lines.size, true)
                } else {
                    WorkspaceOpen.Text(lines, lines.size, false)
                }
            }
        }.getOrElse { error ->
            WorkspaceOpen.Failed(
                reason = tr("读不到这个文件：", "Unable to read this file: ") + (error.message ?: error::class.java.simpleName),
                detail = error.stackTraceToString(),
            )
        }
    }

    /**
     * 行数，**读到文件末尾**才算数；到不了末尾就是 null。
     *
     * 两处都不许编数字：
     *
     *  - 到不了 EOF（超过 [COUNT_CAP] 行或 [COUNT_BUDGET_CHARS] 个字符）就返回 null。
     *    原来的实现在到达上限时把**已经数到的**那个数当成总数返回，而调用方拿它算
     *    「还有 N 行」（`WorkspaceViewer` 的 `totalLines`）—— 一个 90 万行的日志会被
     *    报成 20 万行。KDoc 一直写着「不编一个数字回填」，代码在这一点上没有照做。
     *  - 顺带按**字节**封顶：原来用 `readLine()` 逐行数，等于为一句提示把整个文件读完，
     *    而且每行都分配一个 `String`（200 MB 的日志就是 200 MB 的临时对象）。按块扫字节
     *    既没有逐行分配，也在读满预算时立刻停下。
     *
     * `omittedLines`/`totalLines` 在 UI 上本来就是可空处理的（`TooLargeBody` 用
     * `?.plus`），所以 null 只是少一行数字，不会少一块界面。
     */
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

    // ------------------------------------------------------------------ 写 ----

    /** 新建一个空文件；已存在就是失败（不覆盖）。 */
    fun createFile(parent: File, name: String): Result<File> = runCatching {
        val target = File(parent, name)
        // 新建出来的是**空**文件，而 pi 会严格解析 `.pi/` 里的 JSON 文档：空文件就是"pi 读不了
        // 它"。新建这条路上没有任何内容可校验，所以拒绝（判定在 `WorkspacePiWrite.isPiJsonTarget`，
        // 基于真实路径），并给一句指向能改这类文件的地方的提示。
        if (WorkspacePiWrite.isPiJsonTarget(target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$name」了。", "\"$name\" already exists in this directory."))
        target.parentFile?.mkdirs()
        if (!target.createNewFile()) throw java.io.IOException(tr("无法在这个目录里新建文件。", "Unable to create file in this directory."))
        target
    }

    /** 新建一个目录；已存在就是失败（不合并）。 */
    fun createDir(parent: File, name: String): Result<File> = runCatching {
        val target = File(parent, name)
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$name」了。", "\"$name\" already exists in this directory."))
        if (!target.mkdirs()) throw java.io.IOException(tr("无法在这个目录里新建文件夹。", "Unable to create folder in this directory."))
        target
    }

    /** 改名（只动名字，内容不动）。目标已存在就是失败。 */
    fun rename(file: File, newName: String): Result<File> = runCatching {
        val target = File(file.parentFile, newName)
        // 改名搬的是磁盘上已有的字节，同样不经过写前校验：把外面的 `notes.json` 改成
        // `.pi/settings.json` 就等于让 pi 开始读一份没人校验过的设置 —— **搬进来**才拒绝。
        // `.pi` 内部改名（例如主题 `dark.json → dark2.json`）只换个名字，不改变"它本来就在 pi
        // 的项目目录里"这件事，所以放行（判定在 `WorkspacePiWrite.isPiJsonImport`）。
        if (WorkspacePiWrite.isPiJsonImport(file, target)) {
            throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
        }
        if (target.exists()) throw java.io.IOException(tr("这个目录里已经有「$newName」了。", "\"$newName\" already exists in this directory."))
        if (!file.renameTo(target)) throw java.io.IOException(tr("重命名失败：${file.name} → $newName", "Rename failed: ${file.name} → $newName"))
        target
    }

    /** 永久删除：目录连同内容一起删。design 稿的确认框就是这么说的。 */
    fun delete(file: File): Result<Unit> = runCatching {
        // 不能用 `File.deleteRecursively()`：它会**跟进目录符号链接**，目录里有一条指向别处的
        // 相对链接（pnpm 的 node_modules 就是），删它会把链接目标里的内容一起删掉。
        // 这里按 NOFOLLOW 走：符号链接本身当作一个文件删掉，绝不进入它的目标。
        val path = file.toPath()
        val isLink = java.nio.file.Files.isSymbolicLink(path)
        if (isLink || !file.isDirectory) {
            java.nio.file.Files.deleteIfExists(path)
        } else {
            java.nio.file.Files.walkFileTree(
                path,
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes,
                    ): java.nio.file.FileVisitResult {
                        java.nio.file.Files.deleteIfExists(file)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: java.nio.file.Path,
                        exc: java.io.IOException?,
                    ): java.nio.file.FileVisitResult {
                        if (exc != null) throw exc
                        java.nio.file.Files.deleteIfExists(dir)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                },
            )
        }
        if (java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw java.io.IOException(tr("删除失败：${file.absolutePath}", "Delete failed: ${file.absolutePath}"))
        }
    }

    fun writeText(file: File, text: String): Result<Unit> = runCatching {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    /**
     * 编辑器保存一次改动：走对的那条写入路径。
     *
     * `<workspace>/.pi/` 里的文件是 pi 会读的文件。以前这里和「Pi 文件」屏是两个写者：这一屏
     * 整份覆盖（`writeText`），那一屏是 `PiConfigFiles.withLock` + 原子替换 + 写前校验。
     * 同一个文件两条写法就是第二份真相，而且第二份还是坏的那份 —— 非原子的覆盖可以和 pi
     * 自己的写交织，把键丢掉；也没有任何东西拦住「写下去 pi 会抛」的内容。
     *
     * 现在只有一条：`.pi/` 里的路径一律走 [PiConfigFiles]（锁与原子替换的唯一实现，这里不写第二
     * 套），并且先过 [WorkspacePiWrite.problem]（`checkPiFileWrite`，与「Pi 文件」屏同一份
     * 判据）。其余路径保持原来的整份覆盖。
     *
     * @param relativePath 相对工作区根、`/` 分隔的路径（树里的显示路径）；由它决定这次写是
     *   不是 pi 的文件，**不是**由文件对象猜。
     * @return 失败时带一句给用户看的原因：校验不通过（原来写下去 pi 会抛/会整份忽略）、锁拿不
     *   到、或原子替换失败。三种都在磁盘上什么都没改。
     */
    fun save(
        file: File,
        relativePath: String,
        text: String,
        openedStamp: String? = null,
        crlf: Boolean = false,
    ): Result<Unit> = runCatching {
        // 编辑器里一律是 LF；原文件是 CRLF 的，写回时还原，免得每次保存都把整个文件的换行改掉。
        val body = text.replace("\r\n", "\n").let { if (crlf) it.replace("\n", "\r\n") else it }
        WorkspacePiWrite.problem(relativePath, file, body)?.let { throw java.io.IOException(it) }
        if (!WorkspacePiWrite.isPiDocumentPath(relativePath, file)) {
            // 普通文件也要查「打开之后有没有被改过」：Agent 可能正在写它，直接覆盖会吞掉那次改动。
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

    /**
     * 先写同目录的临时文件再改名替换：进程在写到一半被杀，原文件仍是完整的旧内容，
     * 不会留下半个文件。目标是符号链接时写到真实文件上，不把链接替换成普通文件。
     */
    private fun atomicWriteText(file: File, text: String) {
        val target = if (java.nio.file.Files.isSymbolicLink(file.toPath())) file.canonicalFile else file
        val parent = target.parentFile
        parent?.mkdirs()
        val tmp = File(parent, ".${target.name}.pi-save-${System.nanoTime()}")
        try {
            tmp.writeBytes(text.toByteArray(Charsets.UTF_8))
            if (target.exists() && target.canExecute()) tmp.setExecutable(true, true)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (ignored: java.io.IOException) {
                // 个别文件系统不支持原子改名：退成普通替换；仍失败再退回直接写。
                runCatching {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }.getOrElse { writeText(target, text).getOrThrow() }
            } catch (ignored: UnsupportedOperationException) {
                writeText(target, text).getOrThrow()
            }
        } finally {
            tmp.delete()
        }
    }

    /** 编辑器能编辑的文件大小上限：整份放进一个文本框，再大打字就明显卡。 */
    const val EDIT_MAX_BYTES = 400_000L

    internal class EditableText(val text: String, val crlf: Boolean, val stamp: String)

    /**
     * 为编辑**从磁盘读原文**（不是查看器那份按行拆开的预览）：
     *  - 末尾换行、行尾风格原样保留（CRLF 记下来，保存时还原）；
     *  - 严格按 UTF-8 解码，遇到非法字节直接拒绝（否则保存会把别的编码的文件写坏）；
     *  - 超过 [EDIT_MAX_BYTES] 拒绝；
     *  - 返回读取**之前**的文件指纹，保存时用它检测「期间被改过」。
     */
    fun readForEdit(file: File): Result<EditableText> = runCatching {
        if (!file.isFile) throw java.io.IOException(tr("这个文件已经不在了。", "This file no longer exists."))
        val size = file.length()
        if (size > EDIT_MAX_BYTES) {
            throw java.io.IOException(
                tr(
                    "这个文件有 ${formatSize(size)}，超过 ${formatSize(EDIT_MAX_BYTES)}，只能查看（编辑会很卡）。" +
                        "需要改的话用「用其他应用打开」。",
                    "This file is ${formatSize(size)}, over the ${formatSize(EDIT_MAX_BYTES)} editing limit (view-only to avoid lag). " +
                        "Use \"Open with another app\" to edit it.",
                ),
            )
        }
        val stamp = stampOf(file)
        val bytes = file.readBytes()
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        } catch (ignored: java.nio.charset.CharacterCodingException) {
            throw java.io.IOException(tr("这个文件不是 UTF-8 编码，只能查看（保存会把其中的字节写坏）。", "This file is not UTF-8 encoded and is view-only (saving would corrupt its bytes)."))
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

    /**
     * 一个名字能不能用：非空、不是 `.`/`..`、不含路径分隔符、不以空格结尾。
     *
     * 返回 null 表示可用，否则是给用户看的原因。它拦的是「名字里带 `/` 就等于在别处
     * 建东西」这一类事，而不是替用户决定命名风格。
     */
    fun nameProblem(name: String): String? = when {
        name.isBlank() -> tr("名字不能为空。", "Name cannot be empty.")
        name == "." || name == ".." -> tr("这个名字不能用。", "This name is not allowed.")
        name.contains('/') || name.contains('\\') -> tr("名字里不能有路径分隔符。", "Name cannot contain path separators.")
        name.any { it.code < 0x20 } -> tr("名字里不能有控制字符。", "Name cannot contain control characters.")
        name != name.trim() -> tr("名字首尾不能有空格。", "Name cannot start or end with spaces.")
        else -> null
    }

    // ------------------------------------------------------------ 展示格式 ----

    /** `2.4 MB` / `1.1 KB` / `301 B`（design 稿副行的写法）。 */
    fun formatSize(bytes: Long): String = when {
        bytes < 1_000L -> "$bytes B"
        bytes < 1_000_000L -> oneDecimal(bytes / 1_000.0) + " KB"
        bytes < 1_000_000_000L -> oneDecimal(bytes / 1_000_000.0) + " MB"
        else -> oneDecimal(bytes / 1_000_000_000.0) + " GB"
    }

    private fun oneDecimal(value: Double): String =
        String.format(Locale.US, "%.1f", value)

    /**
     * `今天 14:26` / `昨天 21:04` / **`前天 18:40`** / `9月3日 14:12` / `2025年9月3日`。
     *
     * 「前天」这一档是稿子写死的：`workspace-final.html:908` 的
     * `'src/session/fixtures/golden-order.txt'` 就是 `前天 18:40`。少了它，昨天以前、今年以内
     * 的日期直接从「昨天」跳到「9月3日」，两天前与三周前读起来一样模糊。
     */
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

    /**
     * 叶子名太长时中间省略（design 稿的面包屑：`mid(n, 16)`）。
     *
     * 与稿子的 `mid()` 逐字同规则：留头 `ceil((max-1)/2)`、留尾 `floor((max-1)/2)`，
     * 中间一个省略号。省略中间而不是末尾，是因为路径的两端才是有信息的那两端。
     */
    fun middleEllipsis(text: String, max: Int): String {
        if (text.length <= max) return text
        val keep = max - 1
        val head = (keep + 1) / 2
        val tail = keep / 2
        return text.take(head) + "…" + text.takeLast(tail)
    }

    // --------------------------------------------------- 本次会话改过（③） ----

    /**
     * 「本次会话改过」：转录里 `write` / `edit` 的路径，最新改动在上。
     *
     * ## 与 `PiProject.touchedFiles` 的关系
     *
     * 那个函数是**读到 + 写入 + 编辑**的合集（「碰过」），这一屏上一版列的就是它。
     * design 稿这一段的标题是「本次会话改过」，数据 `W_CHANGED` 里也只有 `write`/`edit`，
     * 稿子底部第 2 条自己写明口径是「write / edit 过的文件 + 你自己的 File I/O 编辑」。
     * 所以这里是它的一次筛选，**不是**另一套解析：`argString` 的键、`ToolDiff` 的
     * `+N −M` 全部沿用 `ProjectResources.kt` 里那套。
     *
     * @param extraPaths 本次会话里通过这一屏的编辑器亲手保存过的路径 —— 稿子第 2 条
     *   把「你自己的 File I/O 编辑」算进这一列。
     */
    fun changedFiles(items: List<TranscriptItem>, extraPaths: Set<String> = emptySet()): List<ProjectFile> {
        val byPath = LinkedHashMap<String, ProjectFile>()
        for (item in items) {
            when (item) {
                is ToolCall -> {
                    val path = argString(item.args, "file_path", "path") ?: continue
                    val action = ProjectFileAction.of(item.toolName) ?: continue
                    // `read` 是「碰到」不是「改过」，这一列不收。
                    if (action == ProjectFileAction.Read) continue
                    val previous = byPath[path]
                    byPath[path] = ProjectFile(
                        path = path,
                        action = action,
                        at = maxOf(item.ts, previous?.at ?: 0L),
                        added = previous?.added ?: 0,
                        removed = previous?.removed ?: 0,
                    )
                }

                is app.pi.protocol.ToolDiff -> {
                    if (item.path.isEmpty()) continue
                    val previous = byPath[item.path]
                    byPath[item.path] = ProjectFile(
                        path = item.path,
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
            if (byPath[path] == null) {
                byPath[path] = ProjectFile(
                    path = path,
                    action = ProjectFileAction.Edited,
                    at = System.currentTimeMillis(),
                    added = 0,
                    removed = 0,
                )
            }
        }
        return byPath.values.sortedByDescending { it.at }
    }

    /**
     * pi 正在写的那个文件（design 稿 ③ 里的 pending 行）。
     *
     * 判据是转录里 `status = Pending` 的 `write` / `edit` 工具卡 —— pi 一次只跑一个工具，
     * 所以取最后一条就是当下那一条。**已收到多少行**用 `ui.blocks.lineCount` 读 pi 已经
     * 流出来的输出（与「正在跑」的命令行同一个读数），拿不到就是 0，界面上就不写这半句。
     */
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

    /**
     * pi 为这个路径报的耗时（`ToolCall.elapsedMs` = `endedAt - ts`），或者 null。
     *
     * design 稿 ③ 的副行写的是 `edit · 214ms · 12 分钟前` —— 那个 `214ms` 是 pi 自己的
     * 读数（工具卡页脚用的同一个字段 `blocks/ToolOutputParse.kt:251`），不是这一屏计出来的。
     * 只有 pi 报了才写：一个没被计过时的工具调用不该显示 `0ms`。
     */
    fun durationFor(items: List<TranscriptItem>, path: String, guestWorkspace: String): Long? {
        val call = items.filterIsInstance<ToolCall>().lastOrNull { item ->
            if (ProjectFileAction.of(item.toolName) == null) return@lastOrNull false
            val touched = argString(item.args, "file_path", "path") ?: return@lastOrNull false
            sameFile(path, touched, guestWorkspace)
        } ?: return null
        return call.elapsedMs
    }

    /**
     * 一个「本次会话改过」的路径 ↔ 目录树里的相对路径是否指同一个文件。
     *
     * pi 的 `read`/`write`/`edit` 参数既可能是工作区相对路径（cwd 就是工作区），也可能带
     * guest 前缀。两边都先按 [workspaceRelative] 归一，再比 —— 认哪种拼法只写在一个地方。
     */
    fun sameFile(relativePath: String, touchedPath: String, guestWorkspace: String): Boolean =
        workspaceRelative(relativePath, guestWorkspace) == workspaceRelative(touchedPath, guestWorkspace)

    /**
     * 转录里那条路径 → **相对当前工作区**的路径。
     *
     * 规则本身在 [GuestWorkspacePath.relativeToWorkspace]（那是「一个目录的两个 guest 拼法」
     * 这条事实的 owner，bare-JVM harness 直接钉它）；这里只是这一屏用的名字。漏掉终端拼法
     * 的后果写在那个函数的 KDoc 里，正是用户报的「写完没被删，点开说被删了」。
     */
    fun workspaceRelative(path: String, guestWorkspace: String): String =
        GuestWorkspacePath.relativeToWorkspace(path, guestWorkspace)
}

/** ③ 里那条「pi 正在写这个文件」的行。 */
internal data class WorkspacePendingWrite(
    val path: String,
    val action: ProjectFileAction,
    val receivedLines: Int,
    val at: Long,
)

/** 全项目文本内容搜索的一条命中结果（文件路径 + 行号 + 摘要片段）。 */
internal data class ContentHit(
    val path: String,
    val lineNumber: Int,
    val preview: String,
    val entry: WorkspaceEntry,
)

/** 文件或目录的详细属性快照，供属性面板展示。 */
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
