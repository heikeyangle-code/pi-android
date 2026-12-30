package app.pi.bridge.studio.editor

import android.content.Context
import app.pi.runtime.PiPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * 1:1 upstream HyperFrames v0.10.82 persistent project history engine.
 *
 * Storage split (100% aligned with upstream `packages/core/src/cacheDir.ts` &
 * `packages/studio-server/src/history/projectHistory.ts`):
 *  - Inside the project directory: ONLY a 36-byte UUID at `.hyperframes/history-id`.
 *  - History repository (`project.json`, `log.jsonl`, content-addressed `blobs/`):
 *    written directly into the active Linux system's `~/.cache/hyperframes/history/<id>/`
 *    via [PiPaths.layout().hostHome]:
 *      - Ubuntu → `<rootfs>/root/.cache/hyperframes/history/<id>/`
 *      - Termux → `<termux.home>/.cache/hyperframes/history/<id>/`
 *    This means Studio and `pimedia history` / `pimedia catch-up` read the EXACT same physical
 *    file with zero bridge routes, zero extra mounts, complete Ubuntu/Termux isolation, and
 *    immunity to Android "clear app cache".
 */
class StudioProjectHistory(
    private val projectDir: File,
    private val historyRoot: File,
    private val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
) {
    private val lock = Any()
    private val historyId: String = ensureHistoryId()
    private val homeDir: File = File(historyRoot, historyId).apply { mkdirs() }
    private val blobsDir: File = File(homeDir, "blobs").apply { mkdirs() }
    private val logFile: File = File(homeDir, "log.jsonl")
    private val projectMetaFile: File = File(homeDir, "project.json")

    private val redoStack = ArrayDeque<RedoSnapshot>()

    private data class RedoSnapshot(
        val label: String,
        val filesAfter: Map<String, String>,
        val targets: List<String>,
    )

    init {
        ensureProjectRecord()
        ensureBaseline()
    }

    fun getHistoryId(): String = historyId

    fun getHistoryHomeDir(): File = homeDir

    /**
     * Records a person (Studio UI) edit step with before/after content snapshots in `blobs/`.
     */
    fun recordPersonStep(
        label: String,
        relativePath: String,
        beforeText: String,
        afterText: String,
        targetHfIds: List<String> = emptyList(),
    ): StudioHistoryEntry? = synchronized(lock) {
        if (beforeText == afterText) return null
        redoStack.clear()
        val beforeHash = storeBlob(beforeText)
        val afterHash = storeBlob(afterText)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val entryJson = JSONObject().apply {
            put("id", id)
            put("who", JSONObject().put("kind", "person").put("name", "You"))
            put("label", label)
            put("startedAt", now)
            put("endedAt", now)
            put(
                "files",
                JSONArray().put(
                    JSONObject()
                        .put("path", relativePath)
                        .put("before", beforeHash)
                        .put("after", afterHash),
                ),
            )
            if (targetHfIds.isNotEmpty()) {
                val arr = JSONArray()
                for (hf in targetHfIds) {
                    arr.put(JSONObject().put("file", relativePath).put("hfId", hf))
                }
                put("targets", arr)
            }
        }
        appendRecord(JSONObject().put("type", "entry").put("entry", entryJson))
        pruneBudgetIfNeeded()
        StudioHistoryEntry(
            id = id,
            label = label,
            whoKind = "person",
            whoName = "You",
            startedAtMs = now,
            endedAtMs = now,
            files = listOf(relativePath),
            targets = targetHfIds,
        )
    }

    /**
     * Records an external (AI / CLI) disk change detected by [StudioAtomicFileStore.ProjectFileWatcher].
     */
    fun recordExternalAgentChange(
        relativePath: String,
        beforeText: String?,
        afterText: String,
        label: String = "AI edit",
    ): StudioHistoryEntry? = synchronized(lock) {
        if (beforeText != null && beforeText == afterText) return null
        val beforeHash = beforeText?.let { storeBlob(it) }
        val afterHash = storeBlob(afterText)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val fileObj = JSONObject().put("path", relativePath).put("after", afterHash)
        if (beforeHash != null) fileObj.put("before", beforeHash)
        val entryJson = JSONObject().apply {
            put("id", id)
            put("who", JSONObject().put("kind", "agent").put("name", "AI"))
            put("label", label)
            put("startedAt", now)
            put("endedAt", now)
            put("files", JSONArray().put(fileObj))
        }
        appendRecord(JSONObject().put("type", "entry").put("entry", entryJson))
        pruneBudgetIfNeeded()
        StudioHistoryEntry(
            id = id,
            label = label,
            whoKind = "agent",
            whoName = "AI",
            startedAtMs = now,
            endedAtMs = now,
            files = listOf(relativePath),
            targets = emptyList(),
        )
    }

    fun listEntries(limit: Int = 60): List<StudioHistoryEntry> = synchronized(lock) {
        readRawEntries().takeLast(limit).map { parseEntryModel(it) }.reversed()
    }

    fun canUndo(): Boolean = synchronized(lock) { findNextUndoableEntry(readRawEntries()) != null }

    fun canRedo(): Boolean = synchronized(lock) { redoStack.isNotEmpty() }

    /**
     * Undoes the most recent non-undone entry, restoring its `before` blobs atomically and
     * appending a matching upstream `undoes` entry to `log.jsonl`.
     */
    fun undo(): StudioHistoryEntry? = synchronized(lock) {
        val rawEntries = readRawEntries()
        val target = findNextUndoableEntry(rawEntries) ?: return null
        val targetId = target.optString("id")
        val targetLabel = target.optString("label", "Edit")
        val filesArr = target.optJSONArray("files") ?: return null

        val restoredBefore = LinkedHashMap<String, String>()
        val redoAfter = LinkedHashMap<String, String>()
        val changedFilesJson = JSONArray()

        for (i in 0 until filesArr.length()) {
            val fObj = filesArr.optJSONObject(i) ?: continue
            val relPath = fObj.optString("path", "").trim()
            val beforeHash = fObj.optString("before", "").trim()
            if (relPath.isEmpty() || beforeHash.isEmpty()) continue
            val beforeContent = readBlob(beforeHash) ?: continue
            val diskFile = File(projectDir, relPath)
            val currentContent = if (diskFile.isFile) runCatching { diskFile.readText(Charsets.UTF_8) }.getOrDefault("") else ""
            val currentHash = storeBlob(currentContent)
            StudioAtomicFileStore.writeTextAtomic(diskFile, beforeContent)
            restoredBefore[relPath] = beforeContent
            redoAfter[relPath] = currentContent
            changedFilesJson.put(
                JSONObject()
                    .put("path", relPath)
                    .put("before", currentHash)
                    .put("after", beforeHash),
            )
        }
        if (restoredBefore.isEmpty()) return null

        redoStack.addLast(RedoSnapshot(label = targetLabel, filesAfter = redoAfter, targets = emptyList()))

        val now = System.currentTimeMillis()
        val undoId = UUID.randomUUID().toString()
        val undoJson = JSONObject().apply {
            put("id", undoId)
            put("who", JSONObject().put("kind", "person").put("name", "You"))
            put("label", "Undo: $targetLabel")
            put("startedAt", now)
            put("endedAt", now)
            put("undoes", targetId)
            put("files", changedFilesJson)
        }
        appendRecord(JSONObject().put("type", "entry").put("entry", undoJson))
        parseEntryModel(undoJson)
    }

    /**
     * Re-applies the last undone step atomically and records a new entry in `log.jsonl`.
     */
    fun redo(): StudioHistoryEntry? = synchronized(lock) {
        val snap = redoStack.removeLastOrNull() ?: return null
        val changedFilesJson = JSONArray()
        for ((relPath, afterContent) in snap.filesAfter) {
            val diskFile = File(projectDir, relPath)
            val beforeContent = if (diskFile.isFile) runCatching { diskFile.readText(Charsets.UTF_8) }.getOrDefault("") else ""
            val beforeHash = storeBlob(beforeContent)
            val afterHash = storeBlob(afterContent)
            StudioAtomicFileStore.writeTextAtomic(diskFile, afterContent)
            changedFilesJson.put(
                JSONObject()
                    .put("path", relPath)
                    .put("before", beforeHash)
                    .put("after", afterHash),
            )
        }
        val now = System.currentTimeMillis()
        val redoId = UUID.randomUUID().toString()
        val redoJson = JSONObject().apply {
            put("id", redoId)
            put("who", JSONObject().put("kind", "person").put("name", "You"))
            put("label", "Redo: ${snap.label}")
            put("startedAt", now)
            put("endedAt", now)
            put("files", changedFilesJson)
        }
        appendRecord(JSONObject().put("type", "entry").put("entry", redoJson))
        parseEntryModel(redoJson)
    }

    /**
     * Summarizes recent manual (`person`) edits since the last AI (`agent`) turn, used when
     * handing context over to AI via "Ask AI".
     */
    fun recentPersonSummary(maxItems: Int = 8): String = synchronized(lock) {
        val entries = readRawEntries()
        var lastAgentIdx = -1
        for (i in entries.indices.reversed()) {
            if (entries[i].optJSONObject("who")?.optString("kind") == "agent") {
                lastAgentIdx = i
                break
            }
        }
        val slice = if (lastAgentIdx >= 0) entries.drop(lastAgentIdx + 1) else entries
        val person = slice.filter { it.optJSONObject("who")?.optString("kind") == "person" }.takeLast(maxItems)
        if (person.isEmpty()) return ""
        person.joinToString("; ") { it.optString("label", "Edit") }
    }

    private fun ensureHistoryId(): String {
        val idFile = File(projectDir, ".hyperframes/history-id")
        if (idFile.isFile) {
            val existing = runCatching { idFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            if (existing != null && UUID_REGEX.matches(existing)) {
                return existing
            }
        }
        val fresh = UUID.randomUUID().toString()
        StudioAtomicFileStore.writeTextAtomic(idFile, "$fresh\n")
        return fresh
    }

    private fun ensureProjectRecord() {
        if (projectMetaFile.isFile) return
        val rec = JSONObject().apply {
            put("dir", runCatching { projectDir.canonicalPath }.getOrElse { projectDir.absolutePath })
            put("born", System.currentTimeMillis())
        }
        runCatching { StudioAtomicFileStore.writeTextAtomic(projectMetaFile, rec.toString(2) + "\n") }
    }

    private fun ensureBaseline() {
        if (logFile.isFile && logFile.length() > 0L) return
        val filesObj = JSONObject()
        val indexFile = File(projectDir, "index.html")
        if (indexFile.isFile) {
            val content = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrNull()
            if (content != null) {
                filesObj.put("index.html", storeBlob(content))
            }
        }
        val baseline = JSONObject().put("type", "baseline").put("files", filesObj)
        appendRecord(baseline)
    }

    private fun storeBlob(text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val hash = StudioAtomicFileStore.sha256Hex(bytes)
        val blobFile = File(blobsDir, hash)
        if (!blobFile.isFile) {
            runCatching {
                blobsDir.mkdirs()
                FileOutputStream(blobFile).use { it.write(bytes) }
            }
        }
        return hash
    }

    private fun readBlob(hash: String): String? {
        if (hash.isBlank() || hash.contains('/') || hash.contains("..")) return null
        val f = File(blobsDir, hash)
        if (!f.isFile) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    private fun appendRecord(record: JSONObject) {
        runCatching {
            homeDir.mkdirs()
            FileOutputStream(logFile, true).use { fos ->
                fos.write((record.toString() + "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun readRawEntries(): List<JSONObject> {
        if (!logFile.isFile) return emptyList()
        val lines = runCatching { logFile.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        val out = ArrayList<JSONObject>()
        for (line in lines) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val rec = runCatching { JSONObject(t) }.getOrNull() ?: continue
            if (rec.optString("type") == "entry") {
                rec.optJSONObject("entry")?.let { out.add(it) }
            }
        }
        return out
    }

    private fun findNextUndoableEntry(entries: List<JSONObject>): JSONObject? {
        val undoneIds = HashSet<String>()
        for (e in entries) {
            val u = e.optString("undoes", "").trim()
            if (u.isNotEmpty()) undoneIds.add(u)
        }
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            val id = e.optString("id", "").trim()
            val undoes = e.optString("undoes", "").trim()
            if (undoes.isNotEmpty()) continue
            if (id.isNotEmpty() && id !in undoneIds) {
                val files = e.optJSONArray("files")
                if (files != null && files.length() > 0) return e
            }
        }
        return null
    }

    private fun parseEntryModel(e: JSONObject): StudioHistoryEntry {
        val who = e.optJSONObject("who")
        val files = ArrayList<String>()
        e.optJSONArray("files")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("path")?.takeIf { it.isNotBlank() }?.let { files.add(it) }
            }
        }
        val targets = ArrayList<String>()
        e.optJSONArray("targets")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("hfId")?.takeIf { it.isNotBlank() }?.let { targets.add(it) }
            }
        }
        return StudioHistoryEntry(
            id = e.optString("id", ""),
            label = e.optString("label", "Edit"),
            whoKind = who?.optString("kind", "person") ?: "person",
            whoName = who?.optString("name", "You") ?: "You",
            startedAtMs = e.optLong("startedAt", 0L),
            endedAtMs = e.optLong("endedAt", 0L),
            files = files,
            targets = targets,
            undoes = e.optString("undoes", "").takeIf { it.isNotBlank() },
            restoredTo = e.optString("restoredTo", "").takeIf { it.isNotBlank() },
        )
    }

    private fun pruneBudgetIfNeeded() {
        val blobs = blobsDir.listFiles() ?: return
        var total = blobs.sumOf { it.length() }
        if (total <= budgetBytes) return
        val referenced = HashSet<String>()
        val recent = readRawEntries().takeLast(40)
        for (e in recent) {
            val arr = e.optJSONArray("files") ?: continue
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                f.optString("before").takeIf { it.isNotBlank() }?.let { referenced.add(it) }
                f.optString("after").takeIf { it.isNotBlank() }?.let { referenced.add(it) }
            }
        }
        val candidates = blobs.filter { it.name !in referenced }.sortedBy { it.lastModified() }
        for (f in candidates) {
            if (total <= (budgetBytes * 0.75).toLong()) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    companion object {
        const val DEFAULT_BUDGET_BYTES: Long = 32L * 1024L * 1024L
        private val UUID_REGEX = Regex("""^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""", RegexOption.IGNORE_CASE)

        /**
         * Resolves the upstream-identical history root inside the active Linux system's home:
         *  - Ubuntu → `<rootfs>/root/.cache/hyperframes/history`
         *  - Termux → `<termux.home>/.cache/hyperframes/history`
         * Falls back to `<appCacheDir>/hyperframes/history` only if `hostHome` cannot be created.
         */
        fun resolveActiveHistoryRoot(context: Context): File {
            val appCtx = context.applicationContext
            val fromActiveLayout = runCatching {
                val nativeLibDir = File(appCtx.applicationInfo.nativeLibraryDir)
                val hostHome = PiPaths(appCtx.filesDir, nativeLibDir).layout().hostHome
                val target = File(hostHome, ".cache/hyperframes/history")
                if (target.isDirectory || target.mkdirs()) target else null
            }.getOrNull()
            return fromActiveLayout ?: File(appCtx.cacheDir, "hyperframes/history").apply { mkdirs() }
        }

        /**
         * Disposable per-project media cache root in Android `appCtx.cacheDir` (proxies,
         * thumbnails, waveforms, UI session — safely reclaimable by Android OS).
         */
        fun resolveDisposableProjectCacheDir(context: Context, historyId: String): File {
            val appCtx = context.applicationContext
            return File(appCtx.cacheDir, "hyperframes/projects/$historyId").apply { mkdirs() }
        }
    }
}
