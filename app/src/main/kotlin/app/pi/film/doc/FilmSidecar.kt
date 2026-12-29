package app.pi.film.doc

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/**
 * OpenFilm-compatible `.openfilm/markers.json` item (`{id, t, clip?, name?, color}`).
 */
@Serializable
data class FilmMarker(
    val id: String,
    val t: Double,
    val clip: String? = null,
    val name: String? = null,
    /** OpenFilm named marker color: blue | green | yellow | orange | red | purple. */
    val color: String = "orange",
)

/**
 * Human lock stored in `.openfilm/ai.json`, keyed by `clipId` + `property` + optional
 * content fingerprint so external desktop edits never silently break anchor validity.
 */
@Serializable
data class FilmHumanLock(
    val clipId: String,
    val property: String = "*",
    val reason: String? = null,
    val sourceHash: String? = null,
    val createdAtMs: Long = 0L,
)

@Serializable
data class FilmApproval(
    val approved: Boolean,
    val note: String? = null,
    val updatedAtMs: Long = 0L,
)

/**
 * Extra pin metadata keyed by OpenFilm marker id (avoids duplicating absolute `at` times).
 */
@Serializable
data class FilmPinMeta(
    val markerId: String,
    val clipId: String? = null,
    val sourceOffsetSec: Double? = null,
    val boxX: Float? = null,
    val boxY: Float? = null,
    val boxW: Float? = null,
    val boxH: Float? = null,
    val note: String? = null,
    val resolved: Boolean = false,
)

@Serializable
data class FilmAiState(
    val version: Int = 1,
    val humanLocks: List<FilmHumanLock> = emptyList(),
    val approvals: Map<String, FilmApproval> = emptyMap(),
    val pins: List<FilmPinMeta> = emptyList(),
    val sceneGroups: Map<String, List<String>> = emptyMap(),
)

/**
 * Sidecar persistence for `.openfilm/markers.json` and `.openfilm/ai.json`.
 */
object FilmSidecarStore {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun loadMarkers(projectDir: File): List<FilmMarker> {
        val file = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.MARKERS_FILE}")
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<FilmMarker>>(file.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    fun encodeMarkers(markers: List<FilmMarker>): String = json.encodeToString(markers)

    fun encodeAiState(state: FilmAiState): String = json.encodeToString(state)

    fun saveMarkers(projectDir: File, markers: List<FilmMarker>) {
        val file = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.MARKERS_FILE}")
        writeAtomic(file, json.encodeToString(markers))
    }

    fun loadAiState(projectDir: File): FilmAiState {
        val file = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.AI_STATE_FILE}")
        if (!file.isFile) return FilmAiState()
        return runCatching {
            json.decodeFromString<FilmAiState>(file.readText(Charsets.UTF_8))
        }.getOrDefault(FilmAiState())
    }

    fun saveAiState(projectDir: File, state: FilmAiState) {
        val file = File(projectDir, "${FilmProtocol.STATE_DIR}/${FilmProtocol.AI_STATE_FILE}")
        writeAtomic(file, json.encodeToString(state))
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
}

/**
 * Structured reference URI used between Screening Canvas, Chat Composer, and Agent replies:
 * `film.html#t=1.25,3.5&xywh=0.1,0.2,0.4,0.3&clip=intro`
 */
