package app.pi.film.doc

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

data class FilmPersonMergeResult(
    val doc: FilmDoc,
    val clash: Boolean,
    val mergedUnits: Int,
    val conflicts: List<String>,
)

/**
 * Three-way merge of an agent's film over the person's edits, ported from
 * `plugins/film/server/person-merge.mjs` + `plugins/film/lib/film-diff.mjs`.
 *
 * Units: a clip present, each clip field, each attribute key, each overrides entry
 * and its properties / style keys, the track a clip shares, track flags, caption tracks,
 * track order, the stage and each `@keyframes` block. For every unit:
 *  - changed by one side only -> that side's value;
 *  - changed by both differently -> the person's (ours) value and the merge is flagged `clash`.
 */
object FilmPersonMerge {

    private const val NONE = "-"

    fun merge3(base: FilmDoc, ours: FilmDoc, theirs: FilmDoc): FilmPersonMergeResult? {
        val baseU = unitsOf(filmValue(base))
        val oursU = unitsOf(filmValue(ours))
        val theirsU = unitsOf(filmValue(theirs))
        val keys = LinkedHashSet<String>().apply {
            addAll(baseU.keys); addAll(oursU.keys); addAll(theirsU.keys)
        }
        val merged = LinkedHashMap<String, String>()
        val conflicts = ArrayList<String>()
        for (k in keys) {
            val bv = baseU[k] ?: NONE
            val ov = oursU[k] ?: NONE
            val tv = theirsU[k] ?: NONE
            val pick = when {
                ov == tv -> ov
                bv == ov -> tv
                bv == tv -> ov
                else -> {
                    conflicts.add(k)
                    ov
                }
            }
            if (pick != NONE) merged[k] = pick
        }
        val doc = rebuild(ours, theirs, merged) ?: return null
        return FilmPersonMergeResult(doc, conflicts.isNotEmpty(), merged.size, conflicts)
    }

    // ── film -> value ─────────────────────────────────────────────────────────────────

    private fun filmValue(doc: FilmDoc): JSONObject {
        val tracks = JSONArray()
        for (t in doc.tracks) {
            val tj = JSONObject()
            val ct = t.captionTrack
            if (ct != null) {
                val cj = JSONObject().put("src", ct.src).put("kind", ct.kind)
                ct.srclang?.let { cj.put("srclang", it) }
                ct.label?.let { cj.put("label", it) }
                if (ct.attrs.isNotEmpty()) {
                    val a = JSONObject()
                    for ((k, v) in ct.attrs) a.put(k, v)
                    cj.put("attrs", a)
                }
                tj.put("captions", cj)
            } else {
                tj.put("clips", JSONArray().apply { for (c in t.clips) put(clipValue(c)) })
            }
            if (t.locked) tj.put("locked", true)
            if (t.hidden) tj.put("hidden", true)
            if (t.muted) tj.put("muted", true)
            tracks.put(tj)
        }
        val out = JSONObject()
            .put("stage", JSONObject().put("w", doc.stage.width).put("h", doc.stage.height))
            .put("tracks", tracks)
        val kf = JSONObject()
        for ((name, body) in extractKeyframes(doc.headCss)) kf.put(name, body)
        out.put("keyframes", kf)
        return out
    }

    private fun clipValue(c: FilmClip): JSONObject {
        val o = JSONObject().put("id", c.id).put("kind", c.kind.name.lowercase()).put("src", c.src)
        if (c.fragment.startSec != null || c.fragment.endSec != null || c.fragment.track != null) {
            val t = JSONArray()
            t.put(c.fragment.startSec ?: JSONObject.NULL)
            t.put(c.fragment.endSec ?: JSONObject.NULL)
            t.put(c.fragment.track ?: JSONObject.NULL)
            o.put("time", t)
        }
        if (c.atSec != 0.0) o.put("at", c.atSec)
        if (c.speed != 1.0) o.put("speed", c.speed)
        if (c.speedCurve.isNotEmpty()) {
            o.put("speedCurve", JSONArray().apply {
                for (p in c.speedCurve) put(JSONArray().put(p.sourceSec).put(p.speed))
            })
        }
        if (c.reverse) o.put("reverse", true)
        if (c.volume != 1.0) o.put("volume", c.volume)
        if (c.muted) o.put("muted", true)
        if (c.disabled) o.put("disabled", true)
        c.size?.let { o.put("size", "${it.width}x${it.height}") }
        c.className?.let { o.put("className", it) }
        c.style?.let { o.put("style", it) }
        if (c.attrs.isNotEmpty()) {
            val a = JSONObject()
            for ((k, v) in c.attrs) a.put(k, v)
            o.put("attrs", a)
        }
        if (c.overrides.isNotEmpty()) {
            o.put("overrides", JSONArray(FilmDocWriter.serializeOverrides(c.overrides)))
        }
        return o
    }

