package app.pi.bridge.studio.editor

import android.os.FileObserver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Atomic file persistence, pure content SHA-256 self-write deduplication (no fragile fixed
 * cooldown window), recursive multi-directory [FileObserver] with 150ms trailing debounce,
 * crash-recovery drafts (`.hyperframes/recovery/`), `.hyperframes/render-variables.json`,
 * and `.hyperframes/app-history.jsonl`.
 */
object StudioAtomicFileStore {

    private const val MAX_RECENT_OWN_HASHES = 8

    /** Queue of recent SHA-256 hashes written by Studio per canonical file path (consumer dedupe). */
    private val pendingOwnHashes = ConcurrentHashMap<String, ArrayDeque<String>>()

    /** Last known disk content SHA-256 per canonical file path to ignore unchanged duplicate events. */
    private val lastKnownDiskSha = ConcurrentHashMap<String, String>()

    /** Extensions that can affect live preview or timeline state when edited externally (e.g. by AI). */
    private val WATCHED_EXTENSIONS: Set<String> = setOf(
        "html", "htm", "css", "js", "mjs", "json", "svg",
        "png", "jpg", "jpeg", "webp", "gif", "avif", "bmp",
        "mp4", "m4v", "mov", "webm", "mkv",
        "mp3", "wav", "m4a", "aac", "ogg", "oga", "opus", "flac",
        "woff2", "woff", "ttf", "otf",
        "cube",
    )

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    fun sha256Text(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    /**
     * Atomically writes UTF-8 text via same-directory temp file -> `fsync` -> `renameTo`,
     * and records its SHA-256 fingerprint for consumer-based self-write deduplication.
     */
    fun writeTextAtomic(target: File, content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        return writeBytesAtomic(target, bytes)
    }

    fun writeBytesAtomic(target: File, bytes: ByteArray): String {
        val hash = sha256Hex(bytes)
        val key = canonicalKey(target)
        recordOwnHash(key, hash)

        target.parentFile?.mkdirs()
        val nonce = UUID.randomUUID().toString().take(8)
        val tmp = File(target.parentFile, ".${target.name}.$nonce.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        lastKnownDiskSha[key] = hash
        return hash
    }

    /** Records the baseline SHA-256 of a file we just read from disk so unchanged events are ignored. */
    fun recordObservedDiskHash(target: File, diskSha256: String) {
        lastKnownDiskSha[canonicalKey(target)] = diskSha256
    }

    /**
     * Pure content-fingerprint self-write deduplication (aligned with upstream `sdkSelfWriteRegistry`):
     * returns `true` if [diskSha256] matches a pending Studio write (consuming it) or matches
     * the already-observed disk baseline with zero content delta.
     */
    fun isOwnWriteOrNoOp(target: File, diskSha256: String): Boolean {
        val key = canonicalKey(target)
        val queue = pendingOwnHashes[key]
        if (queue != null) {
            val consumed = synchronized(queue) {
                val removed = queue.remove(diskSha256)
                removed
            }
            if (consumed) {
                lastKnownDiskSha[key] = diskSha256
                return true
            }
        }
        val prev = lastKnownDiskSha[key]
        if (prev != null && prev == diskSha256) {
            return true
        }
        lastKnownDiskSha[key] = diskSha256
        return false
    }

    /** Clears tracking state (used in tests or when Studio closes). */
    fun clearTracking() {
        pendingOwnHashes.clear()
        lastKnownDiskSha.clear()
    }

    private fun recordOwnHash(key: String, hash: String) {
        val queue = pendingOwnHashes.computeIfAbsent(key) { ArrayDeque() }
        synchronized(queue) {
            queue.addLast(hash)
            while (queue.size > MAX_RECENT_OWN_HASHES) {
                queue.removeFirst()
            }
        }
    }

    // ---- Crash recovery drafts: .hyperframes/recovery/<sha256>.json ----

    fun saveRecoveryDraft(projectDir: File, relativePath: String, htmlContent: String) {
        val dir = File(projectDir, ".hyperframes/recovery").apply { mkdirs() }
        val key = sha256Text(relativePath).take(16)
        val out = File(dir, "$key.json")
        val json = JSONObject().apply {
            put("relativePath", relativePath)
            put("savedAtMs", System.currentTimeMillis())
            put("sourceSha256", sha256Text(htmlContent))
            put("htmlContent", htmlContent)
        }
        writeTextAtomic(out, json.toString())
    }

    fun loadRecoveryDraft(projectDir: File, relativePath: String): StudioRecoveryDraft? = runCatching {
        val key = sha256Text(relativePath).take(16)
        val f = File(projectDir, ".hyperframes/recovery/$key.json")
        if (!f.isFile) return null
        val json = JSONObject(f.readText(Charsets.UTF_8))
        val html = json.optString("htmlContent")
        if (html.isBlank()) return null
        val targetFile = File(projectDir, relativePath)
        val currentHash = if (targetFile.isFile) sha256Text(targetFile.readText(Charsets.UTF_8)) else ""
        val draftHash = json.optString("sourceSha256", sha256Text(html))
        if (draftHash == currentHash) {
            f.delete()
            return null
        }
        StudioRecoveryDraft(
            targetRelativePath = json.optString("relativePath", relativePath),
            savedAtMs = json.optLong("savedAtMs", f.lastModified()),
            htmlContent = html,
            sourceSha256 = draftHash,
        )
    }.getOrNull()

    fun clearRecoveryDraft(projectDir: File, relativePath: String) {
        val key = sha256Text(relativePath).take(16)
        val f = File(projectDir, ".hyperframes/recovery/$key.json")
        if (f.exists()) f.delete()
    }

    // ---- Render variables: .hyperframes/render-variables.json ----

    fun readRenderVariables(projectDir: File): Map<String, String> = runCatching {
        val f = File(projectDir, ".hyperframes/render-variables.json")
        if (!f.isFile) return emptyMap()
        val json = JSONObject(f.readText(Charsets.UTF_8))
        val out = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = json.opt(k)?.toString().orEmpty()
        }
        out
    }.getOrDefault(emptyMap())

    fun writeRenderVariables(projectDir: File, values: Map<String, String>) {
        val json = JSONObject()
        for ((k, v) in values) {
            json.put(k, v)
        }
        writeTextAtomic(File(projectDir, ".hyperframes/render-variables.json"), json.toString(2) + "\n")
    }

    // ---- Human-AI turn log: .hyperframes/app-history.jsonl ----

    fun appendAppHistory(projectDir: File, entry: StudioAppHistoryEntry) {
        runCatching {
            val f = File(projectDir, ".hyperframes/app-history.jsonl")
            f.parentFile?.mkdirs()
            val line = JSONObject().apply {
                put("ts", entry.timestampMs)
                put("source", entry.source)
                put("summary", entry.summary)
                put("playheadMs", entry.playheadMs)
                put("selectedHfIds", JSONArray(entry.selectedHfIds))
            }.toString() + "\n"
            FileOutputStream(f, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun readAppHistory(projectDir: File, limit: Int = 50): List<StudioAppHistoryEntry> = runCatching {
        val f = File(projectDir, ".hyperframes/app-history.jsonl")
        if (!f.isFile) return emptyList()
        val lines = f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.takeLast(limit)
        lines.mapNotNull { line ->
            runCatching {
                val o = JSONObject(line)
                val idsArr = o.optJSONArray("selectedHfIds")
                val ids = ArrayList<String>()
                if (idsArr != null) {
                    for (i in 0 until idsArr.length()) {
                        idsArr.optString(i)?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                    }
                }
                StudioAppHistoryEntry(
                    timestampMs = o.optLong("ts", 0L),
                    source = o.optString("source", "studio"),
                    summary = o.optString("summary", o.optString("did", "")),
                    playheadMs = o.optLong("playheadMs", 0L),
                    selectedHfIds = ids,
                )
            }.getOrNull()
        }.reversed()
    }.getOrDefault(emptyList())

    internal fun isWatchedProjectFile(file: File): Boolean {
        val name = file.name
        if (name.startsWith(".") || name.endsWith(".tmp")) return false
        val ext = file.extension.lowercase(Locale.US)
        return ext in WATCHED_EXTENSIONS
    }

    /**
     * Collects all non-ignored directories under [projectDir] (up to depth 4) so Android's
     * non-recursive [FileObserver] covers root, `compositions/`, `compositions/components/`,
     * `assets/`, and any custom folders.
     */
    internal fun collectWatchedDirectories(projectDir: File, maxDepth: Int = 4): List<File> {
        if (!projectDir.isDirectory) return emptyList()
        val out = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            out.add(dir)
            if (depth >= maxDepth) return
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory && !StudioProjectScanner.isIgnoredDirectoryName(child.name)) {
                    walk(child, depth + 1)
                }
            }
        }
        walk(projectDir, 0)
        return out
    }

    /**
     * Recursive multi-directory [FileObserver] with:
     *  - Complete filtering of all 15 upstream `PREVIEW_IGNORED_DIRS` & `.tmp` files
     *  - Dynamic attachment when AI creates new subdirectories (e.g. `compositions/`, `assets/videos/`)
     *  - Pure SHA-256 content-fingerprint self-write deduplication
     *  - 150ms trailing debounce coalescing bursts of AI edits into a single smooth refresh
     */
    @Suppress("DEPRECATION")
    class ProjectFileWatcher(
        private val projectDir: File,
        private val debounceMs: Long = 150L,
        private val onExternalBatchChange: (List<String>) -> Unit,
    ) {
        private val lock = Any()
        private val observersByPath = LinkedHashMap<String, FileObserver>()
        private val pendingPaths = LinkedHashSet<String>()
        private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "StudioFileWatcher").apply { isDaemon = true }
        }
        private var flushTask: ScheduledFuture<*>? = null
        @Volatile private var stopped = false

