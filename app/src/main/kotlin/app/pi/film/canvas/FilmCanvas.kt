package app.pi.film.canvas

import app.pi.film.doc.FilmFileLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

class CanvasOpException(message: String) : Exception(message)

data class CanvasNode(
    val id: String,
    val x: Double,
    val y: Double,
    val w: Double? = null,
    val h: Double? = null,
    val z: Int? = null,
    val parent: String? = null,
    val byAgent: String? = null,
    val bySession: String? = null,
    val title: String? = null,
    /** note | file | group | cut | make */
    val kind: String,
    val text: String? = null,
    val color: String? = null,
    val versions: List<String> = emptyList(),
    val path: String? = null,
    val group: String? = null,
    val make: String? = null,
    val prompt: String? = null,
    val via: String? = null,
    val model: String? = null,
    val preset: String? = null,
    val opts: JSONObject? = null,
    val made: String? = null,
    val pictureRefs: JSONArray? = null,
)

data class CanvasEdge(
    val id: String,
    val from: String,
    val to: String,
    val order: Int? = null,
)

data class CanvasBoard(
    val nodes: List<CanvasNode> = emptyList(),
    val edges: List<CanvasEdge> = emptyList(),
    val name: String? = null,
)

/**
 * OpenFilm project canvas (`.openfilm/canvas.json`, others under `.openfilm/canvases/<id>.json`),
 * ported from `plugins/canvas/boards.mjs` (parseCanvas / applyCanvasOps / revOf).
 * Coordinates stored for children are relative to their group; [toBoard] turns them absolute for readers.
 */
class FilmCanvasStore(private val projectDir: File) {
    companion object {
        const val MAIN_BOARD = "main"
        private const val MAX_NODES = 2000
        private const val MAX_EDGES = 4000
        private const val FAR = 1e6
        private const val SIZE_MIN = 40.0
        private const val SIZE_MAX = 8000.0
        private const val SHORT_MAX = 120
        private const val NAME_MAX = 80
        private const val VERSIONS_MAX = 50
        private const val CARD_HEAD = 28.0
        private const val CARD_H = 350.0
        private const val GAP = 80.0
        private const val GROUP_PAD = 32.0
        private const val GROUP_HEAD = 20.0
        private const val FILE_W = 622.0
        private const val BETWEEN = 24.0
        private const val MAKE_W = 320.0
        private val GROUP_COLORS = setOf("gray", "red", "orange", "yellow", "green", "blue", "purple")
        private val MAKE_KINDS = setOf("image", "video", "sfx", "music", "tts")
        private val BOARD_ID = Regex("^[a-z0-9]{1,32}$")
        private val MAKE_OPT_FIELDS = setOf(
            "ratio", "sec", "frames", "quality", "mode", "size", "transparent",
            "format", "gifFrames", "frameMs", "mask", "markup", "count", "voice",
            "style", "effect", "camera",
        )

        fun revOf(text: String?, board: String = MAIN_BOARD): String {
            if (text == null) return ""
            val md = MessageDigest.getInstance("SHA-256")
            if (board != MAIN_BOARD) md.update((board + "\u0000").toByteArray(Charsets.UTF_8))
            md.update(text.toByteArray(Charsets.UTF_8))
            return md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }
    }

    private fun boardFile(board: String): File =
        if (board == MAIN_BOARD) File(projectDir, ".openfilm/canvas.json")
        else File(projectDir, ".openfilm/canvases/$board.json")