    private fun extractKeyframes(css: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        val re = Regex("@keyframes\\s+([A-Za-z_][\\w-]*)\\s*\\{")
        while (i < css.length) {
            val m = re.find(css, i) ?: break
            val bodyStart = m.range.last + 1
            var depth = 1
            var j = bodyStart
            while (j < css.length && depth > 0) {
                when (css[j]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                j++
            }
            if (depth != 0) break
            out[m.groupValues[1]] = css.substring(bodyStart, j - 1).trim()
            i = j
        }
        return out
    }

    // ── units ─────────────────────────────────────────────────────────────────────────

    private fun canon(v: Any?): String = when (v) {
        null, JSONObject.NULL -> NONE
        is JSONObject -> {
            val keys = v.keys().asSequence().toList().sorted()
            "{" + keys.joinToString(",") { JSONObject.quote(it) + ":" + canon(v.opt(it)) } + "}"
        }
        is JSONArray -> "[" + (0 until v.length()).joinToString(",") { canon(v.opt(it)) } + "]"
        is Number -> {
            val d = v.toDouble()
            if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()
        }
        is Boolean -> v.toString()
        is String -> JSONObject.quote(v)
        else -> JSONObject.quote(v.toString())
    }

    private fun decode(s: String?): Any? {
        if (s == null || s == NONE) return null
        return runCatching { JSONTokener(s).nextValue() }.getOrNull()
    }

    private fun entryName(e: JSONObject): String {
        if (!e.has("at") || e.isNull("at")) return ""
        return canon(JSONArray().put(e.opt("at")).put(e.opt("n") ?: JSONObject.NULL))
    }

    private fun unitsOf(film: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        film.opt("stage")?.let { out["stage"] = canon(it) }
        val order = JSONArray()
        val tracks = film.optJSONArray("tracks") ?: JSONArray()
        for (ti in 0 until tracks.length()) {
            val track = tracks.optJSONObject(ti) ?: continue
            val caps = track.optJSONObject("captions")
            if (caps != null) {
                val src = caps.optString("src")
                val unit = JSONObject(caps.toString())
                for (f in listOf("locked", "hidden", "muted")) if (track.optBoolean(f, false)) unit.put(f, true)
                out["captions\u0000$src"] = canon(unit)
                order.put(JSONArray())
                continue
            }
            val clips = track.optJSONArray("clips") ?: JSONArray()
            val ids = ArrayList<String>()
            for (ci in 0 until clips.length()) clips.optJSONObject(ci)?.optString("id")?.takeIf { it.isNotEmpty() }?.let { ids.add(it) }
            order.put(JSONArray(ids.sorted()))
            for (ci in 0 until clips.length()) {
                val clip = clips.optJSONObject(ci) ?: continue
                val id = clip.optString("id")
                out["clip\u0000$id"] = canon(true)
                out["track\u0000$id"] = canon(JSONArray(ids.filter { it != id }.sorted()))
                for (f in listOf("locked", "hidden", "muted")) if (track.optBoolean(f, false)) out["flag\u0000$id\u0000$f"] = canon(true)
                clipUnits(id, clip, out)
            }
        }
        out["order"] = canon(order)
        val kf = film.optJSONObject("keyframes")
        if (kf != null) {
            val k = kf.keys()
            while (k.hasNext()) {
                val name = k.next()
                out["keyframes\u0000$name"] = canon(kf.optString(name))
            }
        }
        return out
    }

    private fun clipUnits(id: String, clip: JSONObject, out: MutableMap<String, String>) {
        val keys = clip.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "id") continue
            val v = clip.opt(key)
            when {
                key == "attrs" && v is JSONObject -> {
                    val ak = v.keys()
                    while (ak.hasNext()) {
                        val k = ak.next()
                        out["attrs\u0000$id\u0000$k"] = canon(v.opt(k))
                    }
                }
                key == "overrides" && v is JSONArray -> {
                    for (i in 0 until v.length()) {
                        val e = v.optJSONObject(i) ?: continue
                        val name = entryName(e)
                        out["entry\u0000$id\u0000$name"] = canon(true)
                        val ek = e.keys()
                        while (ek.hasNext()) {
                            val p = ek.next()
                            val x = e.opt(p)
                            if (p == "style" && x is JSONObject) {
                                val sk = x.keys()
                                while (sk.hasNext()) {
                                    val k = sk.next()
                                    out["style\u0000$id\u0000$name\u0000$k"] = canon(x.opt(k))
                                }
                            } else {
                                out["prop\u0000$id\u0000$name\u0000$p"] = canon(x)
                            }
                        }
                    }
                }
                else -> out["field\u0000$id\u0000$key"] = canon(v)
            }
        }
    }

    // ── merged units -> FilmDoc ───────────────────────────────────────────────────────

    private fun rebuild(ours: FilmDoc, theirs: FilmDoc, merged: Map<String, String>): FilmDoc? {
        // clip values from merged units
        val clipIds = LinkedHashSet<String>()
        for (k in merged.keys) {
            if (k.startsWith("clip\u0000")) clipIds.add(k.substringAfter('\u0000'))
        }
        val clipsById = LinkedHashMap<String, FilmClip>()
        for (id in clipIds) {
            val baseObj = clipJsonOf(ours, id) ?: clipJsonOf(theirs, id)
            if (baseObj == null) continue
            val obj = JSONObject().put("id", id)
            val fieldPrefix = "field\u0000$id\u0000"
            for ((k, v) in merged) {
                if (!k.startsWith(fieldPrefix)) continue
                val name = k.substring(fieldPrefix.length)
                val decoded = decode(v)
                if (decoded == null || decoded == JSONObject.NULL) obj.remove(name) else obj.put(name, decoded)
            }
            // attrs
            val attrs = JSONObject()
            val attrPrefix = "attrs\u0000$id\u0000"
            for ((k, v) in merged) {
                if (!k.startsWith(attrPrefix)) continue
                val key = k.substring(attrPrefix.length)
                val decoded = decode(v)
                if (decoded != null && decoded != JSONObject.NULL) attrs.put(key, decoded)
            }
            if (attrs.length() > 0) obj.put("attrs", attrs)
            // overrides
            val entryNames = LinkedHashSet<String>()
            val entryPrefix = "entry\u0000$id\u0000"
            for (k in merged.keys) if (k.startsWith(entryPrefix)) entryNames.add(k.substring(entryPrefix.length))
            // keep ours order first, then new entries sorted
            val orderedNames = ArrayList<String>()
            val oursClip = ours.findClip(id)?.second
            if (oursClip != null) {
                val oursArr = JSONArray(FilmDocWriter.serializeOverrides(oursClip.overrides))
                for (i in 0 until oursArr.length()) {
                    val n = entryName(oursArr.optJSONObject(i) ?: continue)
                    if (n in entryNames && n !in orderedNames) orderedNames.add(n)
                }
            }
            for (n in entryNames.sorted()) if (n !in orderedNames) orderedNames.add(n)
            if (orderedNames.isNotEmpty()) {
                val arr = JSONArray()
                for (name in orderedNames) {
                    val e = JSONObject()
                    if (name.isNotEmpty()) {
                        val decodedName = decode(name) as? JSONArray
                        if (decodedName != null) {
                            if (!decodedName.isNull(0)) e.put("at", decodedName.opt(0))
                            if (decodedName.length() > 1 && !decodedName.isNull(1)) e.put("n", decodedName.opt(1))
                        }
                    }
                    val propPrefix = "prop\u0000$id\u0000$name\u0000"
                    val stylePrefix = "style\u0000$id\u0000$name\u0000"
                    val styleObj = JSONObject()
                    for ((k, v) in merged) {
                        if (k.startsWith(propPrefix)) {
                            val p = k.substring(propPrefix.length)
                            val decoded = decode(v)
                            if (decoded != null && decoded != JSONObject.NULL) e.put(p, decoded)
                        } else if (k.startsWith(stylePrefix)) {
                            val sk = k.substring(stylePrefix.length)
                            val decoded = decode(v)
                            if (decoded != null && decoded != JSONObject.NULL) styleObj.put(sk, decoded)
                        }
                    }
                    if (styleObj.length() > 0) e.put("style", styleObj)
                    arr.put(e)
                }
                obj.put("overrides", arr)
            }
            val clip = clipFromJson(obj) ?: continue
            clipsById[id] = clip
        }

        // track membership from `track\0id` units
        val parent = HashMap<String, String>()
        fun find(x: String): String {
            var r = x
            while (parent[r] != null && parent[r] != r) r = parent[r]!!
            var c = x
            while (parent[c] != null && parent[c] != c) {
                val n = parent[c]!!
                parent[c] = r
                c = n
            }
            return r
        }
        fun union(a: String, b: String) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        for (id in clipsById.keys) parent[id] = id
        for (id in clipsById.keys) {
            val arr = decode(merged["track\u0000$id"]) as? JSONArray ?: continue
            for (i in 0 until arr.length()) {
                val other = arr.optString(i)
                if (other in clipsById) union(id, other)
            }
        }
        val components = LinkedHashMap<String, MutableList<String>>()
        for (id in clipsById.keys) {
            components.getOrPut(find(id)) { ArrayList() }.add(id)
        }
        // order groups by merged `order` unit
        val groups = ArrayList<MutableList<String>>()
        val usedComponents = HashSet<String>()
        val orderArr = decode(merged["order"]) as? JSONArray
        if (orderArr != null) {
            for (i in 0 until orderArr.length()) {
                val list = orderArr.optJSONArray(i) ?: continue
                val ids = (0 until list.length()).mapNotNull { list.optString(it).takeIf { x -> x in clipsById } }
                if (ids.isEmpty()) continue
                val root = find(ids[0])
                if (!usedComponents.add(root)) continue
                val comp = components[root] ?: continue
                val ordered = ArrayList<String>()
                for (x in ids) if (x in comp) ordered.add(x)
                for (x in comp) if (x !in ordered) ordered.add(x)
                groups.add(ordered)
            }
        }
        for ((root, comp) in components) {
            if (usedComponents.add(root)) groups.add(comp)
        }
        // build tracks
        val oursTracks = ours.tracks
        val tracks = ArrayList<FilmTrack>()
        for (ids in groups) {
            val clips = ids.mapNotNull { clipsById[it] }.sortedWith(compareBy<FilmClip> { it.atSec }.thenBy { it.id })
            if (clips.isEmpty()) continue
            val firstId = ids.first()
            val srcTrack = oursTracks.firstOrNull { t -> t.clips.any { it.id == firstId } }
            val flags = HashMap<String, Boolean>()
            for (f in listOf("locked", "hidden", "muted")) {
                val anyTrue = ids.any { merged["flag\u0000$it\u0000$f"] != null }
                flags[f] = anyTrue
            }
            tracks.add(
                FilmTrack(
                    index = tracks.size,
                    id = srcTrack?.id,
                    hidden = flags["hidden"] == true,
                    muted = flags["muted"] == true,
                    locked = flags["locked"] == true,
                    clips = clips,
                    attrs = srcTrack?.attrs ?: emptyMap(),
                ),
            )
        }
        // caption tracks from merged captions units
        for ((k, v) in merged) {
            if (!k.startsWith("captions\u0000")) continue
            val src = k.substring("captions\u0000".length)
            val unit = decode(v) as? JSONObject ?: continue
            val ct = FilmCaptionTrack(
                src = unit.optString("src", src),
                kind = unit.optString("kind", "captions"),
                srclang = unit.optString("srclang", "").takeIf { it.isNotBlank() },
                label = unit.optString("label", "").takeIf { it.isNotBlank() },
                attrs = unit.optJSONObject("attrs")?.let { a ->
                    val m = LinkedHashMap<String, String>()
                    val keys = a.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        m[key] = a.optString(key)
                    }
                    m
                } ?: emptyMap(),
            )
            tracks.add(
                FilmTrack(
                    index = tracks.size,
                    hidden = unit.optBoolean("hidden", false),
                    muted = unit.optBoolean("muted", false),
                    locked = unit.optBoolean("locked", false),
                    captionTrack = ct,
                ),
            )
        }
        // stage
        var stage = ours.stage
        (decode(merged["stage"]) as? JSONObject)?.let { s ->
            val w = s.optInt("w", ours.stage.width)
            val h = s.optInt("h", ours.stage.height)
            if (w > 0 && h > 0) stage = FilmStage(w, h)
        }
        // keyframes -> headCss
        var headCss = ours.headCss
        for ((k, v) in merged) {
            if (!k.startsWith("keyframes\u0000")) continue
            val name = k.substring("keyframes\u0000".length)
            val body = (decode(v) as? String) ?: continue
            headCss = upsertKeyframes(headCss, name, body)
        }
        val mergedDoc = ours.copy(stage = stage, tracks = tracks, headCss = headCss, rawHtml = "")
        val html = FilmDocWriter.rewriteAll(mergedDoc)
        val reparsed = FilmDocParser.parse(html)
        if (reparsed.hasErrors) return null
        return reparsed
    }

    private fun upsertKeyframes(css: String, name: String, body: String): String {
        val re = Regex("@keyframes\\s+${Regex.escape(name)}\\s*\\{[^{}]*(?:\\{[^{}]*\\}[^{}]*)*\\}")
        val block = "@keyframes $name { $body }"
        return if (re.containsMatchIn(css)) re.replaceFirst(css, block) else (css.trimEnd() + "\n" + block).trim()
    }

    private fun clipJsonOf(doc: FilmDoc, id: String): JSONObject? =
        doc.allClips().firstOrNull { it.id == id }?.let { clipValue(it) }

    private fun clipFromJson(obj: JSONObject): FilmClip? {
        val id = obj.optString("id", "")
        if (id.isEmpty()) return null
        val kind = when (obj.optString("kind", "video")) {
            "page" -> FilmClipKind.PAGE
            "still" -> FilmClipKind.STILL
            "sound" -> FilmClipKind.SOUND
            else -> FilmClipKind.VIDEO
        }
        val frag = obj.optJSONArray("time")?.let { t ->
            MediaFragment(
                startSec = if (t.length() > 0 && !t.isNull(0)) t.optDouble(0) else null,
                endSec = if (t.length() > 1 && !t.isNull(1)) t.optDouble(1) else null,
                track = if (t.length() > 2 && !t.isNull(2)) t.optInt(2) else null,
            )
        } ?: MediaFragment()
        val curve = obj.optJSONArray("speedCurve")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONArray(i) ?: return@mapNotNull null
                if (p.length() < 2) null else SpeedPoint(p.optDouble(0), p.optDouble(1))
            }
        } ?: emptyList()
        val size = obj.optString("size", "").takeIf { it.contains('x') || it.contains('X') }?.let { s ->
            val parts = s.lowercase().split('x')
            val w = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val h = parts.getOrNull(1)?.toIntOrNull() ?: 0
            if (w > 0 && h > 0) FilmSize(w, h) else null
        }
        val attrs = obj.optJSONObject("attrs")?.let { a ->
            val m = LinkedHashMap<String, String>()
            val keys = a.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                m[k] = a.optString(k)
            }
            m
        } ?: emptyMap()
        val overrides = obj.optJSONArray("overrides")?.let { arr ->
            FilmDocParser.parseOverrides(arr.toString())
        } ?: emptyList()
        return FilmClip(
            id = id,
            kind = kind,
            src = obj.optString("src", ""),
            fragment = frag,
            atSec = obj.optDouble("at", 0.0),
            speed = obj.optDouble("speed", 1.0),
            speedCurve = curve,
            reverse = obj.optBoolean("reverse", false),
            volume = obj.optDouble("volume", 1.0),
            muted = obj.optBoolean("muted", false),
            disabled = obj.optBoolean("disabled", false),
            size = size,
            className = obj.optString("className", "").takeIf { it.isNotEmpty() },
            style = obj.optString("style", "").takeIf { it.isNotEmpty() },
            overrides = overrides,
            attrs = attrs,
        )
    }
}