        fun start() {
            synchronized(lock) {
                stopped = false
                stopObserversLocked()
                for (dir in collectWatchedDirectories(projectDir)) {
                    attachDirectoryLocked(dir)
                }
            }
        }

        fun stop() {
            synchronized(lock) {
                stopped = true
                flushTask?.cancel(false)
                flushTask = null
                pendingPaths.clear()
                stopObserversLocked()
            }
            runCatching { scheduler.shutdownNow() }
        }

        private fun stopObserversLocked() {
            for (obs in observersByPath.values) {
                runCatching { obs.stopWatching() }
            }
            observersByPath.clear()
        }

        private fun attachDirectoryLocked(dir: File) {
            if (stopped || !dir.isDirectory) return
            val key = canonicalKey(dir)
            if (key in observersByPath) return
            val mask = FileObserver.CLOSE_WRITE or
                FileObserver.MOVED_TO or
                FileObserver.DELETE or
                FileObserver.MOVED_FROM or
                FileObserver.CREATE
            // API 26 safe constructor: FileObserver(String, Int)
            val obs = object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (stopped || path.isNullOrBlank()) return
                    if (path.startsWith(".") || path.endsWith(".tmp")) return
                    if (StudioProjectScanner.isIgnoredDirectoryName(path)) return
                    val target = File(dir, path)
                    val evType = event and FileObserver.ALL_EVENTS

                    // Dynamically attach newly created subdirectories (e.g. AI creates `compositions/` or `assets/videos/`)
                    if ((evType and (FileObserver.CREATE or FileObserver.MOVED_TO)) != 0 && target.isDirectory) {
                        synchronized(lock) {
                            for (sub in collectWatchedDirectories(target, maxDepth = 3)) {
                                attachDirectoryLocked(sub)
                            }
                        }
                        // Also check if files already exist inside the moved/created directory
                        val relDir = relativePathOf(target)
                        if (relDir != null) scheduleEmit(relDir)
                        return
                    }

                    if (!isWatchedProjectFile(target)) return

                    // On delete/move-out, clear baseline and trigger refresh immediately
                    if ((evType and (FileObserver.DELETE or FileObserver.MOVED_FROM)) != 0) {
                        lastKnownDiskSha.remove(canonicalKey(target))
                        val rel = relativePathOf(target) ?: return
                        scheduleEmit(rel)
                        return
                    }

                    if (!target.isFile) return
                    // For small/medium text files compute exact SHA-256; for large binary media use size+mtime fingerprint
                    val fingerprint = if (target.length() <= 4L * 1024L * 1024L) {
                        runCatching { sha256Hex(target.readBytes()) }.getOrNull() ?: return
                    } else {
                        "bin:${target.length()}:${target.lastModified()}"
                    }
                    if (isOwnWriteOrNoOp(target, fingerprint)) return
                    val rel = relativePathOf(target) ?: return
                    scheduleEmit(rel)
                }
            }
            obs.startWatching()
            observersByPath[key] = obs
        }

        private fun relativePathOf(target: File): String? = runCatching {
            target.relativeTo(projectDir).path.replace(File.separatorChar, '/')
        }.getOrNull()

        private fun scheduleEmit(relPath: String) {
            synchronized(lock) {
                if (stopped) return
                pendingPaths.add(relPath)
                flushTask?.cancel(false)
                flushTask = scheduler.schedule({
                    val batch: List<String> = synchronized(lock) {
                        if (stopped || pendingPaths.isEmpty()) return@schedule
                        val copy = pendingPaths.toList()
                        pendingPaths.clear()
                        copy
                    }
                    runCatching { onExternalBatchChange(batch) }
                }, debounceMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
}