    private fun readText(board: String): String? {
        val f = boardFile(board)
        return if (f.isFile) runCatching { f.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    private fun writeText(board: String, text: String) {
        val f = boardFile(board)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "${f.name}.tmp-${System.nanoTime()}")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun listBoards(): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val mainText = readText(MAIN_BOARD)
        if (mainText != null) {
            val c = parse(runCatching { JSONObject(mainText) }.getOrNull() ?: JSONObject())
            out.add(JSONObject().put("id", MAIN_BOARD).apply { c.name?.let { put("name", it) } }.put("nodes", c.nodes.size))
        }
        val dir = File(projectDir, ".openfilm/canvases")
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?.forEach { f ->
                val id = f.name.removeSuffix(".json")
                if (!BOARD_ID.matches(id)) return@forEach
                val c = runCatching { parse(JSONObject(f.readText(Charsets.UTF_8))) }.getOrNull() ?: return@forEach
                out.add(JSONObject().put("id", id).apply { c.name?.let { put("name", it) } }.put("nodes", c.nodes.size))
            }
        if (out.none { it.optString("id") == MAIN_BOARD }) {
            out.add(0, JSONObject().put("id", MAIN_BOARD).put("nodes", 0))
        }
        return out
    }

    private fun boardExists(board: String): Boolean =
        board == MAIN_BOARD || (BOARD_ID.matches(board) && boardFile(board).isFile)

    fun read(board: String = MAIN_BOARD): Pair<CanvasBoard, String> {
        val text = readText(board)
        val canvas = if (text == null) CanvasBoard() else runCatching { parse(JSONObject(text)) }.getOrDefault(CanvasBoard())
        return toBoard(canvas) to revOf(text, board)
    }

    fun apply(board: String = MAIN_BOARD, ops: JSONArray, base: String? = null, byAgent: String? = null): JSONObject =
        synchronized(FilmFileLock.lock) {
            if (!boardExists(board)) throw CanvasOpException("画布不存在：$board")
            val currentText = readText(board)
            val currentRev = revOf(currentText, board)
            if (!base.isNullOrBlank() && base != currentRev) {
                val current = runCatching { parse(JSONObject(currentText ?: "{}")) }.getOrDefault(CanvasBoard())
                return JSONObject()
                    .put("ok", false)
                    .put("stale", true)
                    .put("rev", currentRev)
                    .put("canvas", toBoard(current).toJson())
                    .put("text", "board changed since base $base (now $currentRev); re-read and retry")
            }
            val canvas = runCatching { parse(JSONObject(currentText ?: "{}")) }.getOrDefault(CanvasBoard())
            val by = if (byAgent.isNullOrBlank()) null else JSONObject().put("agent", byAgent.take(SHORT_MAX))
            val res = applyOps(canvas, ops, by)
            val kept = res.first
            val withName = if (kept.name != null) kept else kept.copy(name = canvas.name)
            val text = withName.toJson().toString(1) + "\n"
            writeText(board, text)
            JSONObject()
                .put("ok", true)
                .put("rev", revOf(text, board))
                .put("canvas", toBoard(withName).toJson())
                .put("added", JSONArray(res.second))
        }

    fun writeWhole(board: String = MAIN_BOARD, canvas: CanvasBoard, base: String? = null): JSONObject =
        synchronized(FilmFileLock.lock) {
            val currentText = readText(board)
            val currentRev = revOf(currentText, board)
            if (!base.isNullOrBlank() && base != currentRev) {
                val current = runCatching { parse(JSONObject(currentText ?: "{}")) }.getOrDefault(CanvasBoard())
                return JSONObject().put("ok", false).put("stale", true).put("rev", currentRev)
                    .put("canvas", toBoard(current).toJson())
            }
            val kept = parse(canvas.toJson())
            val withName = if (canvas.name != null) kept.copy(name = canvas.name) else kept.copy(
                name = runCatching { parse(JSONObject(currentText ?: "{}")) }.getOrNull()?.name,
            )
            val text = withName.toJson().toString(1) + "\n"
            writeText(board, text)
            JSONObject().put("ok", true).put("rev", revOf(text, board)).put("canvas", toBoard(withName).toJson())
        }

    fun create(name: String? = null, from: String? = null): JSONObject = synchronized(FilmFileLock.lock) {
        val existing = listBoards().map { it.optString("id") }.toSet()
        var id: String
        var tries = 0
        do {
            id = System.currentTimeMillis().toString(36) + (tries++).toString(36)
        } while (id in existing || !BOARD_ID.matches(id))
        val src = if (!from.isNullOrBlank()) read(from).first else CanvasBoard()
        val canvas = CanvasBoard(src.nodes, src.edges, name?.trim()?.take(NAME_MAX)?.ifBlank { null })
        val text = canvas.toJson().toString(1) + "\n"
        writeText(id, text)
        JSONObject().put("ok", true).put("id", id).apply { canvas.name?.let { put("name", it) } }
    }

    fun delete(board: String): JSONObject = synchronized(FilmFileLock.lock) {
        if (!boardExists(board)) throw CanvasOpException("画布不存在：$board")
        val f = boardFile(board)
        if (board == MAIN_BOARD) {
            val others = File(projectDir, ".openfilm/canvases").listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?.sortedBy { it.name } ?: emptyList()
            val next = others.firstOrNull()
            if (next != null) {
                val text = next.readText(Charsets.UTF_8)
                writeText(MAIN_BOARD, text)
                next.delete()
            } else {
                f.delete()
            }
        } else {
            f.delete()
        }
        JSONObject().put("ok", true).put("boards", JSONArray(listBoards()))
    }

    fun rename(board: String, name: String): JSONObject = synchronized(FilmFileLock.lock) {
        if (!boardExists(board)) throw CanvasOpException("画布不存在：$board")
        val (canvas, rev) = read(board)
        val res = writeWhole(board, canvas.copy(name = name.trim().take(NAME_MAX).ifBlank { null }), base = rev)
        res
    }

    /** `canvas add <file…>`: project files laid in a row below what is already on the board. */
    fun addFiles(board: String, files: List<String>): JSONObject = synchronized(FilmFileLock.lock) {
        if (!boardExists(board)) throw CanvasOpException("画布不存在：$board")
        if (files.isEmpty()) throw CanvasOpException("需要要放到画布上的文件")
        val paths = files.map { given ->
            val f = if (File(given).isAbsolute) File(given) else File(projectDir, given)
            val rel = runCatching { f.canonicalFile.relativeTo(projectDir.canonicalFile).path }.getOrNull()
            if (rel.isNullOrBlank() || rel.startsWith("..")) throw CanvasOpException("$given 不在工程内：请先拷贝进 ${projectDir.name}")
            if (!f.isFile) throw CanvasOpException("$given 不存在")
            rel.replace(File.separatorChar, '/')
        }
        val (canvas, rev) = read(board)
        val probe = applyOps(canvas, JSONArray().put(JSONObject().put("op", "add").put("kind", "file").put("path", paths[0])), null)
        val first = probe.first.nodes.firstOrNull { it.id in probe.second }
        val x0 = first?.x ?: 0.0
        val y0 = first?.y ?: 0.0
        val steps = JSONArray()
        paths.forEachIndexed { i, p ->
            steps.put(
                JSONObject()
                    .put("op", "add").put("kind", "file").put("path", p)
                    .put("x", x0 + i * (FILE_W + BETWEEN))
                    .put("y", y0),
            )
        }
        apply(board, steps, base = rev)
    }

    /** Ordered project-relative file paths for the storyboard → timeline action. */
    fun orderedPaths(board: String = MAIN_BOARD, cutId: String? = null): List<String> {
        val (canvas, _) = read(board)
        val byId = canvas.nodes.associateBy { it.id }
        val cut = canvas.nodes.firstOrNull { it.id == cutId && it.kind == "cut" }
            ?: canvas.nodes.firstOrNull { it.kind == "cut" }
        if (cut != null) {
            return canvas.edges.filter { it.to == cut.id }
                .sortedWith(compareBy<CanvasEdge> { it.order ?: Int.MAX_VALUE }.thenBy { it.id })
                .mapNotNull { e -> byId[e.from] }
                .flatMap { node ->
                    if (node.kind == "file") listOfNotNull(node.path)
                    else canvas.edges.filter { it.to == node.id }
                        .sortedWith(compareBy<CanvasEdge> { it.order ?: Int.MAX_VALUE }.thenBy { it.id })
                        .mapNotNull { e -> byId[e.from]?.takeIf { it.kind == "file" }?.path }
                }
                .distinct()
        }
        return canvas.nodes.filter { it.kind == "file" && !it.path.isNullOrBlank() }
            .sortedWith(compareBy<CanvasNode> { it.y }.thenBy { it.x })
            .mapNotNull { it.path }
            .distinct()
    }

    // ── parsing / normalisation (mirrors upstream parseCanvas) ──────────────────────────

    private fun place(v: Any?): Double? {
        val d = when (v) {
            is Number -> v.toDouble()
            else -> null
        } ?: return null
        if (!d.isFinite() || kotlin.math.abs(d) > FAR) return null
        return d.roundToLong().toDouble()
    }

    private fun size(v: Any?): Double? {
        val d = when (v) {
            is Number -> v.toDouble()
            else -> null
        } ?: return null
        if (!d.isFinite()) return null
        return min(SIZE_MAX, max(SIZE_MIN, d)).roundToLong().toDouble()
    }

    private fun projectPath(v: Any?): String? {
        val s = v as? String ?: return null
        if (s.isEmpty() || s.length > 1024 || s.startsWith("/") || s.contains('\\')) return null
        for (part in s.split('/')) {
            if (part == ".." || part.isEmpty() || part == ".openfilm") return null
        }
        return s
    }

    private fun isId(v: Any?): Boolean {
        val s = v as? String ?: return false
        return s.isNotEmpty() && s.length <= 64
    }

    private fun short(v: Any?): String? {
        val s = v as? String ?: return null
        return s.takeIf { it.isNotEmpty() && it.length <= SHORT_MAX }
    }

    fun parse(raw: JSONObject): CanvasBoard {
        val out = ArrayList<CanvasNode>()
        val ids = HashSet<String>()
        val rawNodes = raw.optJSONArray("nodes") ?: JSONArray()
        for (i in 0 until rawNodes.length()) {
            if (out.size >= MAX_NODES) break
            val n = rawNodes.optJSONObject(i) ?: continue
            val id = n.opt("id")
            if (!isId(id) || ids.contains(id as String)) continue
            val x = place(n.opt("x")) ?: continue
            val y = place(n.opt("y")) ?: continue
            val w = size(n.opt("w"))
            val h = size(n.opt("h"))
            val zRaw = n.opt("z") as? Number
            val z = zRaw?.let { num ->
                val d = num.toDouble()
                if (d.isFinite() && d > 0 && d == Math.floor(d) && d <= Int.MAX_VALUE.toDouble()) d.toInt() else null
            }
            val parent = (n.opt("parent") as? String)?.takeIf { isId(it) }
            var byAgent: String? = null
            var bySession: String? = null
            (n.opt("by") as? JSONObject)?.let { by ->
                byAgent = short(by.opt("agent"))
                bySession = short(by.opt("session"))
            }
            val title = (n.opt("title") as? String)?.trim()?.take(SHORT_MAX)?.takeIf { it.isNotEmpty() }
            val make = (n.opt("make") as? String)?.takeIf { it in MAKE_KINDS }
            val node: CanvasNode = when {
                make != null -> {
                    val o = n.optJSONObject("opts") ?: JSONObject()
                    val opts = JSONObject()
                    for (k in MAKE_OPT_FIELDS) {
                        if (!o.has(k)) continue
                        val v = o.opt(k)
                        if (v == null || v == JSONObject.NULL) continue
                        val ok = when (k) {
                            "sec" -> (v as? Number)?.toDouble()?.let { it > 0 && it <= 600 } == true
                            "frames", "transparent" -> v is Boolean && v == true
                            "mode" -> v is String && v in setOf("text", "omni", "first", "firstLast", "refs")
                            "format" -> v is String && (v == "gif" || v == "svg")
                            "gifFrames" -> (v as? Number)?.toInt()?.let { it in 2..16 } == true
                            "frameMs" -> (v as? Number)?.toInt()?.let { it in 20..2000 } == true
                            "mask", "markup" -> projectPath(v) != null
                            "count" -> (v as? Number)?.toInt()?.let { it == 1 || it == 2 || it == 4 } == true
                            else -> short(v) != null
                        }
                        if (ok) {
                            opts.put(k, if (v is Number && (k == "sec" || k == "gifFrames" || k == "frameMs")) v.toDouble() else v)
                        }
                    }
                    val versions = (n.optJSONArray("versions")?.let { arr ->
                        (0 until arr.length()).mapNotNull { idx -> projectPath(arr.opt(idx)) }
                    } ?: emptyList()).takeLast(VERSIONS_MAX)
                    val shownPath = projectPath(n.opt("path"))?.takeIf { it in versions } ?: versions.lastOrNull()
                    val prompt = n.opt("prompt") as? String ?: ""
                    CanvasNode(
                        id = id as String, x = x, y = y, w = w, h = h, z = z, parent = parent,
                        byAgent = byAgent, bySession = bySession, title = title,
                        kind = "make", make = make, prompt = prompt,
                        via = short(n.opt("via")), model = short(n.opt("model")), preset = short(n.opt("preset")),
                        opts = opts.takeIf { it.length() > 0 }, versions = versions, path = shownPath,
                        made = short(n.opt("made")),
                        pictureRefs = n.optJSONArray("pictureRefs"),
                    )
                }
                n.opt("cut") == true -> CanvasNode(
                    id = id as String, x = x, y = y, w = w, h = h, z = z, parent = parent,
                    byAgent = byAgent, bySession = bySession, title = title, kind = "cut",
                )
                projectPath(n.opt("path")) != null -> CanvasNode(
                    id = id as String, x = x, y = y, w = w, h = h, z = z, parent = parent,
                    byAgent = byAgent, bySession = bySession, title = title, kind = "file",
                    path = n.opt("path") as String,
                )
                n.opt("text") is String -> {
                    val color = (n.opt("color") as? String)?.takeIf { it != "gray" && it in GROUP_COLORS }
                    val versions = (n.optJSONArray("versions")?.let { arr ->
                        (0 until arr.length()).mapNotNull { idx -> (arr.opt(idx) as? String)?.takeIf { it.isNotBlank() } }
                    } ?: emptyList()).takeLast(VERSIONS_MAX)
                    CanvasNode(
                        id = id as String, x = x, y = y, w = w, h = h, z = z, parent = parent,
                        byAgent = byAgent, bySession = bySession, title = title, kind = "note",
                        text = n.opt("text") as String, color = color, versions = versions,
                    )
                }
                n.opt("group") is String -> CanvasNode(
                    id = id as String, x = x, y = y, w = w, h = h, z = z,
                    byAgent = byAgent, bySession = bySession, kind = "group",
                    group = (n.opt("group") as String).trim().take(NAME_MAX),
                    color = (n.opt("color") as? String)?.takeIf { it in GROUP_COLORS } ?: "gray",
                )
                else -> continue
            }
            out.add(node)
            ids.add(node.id)
        }
        val groups = out.filter { it.kind == "group" }.map { it.id }.toSet()
        val cleanedNodes = out.map { n -> if (n.parent != null && n.parent !in groups) n.copy(parent = null) else n }
        val edges = ArrayList<CanvasEdge>()
        val seenEdges = HashSet<String>()
        val rawEdges = raw.optJSONArray("edges") ?: JSONArray()
        for (i in 0 until rawEdges.length()) {
            if (edges.size >= MAX_EDGES) break
            val e = rawEdges.optJSONObject(i) ?: continue
            val id = e.opt("id")
            val from = e.opt("from") as? String
            val to = e.opt("to") as? String
            if (!isId(id) || from == null || to == null || from !in ids || to !in ids || from == to) continue
            val key = "$from>$to"
            if (!seenEdges.add(key)) continue
            val order = (e.opt("order") as? Number)?.toInt()?.takeIf { it >= 0 && it < MAX_EDGES }
            edges.add(CanvasEdge(id = id as String, from = from, to = to, order = order))
        }
        val name = (raw.opt("name") as? String)?.trim()?.take(NAME_MAX)?.takeIf { it.isNotEmpty() }
        return CanvasBoard(cleanedNodes, edges, name)
    }

    private fun CanvasNode.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("x", x.roundToLong())
        put("y", y.roundToLong())
        w?.let { put("w", it.roundToLong()) }
        h?.let { put("h", it.roundToLong()) }
        z?.let { put("z", it) }
        parent?.let { put("parent", it) }
        if (byAgent != null) {
            put("by", JSONObject().put("agent", byAgent).apply { bySession?.let { put("session", it) } })
        }
        title?.let { put("title", it) }
        when (kind) {
            "make" -> {
                put("make", make)
                prompt?.let { put("prompt", it) }
                via?.let { put("via", it) }
                model?.let { put("model", it) }
                preset?.let { put("preset", it) }
                opts?.takeIf { it.length() > 0 }?.let { put("opts", it) }
                if (versions.isNotEmpty()) put("versions", JSONArray(versions))
                path?.let { put("path", it) }
                made?.let { put("made", it) }
                pictureRefs?.takeIf { it.length() > 0 }?.let { put("pictureRefs", it) }
            }
            "cut" -> put("cut", true)
            "file" -> path?.let { put("path", it) }
            "note" -> {
                put("text", text ?: "")
                color?.let { put("color", it) }
                if (versions.isNotEmpty()) put("versions", JSONArray(versions))
            }
            "group" -> {
                put("group", group ?: "Group")
                put("color", color ?: "gray")
            }
        }
    }