data class FilmRef(
    val path: String = FilmProtocol.FILM_FILE,
    val startSec: Double? = null,
    val endSec: Double? = null,
    val boxX: Float? = null,
    val boxY: Float? = null,
    val boxW: Float? = null,
    val boxH: Float? = null,
    val clipId: String? = null,
    val selector: String? = null,
) {
    val hasBox: Boolean get() = boxX != null && boxY != null && boxW != null && boxH != null

    fun format(): String {
        val parts = ArrayList<String>(4)
        if (startSec != null) {
            val s = fmt2(startSec)
            if (endSec != null && endSec > startSec + 0.01) {
                parts.add("t=$s,${fmt2(endSec)}")
            } else {
                parts.add("t=$s")
            }
        }
        if (hasBox) {
            parts.add("xywh=${fmt3(boxX!!)},${fmt3(boxY!!)},${fmt3(boxW!!)},${fmt3(boxH!!)}")
        }
        clipId?.takeIf { it.isNotBlank() }?.let { parts.add("clip=$it") }
        selector?.takeIf { it.isNotBlank() }?.let {
            parts.add("at=${java.net.URLEncoder.encode(it, Charsets.UTF_8.name())}")
        }
        return if (parts.isEmpty()) path else "$path#${parts.joinToString("&")}"
    }

    companion object {
        private val REF_REGEX = Regex("""((?:[^\s"'`<>]*/)?film\.html#[^\s"'`<>)\]]+)""")

        fun parse(raw: String, stageWidth: Int = 1920, stageHeight: Int = 1080): FilmRef? {
            val trimmed = raw.trim()
            val hashIdx = trimmed.indexOf('#')
            val pathPart = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
            if (!pathPart.endsWith("film.html", ignoreCase = true)) return null
            if (hashIdx < 0) return FilmRef(path = pathPart)

            var startSec: Double? = null
            var endSec: Double? = null
            var bx: Float? = null
            var by: Float? = null
            var bw: Float? = null
            var bh: Float? = null
            var clip: String? = null
            var sel: String? = null

            val fragment = trimmed.substring(hashIdx + 1)
            if (!fragment.contains('=')) {
                // Upstream OpenFilm bare clip reference: film.html#<clipId>
                return FilmRef(path = pathPart, clipId = fragment.ifBlank { null })
            }

            for (kv in fragment.split('&')) {
                val eq = kv.indexOf('=')
                if (eq <= 0) {
                    if (clip == null && kv.isNotBlank()) clip = kv
                    continue
                }
                val k = kv.substring(0, eq).lowercase(Locale.US)
                val v = kv.substring(eq + 1)
                when (k) {
                    "t" -> {
                        val segs = v.split(',')
                        startSec = segs.getOrNull(0)?.toDoubleOrNull()
                        endSec = segs.getOrNull(1)?.toDoubleOrNull()
                    }
                    "xywh" -> {
                        val segs = v.split(',')
                        if (segs.size == 4) {
                            val rx = segs[0].toFloatOrNull()
                            val ry = segs[1].toFloatOrNull()
                            val rw = segs[2].toFloatOrNull()
                            val rh = segs[3].toFloatOrNull()
                            if (rx != null && ry != null && rw != null && rh != null) {
                                // Upstream OpenFilm emits integer stage pixels; normalize if any component > 1.
                                val isPixels = rx > 1f || ry > 1f || rw > 1f || rh > 1f
                                if (isPixels && stageWidth > 0 && stageHeight > 0) {
                                    bx = (rx / stageWidth).coerceIn(0f, 1f)
                                    by = (ry / stageHeight).coerceIn(0f, 1f)
                                    bw = (rw / stageWidth).coerceIn(0f, 1f)
                                    bh = (rh / stageHeight).coerceIn(0f, 1f)
                                } else {
                                    bx = rx.coerceIn(0f, 1f)
                                    by = ry.coerceIn(0f, 1f)
                                    bw = rw.coerceIn(0f, 1f)
                                    bh = rh.coerceIn(0f, 1f)
                                }
                            }
                        }
                    }
                    "clip" -> clip = v.ifBlank { null }
                    "at" -> sel = runCatching { java.net.URLDecoder.decode(v, Charsets.UTF_8.name()) }.getOrNull()
                }
            }
            return FilmRef(pathPart, startSec, endSec, bx, by, bw, bh, clip, sel)
        }

        fun extractAll(text: String): List<FilmRef> =
            REF_REGEX.findAll(text).mapNotNull { parse(it.groupValues[1]) }.toList()

        private fun fmt2(v: Double): String = "%.2f".format(Locale.US, v).trimEnd('0').trimEnd('.')
        private fun fmt3(v: Float): String =
            if (kotlin.math.abs(v - kotlin.math.round(v)) < 1e-4f) kotlin.math.round(v).toInt().toString()
            else "%.3f".format(Locale.US, v).trimEnd('0').trimEnd('.')
    }
}
