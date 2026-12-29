package app.pi.film.doc

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Snapshot-based version history under `.openfilm/history/`.
 *
 * Supports:
 * - Atomic snapshot before every edit batch (including whole-turn Agent rollback).
 * - Safety backup before restoring any older snapshot.
 * - Deterministic content hash (`rev`) and human-readable label.
 */
@Serializable
data class FilmHistoryEntry(
    val id: String,
    val rev: String,
    val timestampMs: Long,
    val actor: String,
    val label: String,
    val affectedClipIds: List<String> = emptyList(),
    val summary: String = "",
)

class FilmHistoryStore(private val projectDir: File) {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val historyDir: File get() = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.HISTORY_DIR}")
    private val indexFile: File get() = File(historyDir, "index.json")

    fun list(): List<FilmHistoryEntry> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<FilmHistoryEntry>>(indexFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList()).sortedByDescending { it.timestampMs }
    }

    fun record(
        filmHtml: String,
        actor: String,
        label: String,
        affectedClipIds: List<String> = emptyList(),
        summary: String = "",
        markersJson: String? = null,
        aiJson: String? = null,
        maxEntries: Int = 60,
    ): FilmHistoryEntry {
        historyDir.mkdirs()
        val rev = sha256Hex(filmHtml).take(16)
        val now = System.currentTimeMillis()
        val id = "${now}_${rev.take(8)}"
        val entryDir = File(historyDir, id).apply { mkdirs() }
        writeAtomic(File(entryDir, FilmProtocol.FILM_FILE), filmHtml)
        markersJson?.let { writeAtomic(File(entryDir, FilmProtocol.MARKERS_FILE), it) }
        aiJson?.let { writeAtomic(File(entryDir, FilmProtocol.AI_STATE_FILE), it) }

        val entry = FilmHistoryEntry(
            id = id,
            rev = rev,
            timestampMs = now,
            actor = actor,
            label = label,
            affectedClipIds = affectedClipIds,
            summary = summary,
        )
        val all = (listOf(entry) + list().filterNot { it.id == id }).take(maxEntries)
        writeIndex(all)
        // Prune snapshot folders no longer referenced by the index.
        val keep = all.map { it.id }.toSet()
        historyDir.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name !in keep) runCatching { child.deleteRecursively() }
        }
        return entry
    }

    fun readSnapshotHtml(entryId: String): String? {
        val f = File(historyDir, "$entryId/${FilmProtocol.FILM_FILE}")
        return if (f.isFile) f.readText(Charsets.UTF_8) else null
    }

    /**
     * Restores [entryId] into [projectDir]/film.html after first saving a safety snapshot
     * of the current document so restores are always reversible.
     */
    fun restore(entryId: String): FilmDoc? {
        val targetHtml = readSnapshotHtml(entryId) ?: return null
        val liveFilm = File(projectDir, FilmProtocol.FILM_FILE)
        if (liveFilm.isFile) {
            record(
                filmHtml = liveFilm.readText(Charsets.UTF_8),
                actor = "system",
                label = "Pre-restore backup ($entryId)",
                summary = "Automatic safety snapshot before restoring $entryId",
            )
        }
        writeAtomic(liveFilm, targetHtml)
        val snapMarkers = File(historyDir, "$entryId/${FilmProtocol.MARKERS_FILE}")
        if (snapMarkers.isFile) {
            val dst = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.MARKERS_FILE}")
            dst.parentFile?.mkdirs()
            snapMarkers.copyTo(dst, overwrite = true)
        }
        val snapAi = File(historyDir, "$entryId/${FilmProtocol.AI_STATE_FILE}")
        if (snapAi.isFile) {
            val dst = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.AI_STATE_FILE}")
            dst.parentFile?.mkdirs()
            snapAi.copyTo(dst, overwrite = true)
        }
        return FilmDocParser.parse(targetHtml)
    }

    private fun writeAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp-${System.nanoTime()}")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun writeIndex(entries: List<FilmHistoryEntry>) {
        historyDir.mkdirs()
        val tmp = File(historyDir, "index.json.tmp")
        tmp.writeText(json.encodeToString(entries), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        fun sha256Hex(text: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(text.toByteArray(Charsets.UTF_8))
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