    fun encode(canvas: CanvasBoard): JSONObject = canvas.toJson()

    private fun CanvasBoard.toJson(): JSONObject = JSONObject().apply {
        put("nodes", JSONArray().apply { for (n in nodes) put(n.toJson()) })
        put("edges", JSONArray().apply {
            for (e in edges) {
                put(JSONObject().apply {
                    put("id", e.id)
                    put("from", e.from)
                    put("to", e.to)
                    e.order?.let { put("order", it) }
                })
            }
        })
        name?.let { put("name", it) }
    }

    /** Children coordinates made absolute (what agents read). */
    private fun toBoard(canvas: CanvasBoard): CanvasBoard {
        val byId = canvas.nodes.associateBy { it.id }
        return canvas.copy(nodes = canvas.nodes.map { n ->
            val p = n.parent?.let { byId[it] }
            if (p != null) n.copy(x = n.x + p.x, y = n.y + p.y) else n
        })
    }

    // ── applyCanvasOps (mirrors upstream) ──────────────────────────────────────────────

    private fun kindOf(n: CanvasNode): String = n.kind

    private fun defaultWidth(n: CanvasNode): Double = when (n.kind) {
        "make" -> if (n.make == "sfx" || n.make == "music" || n.make == "tts") MAKE_W else {
            val ratio = n.opts?.optString("ratio", "")?.takeIf { it.isNotBlank() } ?: "16:9"
            val parts = ratio.split(':')
            val a = parts.getOrNull(0)?.toDoubleOrNull()
            val b = parts.getOrNull(1)?.toDoubleOrNull()
            if (a != null && b != null && a > 0 && b > 0) Math.round(CARD_H * a / b).toDouble() else 622.0
        }
        "file" -> FILE_W
        "group" -> 480.0
        else -> CARD_H
    }

