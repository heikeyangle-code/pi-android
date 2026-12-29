package app.pi.film.bridge

import android.content.Context
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.studio.PiStudioEngine
import app.pi.film.audio.FilmAudioPlan
import app.pi.film.audio.FilmCaptions
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDiff
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmDocParser
import app.pi.film.doc.FilmDocWriter
import app.pi.film.doc.FilmHistoryStore
import app.pi.film.doc.FilmHumanLock
import app.pi.film.doc.FilmMarker
import app.pi.film.doc.FilmOp
import app.pi.film.doc.FilmOpActor
import app.pi.film.doc.FilmOpEngine
import app.pi.film.doc.FilmOverride
import app.pi.film.doc.FilmProtocol
import app.pi.film.doc.FilmSidecarStore
import app.pi.film.doc.MediaFragment
import app.pi.film.export.FilmExporters
import app.pi.film.render.FilmCompiler
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Localhost bridge handlers for `/app/film/` endpoints, backing:
 * - Built-in Pi `film` tool
 * - Dual-system `pimedia film` CLI (PRoot Ubuntu + Termux/TAWCROOT)
 * - Compose Director Console quick actions
 */
object FilmBridgeHandlers {

    private val lock: Any get() = app.pi.film.doc.FilmFileLock.lock

    fun init(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params, createIfMissing = true)
        val width = params.optInt("width", FilmProtocol.DEFAULT_STAGE_WIDTH).coerceIn(128, 7680)
        val height = params.optInt("height", FilmProtocol.DEFAULT_STAGE_HEIGHT).coerceIn(128, 7680)
        val filmFile = File(dir, FilmProtocol.FILM_FILE)
        val created = !filmFile.isFile || params.optBoolean("overwrite", false)
        if (created) {
            val html = FilmDocWriter.createEmpty(width, height)
            filmFile.writeText(html, Charsets.UTF_8)
            File(dir, "assets").mkdirs()
            File(dir, "scenes").mkdirs()
            File(dir, FilmProtocol.STATE_DIR).mkdirs()
            FilmHistoryStore(dir).record(html, actor = "user", label = "Initial film.html")
        }
        val doc = FilmDocParser.parse(filmFile.readText(Charsets.UTF_8))
        runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
        return JSONObject()
            .put("ok", true)
            .put("created", created)
            .put("projectDir", dir.absolutePath)
            .put("filmPath", filmFile.absolutePath)
            .put("rev", doc.contentRev())
            .put("stage", JSONObject().put("width", doc.stage.width).put("height", doc.stage.height))
    }

    fun inspect(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val markers = FilmSidecarStore.loadMarkers(dir)
        val ai = FilmSidecarStore.loadAiState(dir)
        val fps = params.optInt("fps", 30).coerceIn(1, 120)
        val durations = probeMediaDurations(dir, doc)
        val plan = FilmCompiler.compile(doc, fps = fps, mediaDurationsSec = durations)
        val tracksArr = JSONArray()
        for (t in doc.tracks) {
            val clipsArr = JSONArray()
            for (c in t.clips) {
                clipsArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("kind", c.kind.name.lowercase())
                    put("src", c.src)
                    put("at", c.atSec)
                    c.fragment.startSec?.let { put("in", it) }
                    c.fragment.endSec?.let { put("out", it) }
                    put("speed", c.speed)
                    put("volume", c.volume)
                    put("muted", c.muted)
                    put("disabled", c.disabled)
                    put("reverse", c.reverse)
                    c.soundRole?.let { put("soundRole", it) }
                    put("overridesCount", c.overrides.size)
                })
            }
            tracksArr.put(JSONObject().apply {
                put("index", t.index)
                t.id?.let { put("id", it) }
                put("hidden", t.hidden)
                put("muted", t.muted)
                put("locked", t.locked)
                t.captionTrack?.let { put("captionSrc", it.src) }
                put("clips", clipsArr)
            })
        }
        val issuesArr = JSONArray()
        for (iss in doc.issues) {
            issuesArr.put(JSONObject().apply {
                put("severity", iss.severity.name.lowercase())
                put("code", iss.code)
                put("message", iss.message)
                iss.line?.let { put("line", it) }
            })
        }
        runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
        return JSONObject()
            .put("ok", true)
            .put("projectDir", dir.absolutePath)
            .put("rev", doc.contentRev())
            .put("stage", JSONObject().put("width", doc.stage.width).put("height", doc.stage.height))
            .put("durationSec", plan.totalDurationSec)
            .put("requiredWebViewLayers", plan.requiredWebViewLayers)
            .put("tracks", tracksArr)
            .put("lockedTrackIndices", JSONArray(doc.lockedTrackIndices().toList()))
            .put("lockedClipIds", JSONArray(doc.lockedClipIds().toList()))
            .put("humanLocksCount", ai.humanLocks.size)
            .put("markersCount", markers.size)
            .put("captionFiles", JSONArray(plan.captionFiles))
            .put("warnings", JSONArray(plan.warnings))
            .put("issues", issuesArr)
            .apply {
                if (params.optBoolean("includeHtml", false)) {
                    put("html", doc.rawHtml)
                }
            }
    }

    fun apply(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val filmFile = File(dir, FilmProtocol.FILM_FILE)
        val doc = loadFilmDoc(dir)
        val markers = FilmSidecarStore.loadMarkers(dir)
        val ai = FilmSidecarStore.loadAiState(dir)
        val opsJson = params.optJSONArray("ops")
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 ops 数组。"))
        val ops = parseOps(opsJson)
        val actor = if (params.optString("actor", "agent").equals("user", ignoreCase = true)) {
            FilmOpActor.USER
        } else FilmOpActor.AGENT
        val baseRev = params.optString("baseRev", "").ifBlank { null }
        val dryRun = params.optBoolean("dryRun", false)
        val label = params.optString("label", if (actor == FilmOpActor.USER) "User edit" else "Agent edit")

        val res = FilmOpEngine.applyBatch(
            doc = doc,
            ops = ops,
            actor = actor,
            expectedBaseRev = baseRev,
            markers = markers,
            aiState = ai,
        )
        if (!res.ok) {
            // Upstream person-merge: when the person edited film.html since the agent read it, merge
            // the agent's ops (applied on the base snapshot) over the person's changes unit by unit
            // instead of refusing outright. Person's value wins on a clash.
            if (res.error?.code == "REV_CONFLICT" && !baseRev.isNullOrBlank()) {
                val store = FilmHistoryStore(dir)
                val snap = store.list().firstOrNull { e ->
                    e.rev == baseRev || e.rev.startsWith(baseRev) || baseRev.startsWith(e.rev)
                }
                val baseHtml = snap?.let { store.readSnapshotHtml(it.id) }
                val baseDoc = baseHtml?.let { runCatching { FilmDocParser.parse(it) }.getOrNull() }
                if (baseDoc != null) {
                    val theirsRes = FilmOpEngine.applyBatch(
                        doc = baseDoc,
                        ops = ops,
                        actor = actor,
                        markers = markers,
                        aiState = ai,
                    )
                    if (theirsRes.ok) {
                        val merge = runCatching { app.pi.film.doc.FilmPersonMerge.merge3(baseDoc, doc, theirsRes.doc) }.getOrNull()
                        if (merge != null) {
                            val mergedDoc = merge.doc
                            val diff = FilmDiff.diff(doc, mergedDoc)
                            val affected = LinkedHashSet<String>()
                            affected.addAll(diff.affectedClipIds)
                            affected.addAll(theirsRes.affectedClipIds)
                            val warnings = ArrayList<String>()
                            warnings.addAll(theirsRes.warnings)
                            if (merge.clash) {
                                warnings.add("merge clash: person's value kept for ${merge.conflicts.take(12).joinToString(", ")}")
                            }
                            if (!dryRun) {
                                val history = FilmHistoryStore(dir)
                                history.record(
                                    filmHtml = doc.rawHtml,
                                    actor = actor.name.lowercase(),
                                    label = "Before: $label (merged over person edits)",
                                    affectedClipIds = affected.toList(),
                                    summary = diff.changes.joinToString("; ") { it.summary }.take(240),
                                    markersJson = FilmSidecarStore.encodeMarkers(markers),
                                    aiJson = FilmSidecarStore.encodeAiState(ai),
                                )
                                writeAtomic(filmFile, mergedDoc.rawHtml)
                                FilmSidecarStore.saveMarkers(dir, theirsRes.markers)
                                FilmSidecarStore.saveAiState(dir, theirsRes.aiState)
                                runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
                            }
                            return JSONObject()
                                .put("ok", true)
                                .put("merged", true)
                                .put("clash", merge.clash)
                                .put("conflicts", JSONArray(merge.conflicts))
                                .put("dryRun", dryRun)
                                .put("rev", mergedDoc.contentRev())
                                .put("affectedClipIds", JSONArray(affected.toList()))
                                .put("changes", JSONArray(diff.changes.map { it.summary }))
                                .put("warnings", JSONArray(warnings))
                        }
                    }
                }
            }
            return JSONObject()
                .put("ok", false)
                .put("rev", res.rev)
                .put("error", JSONObject().apply {
                    put("code", res.error?.code ?: "APPLY_FAILED")
                    put("message", res.error?.message ?: "Apply failed")
                    put("op", res.error?.opName ?: "")
                    res.error?.clipId?.let { put("clipId", it) }
                })
        }

        val diff = FilmDiff.diff(doc, res.doc)
        if (!dryRun) {
            val history = FilmHistoryStore(dir)
            // Snapshot before mutation for one-click whole-turn undo (including sidecars).
            history.record(
                filmHtml = doc.rawHtml,
                actor = actor.name.lowercase(),
                label = "Before: $label",
                affectedClipIds = res.affectedClipIds,
                summary = diff.changes.joinToString("; ") { it.summary }.take(240),
                markersJson = FilmSidecarStore.encodeMarkers(markers),
                aiJson = FilmSidecarStore.encodeAiState(ai),
            )
            writeAtomic(filmFile, res.doc.rawHtml)
            FilmSidecarStore.saveMarkers(dir, res.markers)
            FilmSidecarStore.saveAiState(dir, res.aiState)
            runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
        }
        return JSONObject()
            .put("ok", true)
            .put("dryRun", dryRun)
            .put("rev", res.rev)
            .put("affectedClipIds", JSONArray(res.affectedClipIds))
            .put("changes", JSONArray(diff.changes.map { it.summary }))
            .put("warnings", JSONArray(res.warnings))
    }

    fun history(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val store = FilmHistoryStore(dir)
        val sub = params.optString("subAction", params.optString("mode", "list")).lowercase()
        return when (sub) {
            "restore" -> {
                val entryId = params.optString("entryId", "").ifBlank {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 entryId。"))
                }
                val restored = store.restore(entryId)
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "未找到历史快照：$entryId"))
                runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
                JSONObject()
                    .put("ok", true)
                    .put("restoredEntryId", entryId)
                    .put("rev", restored.contentRev())
            }
            else -> {
                val arr = JSONArray()
                for (e in store.list()) {
                    arr.put(JSONObject().apply {
                        put("id", e.id)
                        put("rev", e.rev)
                        put("timestampMs", e.timestampMs)
                        put("actor", e.actor)
                        put("label", e.label)
                        put("summary", e.summary)
                        put("affectedClipIds", JSONArray(e.affectedClipIds))
                    })
                }
                JSONObject().put("ok", true).put("entries", arr)
            }
        }
    }

    fun markers(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val sub = params.optString("subAction", "list").lowercase()
        val existing = FilmSidecarStore.loadMarkers(dir).toMutableList()
        return when (sub) {
            "add", "set" -> {
                val id = params.optString("id", "").ifBlank { "m_${UUID.randomUUID().toString().take(8)}" }
                val t = params.optDouble("t", 0.0).coerceAtLeast(0.0)
                val marker = FilmMarker(
                    id = id,
                    t = t,
                    clip = params.optString("clip", "").ifBlank { null },
                    name = params.optString("name", "").ifBlank { null },
                    color = normalizeMarkerColor(params.optString("color", "orange")),
                )
                val next = (existing.filterNot { it.id == id } + marker).sortedBy { it.t }
                FilmSidecarStore.saveMarkers(dir, next)
                JSONObject().put("ok", true).put("id", id).put("count", next.size)
            }
            "remove", "delete" -> {
                val id = params.optString("id", "")
                val next = existing.filterNot { it.id == id }
                FilmSidecarStore.saveMarkers(dir, next)
                JSONObject().put("ok", true).put("removed", existing.size - next.size).put("count", next.size)
            }
            else -> {
                val arr = JSONArray()
                for (m in existing) {
                    arr.put(JSONObject().apply {
                        put("id", m.id)
                        put("t", m.t)
                        m.clip?.let { put("clip", it) }
                        m.name?.let { put("name", it) }
                        put("color", m.color)
                    })
                }
                JSONObject().put("ok", true).put("markers", arr)
            }
        }
    }

    fun look(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val durations = probeMediaDurations(dir, doc)
        val fps = params.optInt("fps", 30).coerceIn(1, 120)
        val plan = FilmCompiler.compile(doc, fps = fps, mediaDurationsSec = durations)
        val totalDur = plan.totalDurationSec.coerceAtLeast(0.5)
        val times = ArrayList<Double>()
        val timesArr = params.optJSONArray("timesSec")
        if (timesArr != null) {
            for (i in 0 until timesArr.length()) {
                val v = timesArr.optDouble(i, Double.NaN)
                if (v.isFinite()) times.add(v.coerceIn(0.0, totalDur))
            }
        } else if (params.has("t")) {
            times.add(params.optDouble("t", 0.0).coerceIn(0.0, totalDur))
        }
        if (times.isEmpty()) {
            // Contact sheet of the whole film: 12 evenly spaced moments.
            val n = params.optInt("count", 12).coerceIn(1, 24)
            for (i in 0 until n) times.add(if (n == 1) 0.0 else totalDur * (i + 0.5) / n)
        }
        val maxW = params.optInt("width", plan.width).coerceIn(128, 1920)
        val frameW = maxW
        val frameH = ((maxW.toDouble() * plan.height / plan.width.coerceAtLeast(1)).roundToInt()).coerceIn(64, 1920)
        val outDir = File(dir, "looks").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val framesArr = JSONArray()
        val rendered = ArrayList<Pair<Double, android.graphics.Bitmap>>()
        for ((idx, t) in times.withIndex()) {
            val bmp = runCatching {
                app.pi.film.render.FilmStillCompositor.renderFrame(
                    context = context,
                    plan = plan,
                    projectDir = dir,
                    timeSec = t,
                    outWidth = frameW,
                    outHeight = frameH,
                )
            }.getOrNull() ?: continue
            val f = File(outDir, "look_${stamp}_${idx}.png")
            runCatching {
                java.io.FileOutputStream(f).use { out ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            framesArr.put(JSONObject().apply {
                put("t", t)
                put("path", MediaPathResolver.toGuestPath(context, f))
                put("hostPath", f.absolutePath)
            })
            rendered.add(t to bmp)
        }
        var sheetFile: File? = null
        if (rendered.size > 1) {
            val cols = 3
            val rows = (rendered.size + cols - 1) / cols
            val tileW = 480
            val tileH = ((tileW.toDouble() * frameH / frameW.coerceAtLeast(1)).roundToInt()).coerceAtLeast(64)
            val labelH = 26
            val sheet = android.graphics.Bitmap.createBitmap(tileW * cols, (tileH + labelH) * rows, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(sheet)
            canvas.drawColor(android.graphics.Color.rgb(10, 11, 14))
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = 18f
                isFakeBoldText = true
            }
            for ((idx, pair) in rendered.withIndex()) {
                val col = idx % cols
                val row = idx / cols
                val left = col * tileW
                val top = row * (tileH + labelH)
                val scaled = android.graphics.Bitmap.createScaledBitmap(pair.second, tileW, tileH, true)
                canvas.drawBitmap(scaled, left.toFloat(), (top + labelH).toFloat(), null)
                canvas.drawText(app.pi.film.audio.FilmCaptions.formatTimecode(pair.first), left + 8f, top + 20f, paint)
                if (scaled !== pair.second) scaled.recycle()
                pair.second.recycle()
            }
            sheetFile = File(outDir, "look_sheet_${stamp}.png")
            runCatching {
                java.io.FileOutputStream(sheetFile).use { out ->
                    sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            sheet.recycle()
        } else {
            rendered.forEach { runCatching { it.second.recycle() } }
        }
        val issuesArr = JSONArray()
        for (iss in doc.issues) {
            issuesArr.put(JSONObject().apply {
                put("severity", iss.severity.name.lowercase())
                put("code", iss.code)
                put("message", iss.message)
                iss.line?.let { put("line", it) }
            })
        }
        return JSONObject()
            .put("ok", true)
            .put("projectDir", dir.absolutePath)
            .put("rev", doc.contentRev())
            .put("durationSec", totalDur)
            .put("stage", JSONObject().put("width", plan.width).put("height", plan.height))
            .put("executionTier", plan.tier.id)
            .put("frames", framesArr)
            .apply {
                sheetFile?.let { put("sheet", MediaPathResolver.toGuestPath(context, it)) }
            }
            .put("warnings", JSONArray(plan.warnings))
            .put("issues", issuesArr)
    }

    fun probe(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val fps = params.optInt("fps", 30).coerceIn(1, 120)
        val durations = probeMediaDurations(dir, doc)
        val plan = FilmCompiler.compile(doc, fps = fps, mediaDurationsSec = durations)
        val clipsArr = JSONArray()
        val seen = HashSet<String>()
        val withAudio = params.optBoolean("audio", true)
        for (clip in doc.allClips()) {
            val key = "${clip.src}|${clip.fragment.startSec}|${clip.fragment.endSec}"
            if (!seen.add(key)) continue
            val file = if (clip.src.startsWith("/")) File(clip.src) else File(dir, clip.src)
            val obj = JSONObject().apply {
                put("id", clip.id)
                put("kind", clip.kind.name.lowercase())
                put("src", clip.src)
                put("exists", file.isFile)
                put("durationSec", durations[clip.src] ?: JSONObject.NULL)
                clip.fragment.startSec?.let { put("inSec", it) }
                clip.fragment.endSec?.let { put("outSec", it) }
                put("speed", clip.speed)
                put("reverse", clip.reverse)
                put("volume", clip.volume)
                put("muted", clip.muted)
                put("disabled", clip.disabled)
                put("overridesCount", clip.overrides.size)
                put("locked", clip.overrides.any { it.isClipLevel && it.lock == true })
                clip.soundRole?.let { put("soundRole", it) }
            }
            if (file.isFile && clip.kind != app.pi.film.doc.FilmClipKind.PAGE) {
                val mmr = android.media.MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.let { obj.put("width", it) }
                    mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.let { obj.put("height", it) }
                    val hasAudio = !mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO).isNullOrBlank()
                    obj.put("hasAudio", hasAudio)
                    val hasVideo = !mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO).isNullOrBlank()
                    obj.put("hasVideo", hasVideo)
                } catch (_: Exception) {
                } finally {
                    runCatching { mmr.release() }
                }
            }
            if (withAudio && file.isFile && clip.kind != app.pi.film.doc.FilmClipKind.PAGE && clip.kind != app.pi.film.doc.FilmClipKind.STILL) {
                runCatching {
                    val startMs = ((clip.fragment.startSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                    val endMs = clip.fragment.endSec?.let { (it * 1000.0).toLong() } ?: -1L
                    val rep = app.pi.bridge.media.MediaAnalyzerEngine.analyzeAudio(
                        context = context,
                        source = file.absolutePath,
                        startMs = startMs,
                        endMs = endMs,
                        computeBeats = false,
                    )
                    obj.put("loudness", JSONObject().apply {
                        put("integratedLufs", rep.integratedLufs)
                        put("truePeakDbtp", rep.truePeakDbtp)
                        put("loudnessRangeLu", rep.loudnessRangeLu)
                        put("durationMs", rep.durationMs)
                        put("speechRanges", JSONArray().apply {
                            for (r in rep.speechRanges.take(64)) {
                                put(JSONArray().put(r.startMs).put(r.endMs))
                            }
                        })
                        put("silenceRanges", JSONArray().apply {
                            for (r in rep.silenceRanges.take(64)) {
                                put(JSONArray().put(r.startMs).put(r.endMs))
                            }
                        })
                    })
                }
            }
            clipsArr.put(obj)
        }
        return JSONObject()
            .put("ok", true)
            .put("projectDir", dir.absolutePath)
            .put("rev", doc.contentRev())
            .put("stage", JSONObject().put("width", plan.width).put("height", plan.height))
            .put("fps", fps)
            .put("durationSec", plan.totalDurationSec)
            .put("executionTier", plan.tier.id)
            .put("requiredWebViewLayers", plan.requiredWebViewLayers)
            .put("clips", clipsArr)
            .put("warnings", JSONArray(plan.warnings))
    }

    fun diff(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val current = loadFilmDoc(dir)
        val baseDoc: FilmDoc = when {
            params.has("entryId") -> {
                val entryId = params.optString("entryId", "")
                val html = FilmHistoryStore(dir).readSnapshotHtml(entryId)
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "未找到历史快照：$entryId"))
                FilmDocParser.parse(html)
            }
            params.optString("baseHtml", "").isNotBlank() -> FilmDocParser.parse(params.optString("baseHtml"))
            else -> current
        }
        val diff = FilmDiff.diff(baseDoc, current)
        val changes = JSONArray()
        for (c in diff.changes) {
            changes.put(JSONObject().apply {
                put("type", c.javaClass.simpleName)
                put("summary", c.summary)
                when (c) {
                    is app.pi.film.doc.FilmChange.ClipAdded -> put("clipId", c.clipId)
                    is app.pi.film.doc.FilmChange.ClipRemoved -> put("clipId", c.clipId)
                    is app.pi.film.doc.FilmChange.ClipModified -> {
                        put("clipId", c.clipId)
                        put("fields", JSONArray(c.fields))
                    }
                    else -> Unit
                }
            })
        }
        val ranges = JSONArray()
        for ((a, b) in diff.affectedTimeRangesSec) ranges.put(JSONArray().put(a).put(b))
        return JSONObject()
            .put("ok", true)
            .put("rev", current.contentRev())
            .put("baseRev", baseDoc.contentRev())
            .put("empty", diff.isEmpty)
            .put("changes", changes)
            .put("affectedClipIds", JSONArray(diff.affectedClipIds.toList()))
            .put("affectedTimeRangesSec", ranges)
    }

    fun render(context: Context, params: JSONObject): JSONObject {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val fps = params.optInt("fps", 30).coerceIn(1, 120)
        val quality = params.optString("quality", "balanced")
        val preview = params.optBoolean("preview", false)
        val outputPath = params.optString("outputPath", "").ifBlank { null }
        val reqWidth = if (params.has("width")) params.optInt("width", 0).takeIf { it >= 64 } else null
        val reqHeight = if (params.has("height")) params.optInt("height", 0).takeIf { it >= 64 } else null
        val bitrate = params.optInt("bitrate", 0).coerceAtLeast(0)
        val audioBitrate = params.optInt("audioBitrate", 0).coerceAtLeast(0)
        val targetSizeMb = if (params.has("targetSizeMb")) params.optDouble("targetSizeMb", 0.0).takeIf { it > 0.0 && it.isFinite() } else null
        val videoMime = params.optString("videoMime", "").ifBlank { null }
        val hdrMode = params.optString("hdrMode", "auto").ifBlank { "auto" }
        val bgRaw = params.optString("backgroundColor", "").ifBlank { null }
        val bgArgb = if (bgRaw != null) {
            runCatching { android.graphics.Color.parseColor(bgRaw) }.getOrDefault(android.graphics.Color.BLACK)
        } else {
            android.graphics.Color.BLACK
        }
        val durations = probeMediaDurations(dir, doc)
        val plan = FilmCompiler.compile(doc, fps = fps, mediaDurationsSec = durations)
        val useMultiLayer = plan.requiresMultiLayerPipeline()
        if (useMultiLayer) {
            return PiStudioEngine.startFilmMultiLayerRender(
                context = context,
                projectDir = dir,
                plan = plan,
                outputPath = outputPath,
                quality = quality,
                previewMode = preview,
                filmRev = doc.contentRev(),
                outputWidth = reqWidth,
                outputHeight = reqHeight,
                bitrate = bitrate,
                audioBitrate = audioBitrate,
                targetSizeMb = targetSizeMb,
                videoMime = videoMime,
                hdrMode = hdrMode,
                backgroundColorArgb = bgArgb,
            )
        }
        val studioSpec = plan.toStudioSpecJson(dir.absolutePath, outputPath, quality).apply {
            if (reqWidth != null) put("width", reqWidth.coerceIn(64, 4096))
            if (reqHeight != null) put("height", reqHeight.coerceIn(64, 4096))
            if (bitrate > 0) put("bitrate", bitrate)
            if (audioBitrate > 0) put("audioBitrate", audioBitrate)
            if (targetSizeMb != null) put("targetSizeMb", targetSizeMb)
            if (videoMime != null) put("videoMime", videoMime)
            put("hdrMode", hdrMode)
            if (bgRaw != null) put("backgroundColor", bgRaw)
        }
        val res = PiStudioEngine.startRender(context, studioSpec, previewMode = preview)
        res.put("filmRev", doc.contentRev())
        res.put("executionTier", plan.tier.id)
        res.put("filmWarnings", JSONArray(plan.warnings))
        return res
    }

    fun export(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val format = params.optString("format", "fcpxml").lowercase()
        val projectName = params.optString("projectName", dir.name.ifBlank { "PiFilm" })
        val fps = params.optInt("fps", 30).coerceIn(1, 120)
        val outDir = File(dir, "exports").apply { mkdirs() }
        val written = JSONArray()

        when (format) {
            "xmeml", "xml", "premiere", "resolve", "davinci" -> {
                val outFile = File(outDir, "$projectName.xml")
                outFile.writeText(FilmExporters.exportXmeml(doc, projectName, fps, dir), Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            "fcpxml" -> {
                val outFile = File(outDir, "$projectName.fcpxml")
                outFile.writeText(FilmExporters.exportFcpxml(doc, projectName, fps, dir), Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            "otio" -> {
                val outFile = File(outDir, "$projectName.otio")
                outFile.writeText(FilmExporters.exportOtio(doc, projectName, fps, dir), Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            "jianying", "capcut" -> {
                val draftDir = File(outDir, "${projectName}_jianying").apply { mkdirs() }
                val (content, meta) = FilmExporters.exportJianyingDraft(doc, projectName, fps, dir)
                val f1 = File(draftDir, "draft_content.json").apply { writeText(content, Charsets.UTF_8) }
                val f1Mac = File(draftDir, "draft_info.json").apply { writeText(content, Charsets.UTF_8) }
                val f2 = File(draftDir, "draft_meta_info.json").apply { writeText(meta, Charsets.UTF_8) }
                written.put(f1.absolutePath)
                written.put(f1Mac.absolutePath)
                written.put(f2.absolutePath)
            }
            "srt", "vtt" -> {
                val cues = collectCues(dir, doc)
                val outFile = File(outDir, "$projectName.$format")
                val body = if (format == "srt") FilmExporters.exportSrt(cues) else FilmExporters.exportVtt(cues)
                outFile.writeText(body, Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的导出格式：$format（支持 xmeml / fcpxml / otio / jianying / srt / vtt）"))
        }
        return JSONObject()
            .put("ok", true)
            .put("format", format)
            .put("files", written)
            .put("rev", doc.contentRev())
    }

    fun mix(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val doc = loadFilmDoc(dir)
        val clips = FilmAudioPlan.resolveClips(doc)
        val targetLufs = params.optDouble("targetLufs", -16.0)
        val duckDb = params.optDouble("duckDb", 10.0)
        val applyChanges = params.optBoolean("apply", true)

        val measuredLufs = LinkedHashMap<String, Double>()
        for (clip in clips) {
            val file = if (clip.src.startsWith("/")) File(clip.src) else File(dir, clip.src)
            if (!file.isFile) continue
            runCatching {
                val startMs = (clip.inSec * 1000.0).toLong().coerceAtLeast(0L)
                val endMs = clip.outSec?.let { (it * 1000.0).toLong() } ?: -1L
                val report = app.pi.bridge.media.MediaAnalyzerEngine.analyzeAudio(
                    context = context,
                    source = file.absolutePath,
                    startMs = startMs,
                    endMs = endMs,
                    computeBeats = false,
                )
                if (report.integratedLufs.isFinite()) {
                    measuredLufs[clip.clipId] = report.integratedLufs
                }
            }
        }

        val plan = FilmAudioPlan.computeAutoMixPlan(clips, measuredLufs, targetLufs, 4.0, duckDb)
        val appliedOps = ArrayList<FilmOp>()
        if (applyChanges) {
            for ((clipId, gain) in plan.clipGains) {
                appliedOps.add(FilmOp.UpdateClipAttrs(clipId = clipId, volume = gain))
            }
            for (clipId in plan.duckClipIds) {
                appliedOps.add(
                    FilmOp.SetOverride(
                        clipId = clipId,
                        override = FilmOverride(audio = app.pi.film.doc.FilmAudioOverride(duck = plan.defaultDuckDb)),
                    ),
                )
            }
            if (appliedOps.isNotEmpty()) {
                val res = FilmOpEngine.applyBatch(doc, appliedOps, actor = FilmOpActor.AGENT, markers = FilmSidecarStore.loadMarkers(dir), aiState = FilmSidecarStore.loadAiState(dir))
                if (res.ok) {
                    FilmHistoryStore(dir).record(
                        doc.rawHtml,
                        actor = "agent",
                        label = "Before auto-mix ($targetLufs LUFS)",
                        markersJson = FilmSidecarStore.encodeMarkers(FilmSidecarStore.loadMarkers(dir)),
                        aiJson = FilmSidecarStore.encodeAiState(FilmSidecarStore.loadAiState(dir)),
                    )
                    writeAtomic(File(dir, FilmProtocol.FILM_FILE), res.doc.rawHtml)
                    FilmSidecarStore.saveMarkers(dir, res.markers)
                    FilmSidecarStore.saveAiState(dir, res.aiState)
                    runCatching { app.pi.ui.film.FilmEditorSessionHolder.notifyAgentProjectActivity(dir.absolutePath) }
                }
            }
        }
        val measuredJson = JSONObject()
        measuredLufs.forEach { (k, v) -> measuredJson.put(k, v) }
        val gainsJson = JSONObject()
        plan.clipGains.forEach { (k, v) -> gainsJson.put(k, v) }
        return JSONObject()
            .put("ok", true)
            .put("applied", applyChanges && appliedOps.isNotEmpty())
            .put("targetVoiceLufs", plan.targetVoiceLufs)
            .put("duckDb", plan.defaultDuckDb)
            .put("audioClips", clips.size)
            .put("measuredLufs", measuredJson)
            .put("computedGains", gainsJson)
            .put("duckClipIds", JSONArray(plan.duckClipIds.toList()))
    }

    private fun collectCues(dir: File, doc: FilmDoc): List<app.pi.film.audio.CaptionCue> {
        val out = ArrayList<app.pi.film.audio.CaptionCue>()
        for (track in doc.tracks) {
            val cap = track.captionTrack ?: continue
            val f = File(dir, cap.src)
            if (f.isFile) {
                out.addAll(FilmCaptions.parseVtt(f.readText(Charsets.UTF_8)).cues)
            }
        }
        return out
    }

    private fun parseOps(arr: JSONArray): List<FilmOp> {
        val ops = ArrayList<FilmOp>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("op", obj.optString("type", "")).lowercase()
            when (type) {
                "remove_track" -> ops.add(FilmOp.RemoveTrack(obj.optInt("trackIndex", 0)))
                "reorder_tracks" -> ops.add(FilmOp.ReorderTracks(obj.optInt("fromIndex", 0), obj.optInt("toIndex", 0)))
                "clear_override" -> ops.add(FilmOp.ClearOverride(
                    clipId = obj.optString("clipId"),
                    atSelector = obj.optString("at", "").ifBlank { null },
                    n = if (obj.has("n")) obj.optInt("n") else null,
                ))
                "set_caption_track" -> {
                    val src = obj.optString("src", "").ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "set_caption_track 缺少 src。"))
                    }
                    ops.add(FilmOp.SetCaptionTrack(
                        trackIndex = if (obj.has("trackIndex")) obj.optInt("trackIndex") else null,
                        captionTrack = app.pi.film.doc.FilmCaptionTrack(
                            src = src,
                            kind = obj.optString("kind", "captions"),
                            srclang = obj.optString("srclang", "").ifBlank { null },
                            label = obj.optString("label", "").ifBlank { null },
                        ),
                    ))
                }
                "set_marker" -> ops.add(FilmOp.SetMarker(FilmMarker(
                    id = obj.optString("id", "m_${UUID.randomUUID().toString().take(8)}"),
                    t = obj.optDouble("t", 0.0).coerceAtLeast(0.0),
                    clip = obj.optString("clip", "").ifBlank { null },
                    name = obj.optString("name", "").ifBlank { null },
                    color = normalizeMarkerColor(obj.optString("color", "orange")),
                )))
                "remove_marker" -> ops.add(FilmOp.RemoveMarker(obj.optString("id")))
                "clear_human_lock" -> ops.add(FilmOp.ClearHumanLock(
                    clipId = obj.optString("clipId"),
                    property = obj.optString("property", "").ifBlank { null },
                ))
                "add_track" -> ops.add(FilmOp.AddTrack(
                    index = if (obj.has("index")) obj.optInt("index") else null,
                    id = obj.optString("id", "").ifBlank { null },
                    hidden = obj.optBoolean("hidden", false),
                    muted = obj.optBoolean("muted", false),
                    locked = obj.optBoolean("locked", false),
                ))
                "set_track_flags" -> ops.add(FilmOp.SetTrackFlags(
                    trackIndex = obj.optInt("trackIndex", 0),
                    hidden = if (obj.has("hidden")) obj.optBoolean("hidden") else null,
                    muted = if (obj.has("muted")) obj.optBoolean("muted") else null,
                    locked = if (obj.has("locked")) obj.optBoolean("locked") else null,
                ))
                "add_clip" -> {
                    val kind = when (obj.optString("kind", "video").lowercase()) {
                        "page", "iframe" -> FilmClipKind.PAGE
                        "still", "img", "image" -> FilmClipKind.STILL
                        "sound", "audio" -> FilmClipKind.SOUND
                        else -> FilmClipKind.VIDEO
                    }
                    val src = obj.optString("src", "").ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "add_clip 缺少 src。"))
                    }
                    val curve = obj.optJSONArray("speedCurve")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val p = arr.optJSONArray(i) ?: return@mapNotNull null
                            if (p.length() < 2) null else app.pi.film.doc.SpeedPoint(p.optDouble(0), p.optDouble(1))
                        }
                    }.orEmpty()
                    val clip = FilmClip(
                        id = obj.optString("id", "clip_${UUID.randomUUID().toString().take(6)}"),
                        kind = kind,
                        src = src,
                        fragment = MediaFragment(
                            startSec = if (obj.has("inSec")) obj.optDouble("inSec") else null,
                            endSec = if (obj.has("outSec")) obj.optDouble("outSec") else null,
                            track = if (obj.has("track")) obj.optInt("track") else null,
                        ),
                        atSec = obj.optDouble("atSec", 0.0),
                        speed = obj.optDouble("speed", 1.0),
                        speedCurve = curve,
                        reverse = obj.optBoolean("reverse", false),
                        volume = obj.optDouble("volume", 1.0),
                        muted = obj.optBoolean("muted", false),
                        disabled = obj.optBoolean("disabled", false),
                        style = obj.optString("style", "").ifBlank { null },
                        attrs = obj.optJSONObject("attrs")?.let { a ->
                            LinkedHashMap<String, String>().apply {
                                a.keys().forEach { k -> put(k, a.optString(k)) }
                            }
                        }.orEmpty(),
                    )
                    ops.add(FilmOp.AddClip(trackIndex = obj.optInt("trackIndex", 0), clip = clip))
                }
                "remove_clip" -> ops.add(FilmOp.RemoveClip(obj.optString("clipId")))
                "move_clip" -> ops.add(FilmOp.MoveClip(
                    clipId = obj.optString("clipId"),
                    newAtSec = obj.optDouble("atSec", 0.0),
                    newTrackIndex = if (obj.has("trackIndex")) obj.optInt("trackIndex") else null,
                ))
                "trim_clip" -> ops.add(FilmOp.TrimClip(
                    clipId = obj.optString("clipId"),
                    inSec = if (obj.has("inSec")) obj.optDouble("inSec") else null,
                    outSec = if (obj.has("outSec")) obj.optDouble("outSec") else null,
                    atSec = if (obj.has("atSec")) obj.optDouble("atSec") else null,
                ))
                "split_clip" -> ops.add(FilmOp.SplitClip(
                    clipId = obj.optString("clipId"),
                    splitAtFilmSec = obj.optDouble("atSec", 0.0),
                ))
                "update_clip_attrs" -> ops.add(FilmOp.UpdateClipAttrs(
                    clipId = obj.optString("clipId"),
                    speed = if (obj.has("speed")) obj.optDouble("speed") else null,
                    speedCurve = obj.optJSONArray("speedCurve")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val p = arr.optJSONArray(i) ?: return@mapNotNull null
                            if (p.length() < 2) null else app.pi.film.doc.SpeedPoint(p.optDouble(0), p.optDouble(1))
                        }
                    },
                    reverse = if (obj.has("reverse")) obj.optBoolean("reverse") else null,
                    volume = if (obj.has("volume")) obj.optDouble("volume") else null,
                    muted = if (obj.has("muted")) obj.optBoolean("muted") else null,
                    disabled = if (obj.has("disabled")) obj.optBoolean("disabled") else null,
                    style = if (obj.has("style")) obj.optString("style", "").ifBlank { null } else null,
                    className = if (obj.has("className")) obj.optString("className", "").ifBlank { null } else null,
                    soundRole = obj.optString("soundRole", "").ifBlank { null },
                ))
                "set_override" -> {
                    val styleMap = LinkedHashMap<String, String>()
                    obj.optJSONObject("style")?.let { sObj ->
                        sObj.keys().forEach { k -> styleMap[k] = sObj.optString(k) }
                    }
                    val tArr = obj.optJSONArray("t")
                    val sArr = obj.optJSONArray("s")
                    val fadeArr = obj.optJSONArray("fade")
                    val volArr = obj.optJSONArray("volume")
                    val audioObj = obj.optJSONObject("audio")
                    val ov = FilmOverride(
                        at = obj.optString("at", "").ifBlank { null },
                        n = if (obj.has("n")) obj.optInt("n") else null,
                        text = if (obj.has("text")) obj.optString("text") else null,
                        translate = if (tArr != null && tArr.length() == 2) tArr.optDouble(0) to tArr.optDouble(1) else null,
                        scale = when {
                            sArr != null && sArr.length() == 2 -> sArr.optDouble(0)
                            obj.has("s") -> obj.optDouble("s")
                            else -> null
                        },
                        scaleY = if (sArr != null && sArr.length() == 2) sArr.optDouble(1) else null,
                        rotateDeg = if (obj.has("r")) obj.optDouble("r") else null,
                        lock = if (obj.has("lock")) obj.optBoolean("lock") else null,
                        style = styleMap,
                        runsJson = obj.optJSONArray("runs")?.toString(),
                        splitJson = obj.optJSONObject("split")?.toString(),
                        fade = if (fadeArr != null && fadeArr.length() == 2) fadeArr.optDouble(0) to fadeArr.optDouble(1) else null,
                        volumeKeys = volArr?.let { arr ->
                            (0 until arr.length()).mapNotNull { i ->
                                val kv = arr.optJSONArray(i) ?: return@mapNotNull null
                                if (kv.length() < 2) null else app.pi.film.doc.FilmVolumeKey(
                                    kv.optDouble(0), kv.optDouble(1),
                                    if (kv.length() >= 3) kv.optString(2, "").ifBlank { null } else null,
                                )
                            }
                        },
                        audio = audioObj?.let { a ->
                            app.pi.film.doc.FilmAudioOverride(
                                channels = a.optString("channels", "").ifBlank { null },
                                denoise = if (a.has("denoise")) a.optDouble("denoise") else null,
                                dereverb = if (a.has("dereverb")) a.optDouble("dereverb") else null,
                                enhance = if (a.has("enhance")) a.optDouble("enhance") else null,
                                voice = a.optString("voice", "").ifBlank { null },
                                pitch = if (a.has("pitch")) a.optDouble("pitch") else null,
                                formant = if (a.has("formant")) a.optDouble("formant") else null,
                                eq = a.optJSONArray("eq")?.let { e -> (0 until e.length()).map { e.optDouble(it) } },
                                place = a.optString("place", "").ifBlank { null },
                                wet = if (a.has("wet")) a.optDouble("wet") else null,
                                balance = if (a.has("balance")) a.optDouble("balance") else null,
                                preservesPitch = if (a.has("preservesPitch")) a.optBoolean("preservesPitch") else null,
                                duck = if (a.has("duck")) a.optDouble("duck") else null,
                            )
                        },
                        voiceCleanJson = if (obj.has("voiceClean")) obj.opt("voiceClean")?.toString() else null,
                        audioRepairJson = obj.optJSONObject("audioRepair")?.toString(),
                    )
                    ops.add(FilmOp.SetOverride(obj.optString("clipId"), ov))
                }
                "set_stage" -> ops.add(FilmOp.SetStage(obj.optInt("width", 1920), obj.optInt("height", 1080)))
                "set_human_lock" -> ops.add(FilmOp.SetHumanLock(FilmHumanLock(
                    clipId = obj.optString("clipId"),
                    property = obj.optString("property", "*"),
                    reason = obj.optString("reason", "").ifBlank { null },
                    createdAtMs = System.currentTimeMillis(),
                )))
                "approve_scene" -> ops.add(FilmOp.ApproveScene(
                    clipId = obj.optString("clipId"),
                    approved = obj.optBoolean("approved", true),
                    note = obj.optString("note", "").ifBlank { null },
                ))
                else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "未知 film op：$type"))
            }
        }
        return ops
    }

    fun library(context: Context, params: JSONObject): JSONObject {
        val sub = params.optString("subAction", params.optString("action", "packs")).lowercase()
        val lib = app.pi.film.library.FilmLibrary.forApp(context)
        return try {
            when (sub) {
                "status" -> lib.status()
                "refresh" -> lib.refreshCatalog(force = true)
                "packs", "catalog", "list" -> {
                    val force = params.optBoolean("force", false)
                    val summary = lib.refreshCatalog(force = force)
                    val query = params.optString("query", "").ifBlank { null }
                    if (query != null) {
                        val arr = summary.optJSONArray("packs") ?: JSONArray()
                        val filtered = JSONArray()
                        val q = query.lowercase()
                        for (i in 0 until arr.length()) {
                            val p = arr.optJSONObject(i) ?: continue
                            val hay = (p.optString("id") + " " + p.optString("name") + " " + p.optString("about")).lowercase()
                            if (hay.contains(q)) filtered.put(p)
                        }
                        summary.put("packs", filtered)
                        summary.put("packCount", filtered.length())
                    }
                    summary
                }
                "items" -> {
                    val pack = params.optString("pack", "").ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 pack（素材包 id）。"))
                    }
                    lib.packItems(
                        packId = pack,
                        query = params.optString("query", "").ifBlank { null },
                        kind = params.optString("kind", "").ifBlank { null },
                        limit = params.optInt("limit", 200),
                    )
                }
                "search" -> {
                    val q = params.optString("query", "").ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 query。"))
                    }
                    lib.search(q, params.optString("kind", "").ifBlank { null }, params.optInt("limit", 40))
                }
                "install" -> {
                    val dir = resolveProjectDir(context, params)
                    val item = params.optString("item", params.optString("id", "")).ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 item（素材 id，如 animation/in-fade）。"))
                    }
                    lib.install(dir, item, params.optString("pack", "").ifBlank { null })
                }
                "install_pack", "installpack" -> {
                    val dir = resolveProjectDir(context, params)
                    val pack = params.optString("pack", "").ifBlank {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 pack。"))
                    }
                    lib.installPack(
                        projectDir = dir,
                        packId = pack,
                        kind = params.optString("kind", "").ifBlank { null },
                        query = params.optString("query", "").ifBlank { null },
                        limit = params.optInt("limit", 0),
                    )
                }
                else -> throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "未知 library 子操作：$sub（支持 status/refresh/packs/items/search/install/install_pack）"),
                )
            }
        } catch (err: app.pi.film.library.FilmLibraryException) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, err.message ?: "素材库操作失败"))
        }
    }

    fun canvas(context: Context, params: JSONObject): JSONObject = synchronized(lock) {
        val dir = resolveProjectDir(context, params)
        val store = app.pi.film.canvas.FilmCanvasStore(dir)
        val sub = params.optString("subAction", params.optString("canvasAction", "get")).lowercase()
        val board = params.optString("board", app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD)
            .ifBlank { app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD }
        try {
            when (sub) {
                "list" -> JSONObject().put("ok", true).put("boards", JSONArray(store.listBoards()))
                "get", "read" -> {
                    val (canvas, rev) = store.read(board)
                    JSONObject().put("ok", true).put("board", board).put("rev", rev).put("canvas", store.encode(canvas))
                }
                "apply" -> {
                    val steps = params.optJSONArray("steps") ?: params.optJSONArray("ops")
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 steps 数组。"))
                    val res = store.apply(
                        board = board,
                        ops = steps,
                        base = params.optString("base", params.optString("baseRev", "")).ifBlank { null },
                        byAgent = params.optString("by", "").ifBlank { null },
                    )
                    if (!res.optBoolean("ok", false) && res.optBoolean("stale", false)) {
                        res.put("error", JSONObject().put("code", "STALE").put("message", res.optString("text", "canvas changed since base")))
                    }
                    res
                }
                "write", "put" -> {
                    val raw = params.optJSONObject("canvas")
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 canvas 对象。"))
                    val parsed = store.parse(raw)
                    store.writeWhole(board, parsed, params.optString("base", "").ifBlank { null })
                }
                "add" -> {
                    val filesArr = params.optJSONArray("files")
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 files 数组。"))
                    val files = (0 until filesArr.length()).map { filesArr.optString(it) }.filter { it.isNotBlank() }
                    store.addFiles(board, files)
                }
                "create" -> store.create(params.optString("name", "").ifBlank { null }, params.optString("from", "").ifBlank { null })
                "delete" -> store.delete(board)
                "rename" -> store.rename(board, params.optString("name", ""))
                "ordered" -> JSONObject().put("ok", true)
                    .put("paths", JSONArray(store.orderedPaths(board, params.optString("cut", "").ifBlank { null })))
                else -> throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "未知 canvas 子操作：$sub（支持 list/get/apply/write/add/create/delete/rename/ordered）"),
                )
            }
        } catch (err: app.pi.film.canvas.CanvasOpException) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, err.message ?: "画布操作失败"))
        }
    }

    private fun resolveProjectDir(context: Context, params: JSONObject, createIfMissing: Boolean = false): File {
        val raw = params.optString("projectDir", "").ifBlank { params.optString("path", "") }.trim()
        if (raw.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 projectDir。"))
        }
        val maybeFile = MediaPathResolver.resolveExistingDirectory(context, raw)
            ?: if (createIfMissing) {
                File(raw).apply { mkdirs() }
            } else {
                val asFile = MediaPathResolver.resolveExistingFile(context, raw)
                if (asFile.isFile && asFile.name.equals(FilmProtocol.FILM_FILE, ignoreCase = true)) {
                    asFile.parentFile ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$raw"))
                } else {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$raw"))
                }
            }
        return maybeFile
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

    private fun normalizeMarkerColor(raw: String): String {
        val v = raw.trim().lowercase()
        return if (v in setOf("blue", "green", "yellow", "orange", "red", "purple")) v else "orange"
    }

    private fun probeMediaDurations(dir: File, doc: FilmDoc): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        for (clip in doc.allClips()) {
            if (out.containsKey(clip.src)) continue
            val file = if (clip.src.startsWith("/")) File(clip.src) else File(dir, clip.src)
            if (!file.isFile) continue
            when (clip.kind) {
                FilmClipKind.PAGE -> {
                    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                    Regex("(?<![-\\w])duration\\s*[:=]\\s*([0-9]+(?:\\.[0-9]+)?)").find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.let {
                        if (it > 0.0) out[clip.src] = it
                    }
                }
                FilmClipKind.VIDEO, FilmClipKind.SOUND -> {
                    val mmr = android.media.MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        val durMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                        if (durMs != null && durMs > 0L) out[clip.src] = durMs / 1000.0
                    } catch (_: Exception) {
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
                FilmClipKind.STILL -> Unit
            }
        }
        return out
    }

    private fun loadFilmDoc(dir: File): FilmDoc {
        val filmFile = File(dir, FilmProtocol.FILM_FILE)
        if (!filmFile.isFile) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "未找到 film.html：${filmFile.absolutePath}"))
        }
        return FilmDocParser.parse(filmFile.readText(Charsets.UTF_8))
    }
}