    private fun defaultHeight(n: CanvasNode): Double = if (n.kind == "group") 320.0 else CARD_H

    private fun boxOf(n: CanvasNode, byId: Map<String, CanvasNode>): DoubleArray {
        val p = n.parent?.let { byId[it] }
        return doubleArrayOf(
            n.x + (p?.x ?: 0.0),
            n.y + (p?.y ?: 0.0),
            n.w ?: defaultWidth(n),
            n.h ?: defaultHeight(n),
        )
    }

    private fun applyOps(canvas: CanvasBoard, ops: JSONArray, by: JSONObject?): Pair<CanvasBoard, List<String>> {
        val nodes = canvas.nodes.toMutableList()
        var edges = canvas.edges.toMutableList()
        val added = ArrayList<String>()
        var fresh = 0
        fun byId(): Map<String, CanvasNode> = nodes.associateBy { it.id }
        fun newId(prefix: String): String {
            while (true) {
                val id = prefix + System.currentTimeMillis().toString(36) + (fresh++).toString(36)
                if (nodes.none { it.id == id }) return id
            }
        }
        fun node(id: Any?): CanvasNode = nodes.firstOrNull { it.id == id } ?: throw CanvasOpException("there is no node \"$id\" on the board")
        fun filePath(v: Any?): String {
            val p = projectPath(v) ?: throw CanvasOpException("path is a path in the project, e.g. assets/image/dawn.png")
            if (!File(projectDir, p).isFile) throw CanvasOpException("$p is not in the project")
            return p
        }
        fun wire(from: String, to: String, order: Any?) {
            if (from == to) throw CanvasOpException("a node is not wired into itself")
            if (edges.any { it.from == from && it.to == to }) return
            val next = edges.filter { it.to == to }.maxOfOrNull { (it.order ?: -1) + 1 } ?: 0
            val place = (order as? Number)?.toInt()?.takeIf { it >= 0 } ?: next
            edges.add(CanvasEdge(id = newId("e"), from = from, to = to, order = place))
        }
        for (i in 0 until ops.length()) {
            val step = "step ${i + 1}"
            val op = ops.optJSONObject(i) ?: throw CanvasOpException("$step: a step is an object with an op")
            val opName = op.optString("op")
            when (opName) {
                "add" -> {
                    val kind = op.optString("kind")
                    val id = if (op.has("id") && !op.isNull("id")) op.opt("id") else newId("n")
                    if (!isId(id)) throw CanvasOpException("$step: id is a short name, up to 64 characters")
                    if (nodes.any { it.id == id }) throw CanvasOpException("$step: there is a node $id on the board already")
                    val groupNode = if (op.has("group") && !op.isNull("group")) node(op.opt("group")) else null
                    if (groupNode != null && groupNode.kind != "group") throw CanvasOpException("$step: ${groupNode.id} is not a group")
                    val inputs = (op.optJSONArray("inputs") ?: JSONArray()).let { arr ->
                        (0 until arr.length()).map { node(arr.opt(it)).id }
                    }
                    val around = if (kind == "group") {
                        (op.optJSONArray("around") ?: JSONArray()).let { arr ->
                            (0 until arr.length()).map { node(arr.opt(it)) }
                        }
                    } else emptyList()
                    val ids = byId()
                    val baseNode: CanvasNode = when (kind) {
                        "note" -> CanvasNode(id = id as String, x = 0.0, y = 0.0, kind = "note", text = op.opt("text") as? String ?: "")
                        "file" -> CanvasNode(id = id as String, x = 0.0, y = 0.0, kind = "file", path = filePath(op.opt("path")))
                        "group" -> CanvasNode(
                            id = id as String, x = 0.0, y = 0.0, kind = "group",
                            group = (op.opt("name") as? String ?: "Group").trim().take(NAME_MAX),
                            color = (op.opt("color") as? String)?.takeIf { it in GROUP_COLORS } ?: "gray",
                        )
                        "cut" -> CanvasNode(id = id as String, x = 0.0, y = 0.0, kind = "cut")
                        in MAKE_KINDS -> {
                            val shown = if (op.has("path") && !op.isNull("path")) filePath(op.opt("path")) else null
                            val versions = if (shown != null) listOf(shown) else emptyList()
                            CanvasNode(
                                id = id as String, x = 0.0, y = 0.0, kind = "make", make = kind,
                                prompt = op.opt("prompt") as? String ?: "",
                                via = short(op.opt("via")), model = short(op.opt("model")),
                                preset = short(op.opt("preset")),
                                opts = op.optJSONObject("opts"),
                                versions = versions, path = shown,
                            )
                        }
                        else -> throw CanvasOpException("$step: kind is one of note, file, image, video, sfx, music, tts, cut, group")
                    }
                    val defaultW: Double
                    val defaultH: Double
                    when {
                        kind == "group" -> { defaultW = 480.0; defaultH = 320.0 }
                        kind in MAKE_KINDS || kind == "cut" -> { defaultW = MAKE_W; defaultH = 320.0 }
                        kind == "note" -> { defaultW = 240.0; defaultH = 140.0 }
                        else -> { defaultW = 280.0; defaultH = 160.0 }
                    }
                    var x = (op.opt("x") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    var y = (op.opt("y") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    var w = (op.opt("w") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    var h = (op.opt("h") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    if (around.isNotEmpty()) {
                        val boxes = around.map { boxOf(it, ids) }
                        val x0 = boxes.minOf { it[0] }
                        val y0 = boxes.minOf { it[1] }
                        if (x == null) x = x0 - GROUP_PAD
                        if (y == null) y = y0 - GROUP_PAD - 20
                        if (w == null) w = boxes.maxOf { it[0] + it[2] } - x0 + 2 * GROUP_PAD
                        if (h == null) h = boxes.maxOf { it[1] + it[3] } - y0 + 2 * GROUP_PAD + 20
                    } else if (x == null || y == null) {
                        val fromBoxes = inputs.mapNotNull { ids[it] }.map { boxOf(it, ids) }
                        val allBoxes = nodes.filter { it.parent == null }.map { boxOf(it, ids) }
                        if (fromBoxes.isNotEmpty()) {
                            if (x == null) x = fromBoxes.maxOf { it[0] + it[2] } + GAP
                            if (y == null) y = fromBoxes[0][1]
                        } else if (allBoxes.isNotEmpty()) {
                            if (x == null) x = allBoxes.minOf { it[0] }
                            if (y == null) y = allBoxes.maxOf { it[1] + it[3] } + GAP
                        } else {
                            if (x == null) x = 0.0
                            if (y == null) y = 0.0
                        }
                    }
                    var made = baseNode.copy(
                        x = x ?: 0.0, y = y ?: 0.0,
                        w = w ?: if (kind == "group") defaultW else null,
                        h = h ?: if (kind == "group") defaultH else null,
                        byAgent = by?.optString("agent")?.takeIf { it.isNotBlank() },
                        bySession = by?.optString("session")?.takeIf { it.isNotBlank() },
                    )
                    if (groupNode != null) {
                        made = made.copy(parent = groupNode.id, x = made.x - groupNode.x, y = made.y - groupNode.y)
                    }
                    val kept = parse(JSONObject().put("nodes", JSONArray().put(made.toJson())).put("edges", JSONArray()))
                        .nodes.firstOrNull()?.copy(parent = made.parent)
                        ?: throw CanvasOpException("$step: this node could not be kept")
                    nodes.add(kept)
                    for (n in around) {
                        if (n.kind == "group") throw CanvasOpException("$step: a group is not put in another group")
                        val at = boxOf(n, ids)
                        val idx = nodes.indexOfFirst { it.id == n.id }
                        if (idx >= 0) nodes[idx] = nodes[idx].copy(parent = kept.id, x = at[0] - kept.x, y = at[1] - kept.y)
                    }
                    for (input in inputs) wire(input, kept.id, null)
                    added.add(kept.id)
                }
                "set" -> {
                    val n = node(op.opt("id"))
                    val parent = n.parent?.let { byId()[it] }
                    var cx = (op.opt("x") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    var cy = (op.opt("y") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    if (parent != null) {
                        if (cx != null) cx -= parent.x
                        if (cy != null) cy -= parent.y
                    }
                    var next = n.copy(
                        x = cx ?: n.x, y = cy ?: n.y,
                        w = (op.opt("w") as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: n.w,
                        h = (op.opt("h") as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: n.h,
                    )
                    val allowed = HashSet<String>().apply {
                        addAll(listOf("x", "y", "w", "h"))
                        if (n.kind == "note") add("text")
                        if (n.kind == "make") addAll(listOf("prompt", "via", "model", "preset", "opts", "path"))
                        if (n.kind == "group") addAll(listOf("group", "color", "name"))
                        if (n.kind == "file") add("path")
                    }
                    val keys = op.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k in setOf("op", "id", "kind")) continue
                        if (k !in allowed) throw CanvasOpException("$step: a ${kindOf(n)} node has no $k; it has ${allowed.joinToString(", ")}")
                    }
                    if (n.kind == "file" && op.has("path")) next = next.copy(path = filePath(op.opt("path")))
                    if (n.kind == "note" && op.has("text")) next = next.copy(text = op.opt("text") as? String ?: "")
                    if (n.kind == "group") {
                        val name = (op.opt("name") as? String) ?: (op.opt("group") as? String)
                        if (name != null) next = next.copy(group = name.trim().take(NAME_MAX))
                        val color = op.opt("color") as? String
                        if (color != null) next = next.copy(color = if (color in GROUP_COLORS) color else "gray")
                    }
                    if (n.kind == "make") {
                        if (op.has("prompt")) next = next.copy(prompt = op.opt("prompt") as? String ?: "")
                        if (op.has("via")) next = next.copy(via = short(op.opt("via")))
                        if (op.has("model")) next = next.copy(model = short(op.opt("model")))
                        if (op.has("preset")) next = next.copy(preset = short(op.opt("preset")))
                        if (op.has("path")) {
                            val p = op.opt("path") as? String ?: ""
                            if (p !in n.versions) throw CanvasOpException("$step: path names one of its versions; a new one is added with op version")
                            next = next.copy(path = p)
                        }
                        if (op.has("opts")) {
                            val incoming = op.optJSONObject("opts") ?: throw CanvasOpException("$step: opts is an object")
                            val ik = incoming.keys()
                            while (ik.hasNext()) {
                                val k = ik.next()
                                if (k !in MAKE_OPT_FIELDS) throw CanvasOpException("$step: opts has no $k; opts fields are ${MAKE_OPT_FIELDS.joinToString(", ")}")
                            }
                            val merged = JSONObject()
                            n.opts?.let { old ->
                                val ok = old.keys()
                                while (ok.hasNext()) {
                                    val k = ok.next()
                                    merged.put(k, old.opt(k))
                                }
                            }
                            val mk = incoming.keys()
                            while (mk.hasNext()) {
                                val k = mk.next()
                                val v = incoming.opt(k)
                                if (v == null || v == JSONObject.NULL) merged.remove(k) else merged.put(k, v)
                            }
                            next = next.copy(opts = merged.takeIf { it.length() > 0 })
                        }
                    }
                    val kept = parse(JSONObject().put("nodes", JSONArray().put(next.toJson())).put("edges", JSONArray())).nodes.firstOrNull()
                        ?: throw CanvasOpException("$step: ${n.id} could not be kept so")
                    val idx = nodes.indexOfFirst { it.id == n.id }
                    nodes[idx] = kept.copy(parent = n.parent)
                }
                "remove" -> {
                    val n = node(op.opt("id"))
                    val gone = HashSet<String>()
                    gone.add(n.id)
                    for (m in nodes) if (m.parent == n.id) gone.add(m.id)
                    nodes.removeAll { it.id in gone }
                    edges = edges.filterNot { it.from in gone || it.to in gone }.toMutableList()
                }
                "wire" -> {
                    val from = node(op.opt("from")).id
                    val to = node(op.opt("to")).id
                    wire(from, to, op.opt("order"))
                }
                "unwire" -> {
                    val from = op.opt("from") as? String
                    val to = op.opt("to") as? String
                    val before = edges.size
                    edges = edges.filterNot { it.from == from && it.to == to }.toMutableList()
                    if (edges.size == before) throw CanvasOpException("$step: there is no wire from $from to $to")
                }
                "version" -> {
                    val n = node(op.opt("id"))
                    if (n.kind != "make") throw CanvasOpException("$step: ${n.id} does not make anything; a file goes on the board with op add, kind file")
                    val path = filePath(op.opt("path"))
                    val versions = (n.versions.filter { it != path } + path).takeLast(VERSIONS_MAX)
                    val idx = nodes.indexOfFirst { it.id == n.id }
                    nodes[idx] = n.copy(versions = versions, path = path, made = null)
                }
                else -> throw CanvasOpException("$step: op is one of add, set, remove, wire, unwire, version")
            }
        }
        settle(nodes, added)
        val kept = parse(JSONObject().apply {
            put("nodes", JSONArray().apply { for (n in nodes) put(n.toJson()) })
            put("edges", JSONArray().apply {
                for (e in edges) put(JSONObject().apply {
                    put("id", e.id); put("from", e.from); put("to", e.to); e.order?.let { put("order", it) }
                })
            })
        })
        if (kept.nodes.size < nodes.size) throw CanvasOpException("the board would have more than $MAX_NODES nodes")
        return kept to added
    }

    private fun settle(nodes: MutableList<CanvasNode>, added: List<String>) {
        val later = added.toMutableSet()
        for (id in added) {
            later.remove(id)
            val idx = nodes.indexOfFirst { it.id == id }
            if (idx < 0) continue
            val n = nodes[idx]
            if (n.kind == "group") continue
            val byId = nodes.associateBy { it.id }
            var nx = n.x
            var ny = n.y
            for (tries in 0 until 200) {
                val me = boxOf(n.copy(x = nx, y = ny), byId)
                val hit = nodes.firstOrNull { o ->
                    o.id != n.id && o.id !in later && o.kind != "group" && run {
                        val b = boxOf(o, byId)
                        me[0] < b[0] + b[2] && b[0] < me[0] + me[2] &&
                            me[1] - CARD_HEAD < b[1] + b[3] && b[1] - CARD_HEAD < me[1] + me[3]
                    }
                } ?: break
                val there = boxOf(hit, byId)
                nx += there[0] + there[2] + GAP / 2 - me[0]
            }
            nodes[idx] = n.copy(x = nx, y = ny)
        }
        val byId = nodes.associateBy { it.id }
        for (gi in nodes.indices) {
            val g = nodes[gi]
            if (g.kind != "group") continue
            val kids = nodes.filter { it.parent == g.id }
            if (kids.isEmpty()) continue
            val left = minOf(0.0, kids.minOf { it.x - GROUP_PAD })
            val top = minOf(0.0, kids.minOf { it.y - GROUP_PAD - GROUP_HEAD })
            var gx = g.x
            var gy = g.y
            if (left < 0 || top < 0) {
                gx += left
                gy += top
                for (ki in nodes.indices) {
                    val k = nodes[ki]
                    if (k.parent == g.id) nodes[ki] = k.copy(x = k.x - left, y = k.y - top)
                }
            }
            val newBy = nodes.associateBy { it.id }
            val sizes = kids.map { boxOf(newBy[it.id] ?: it, newBy) }
            val w = maxOf(g.w ?: 480.0, kids.mapIndexed { i, k -> k.x + sizes[i][2] + GROUP_PAD }.maxOrNull() ?: 0.0)
            val h = maxOf(g.h ?: 320.0, kids.mapIndexed { i, k -> k.y + sizes[i][3] + GROUP_PAD }.maxOrNull() ?: 0.0)
            nodes[gi] = g.copy(x = gx, y = gy, w = w, h = h)
        }
        // byId recomputed above only for box sizes; keep reference usage simple
        byId.size
    }
}
