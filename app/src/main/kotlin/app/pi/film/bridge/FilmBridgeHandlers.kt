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

/**
 * Localhost bridge handlers for `/app/film/` endpoints, backing:
 * - Built-in Pi `film` tool
 * - Dual-system `pimedia film` CLI (PRoot Ubuntu + Termux/TAWCROOT)
 * - Compose Director Console quick actions
 */
object FilmBridgeHandlers {

    private val lock = Any()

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
        val plan = FilmCompiler.compile(doc, fps = fps)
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
            // Snapshot before mutation for one-click whole-turn undo.
            history.record(
                filmHtml = doc.rawHtml,
                actor = actor.name.lowercase(),
                label = "Before: $label",
                affectedClipIds = res.affectedClipIds,
                summary = diff.changes.joinToString("; ") { it.summary }.take(240),
            )
            filmFile.writeText(res.doc.rawHtml, Charsets.UTF_8)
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
                    color = params.optString("color", "#F59E0B").ifBlank { "#F59E0B" },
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
        val plan = FilmCompiler.compile(doc, fps = fps)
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
            "fcpxml" -> {
                val outFile = File(outDir, "$projectName.fcpxml")
                outFile.writeText(FilmExporters.exportFcpxml(doc, projectName, fps), Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            "otio" -> {
                val outFile = File(outDir, "$projectName.otio")
                outFile.writeText(FilmExporters.exportOtio(doc, projectName, fps), Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            "jianying", "capcut" -> {
                val draftDir = File(outDir, "${projectName}_jianying").apply { mkdirs() }
                val (content, meta) = FilmExporters.exportJianyingDraft(doc, projectName, fps)
                val f1 = File(draftDir, "draft_content.json").apply { writeText(content, Charsets.UTF_8) }
                val f2 = File(draftDir, "draft_meta_info.json").apply { writeText(meta, Charsets.UTF_8) }
                written.put(f1.absolutePath)
                written.put(f2.absolutePath)
            }
            "srt", "vtt" -> {
                val cues = collectCues(dir, doc)
                val outFile = File(outDir, "$projectName.$format")
                val body = if (format == "srt") FilmExporters.exportSrt(cues) else FilmExporters.exportVtt(cues)
                outFile.writeText(body, Charsets.UTF_8)
                written.put(outFile.absolutePath)
            }
            else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的导出格式：$format（支持 fcpxml / otio / jianying / srt / vtt）"))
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
                val res = FilmOpEngine.applyBatch(doc, appliedOps, actor = FilmOpActor.AGENT)
                if (res.ok) {
                    FilmHistoryStore(dir).record(doc.rawHtml, actor = "agent", label = "Before auto-mix ($targetLufs LUFS)")
                    File(dir, FilmProtocol.FILM_FILE).writeText(res.doc.rawHtml, Charsets.UTF_8)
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
                    val clip = FilmClip(
                        id = obj.optString("id", "clip_${UUID.randomUUID().toString().take(6)}"),
                        kind = kind,
                        src = src,
                        fragment = MediaFragment(
                            startSec = if (obj.has("inSec")) obj.optDouble("inSec") else null,
                            endSec = if (obj.has("outSec")) obj.optDouble("outSec") else null,
                        ),
                        atSec = obj.optDouble("atSec", 0.0),
                        speed = obj.optDouble("speed", 1.0),
                        volume = obj.optDouble("volume", 1.0),
                        style = obj.optString("style", "").ifBlank { null },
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
                    reverse = if (obj.has("reverse")) obj.optBoolean("reverse") else null,
                    volume = if (obj.has("volume")) obj.optDouble("volume") else null,
                    muted = if (obj.has("muted")) obj.optBoolean("muted") else null,
                    disabled = if (obj.has("disabled")) obj.optBoolean("disabled") else null,
                    style = obj.optString("style", "").ifBlank { null },
                    soundRole = obj.optString("soundRole", "").ifBlank { null },
                ))
                "set_override" -> {
                    val styleMap = LinkedHashMap<String, String>()
                    obj.optJSONObject("style")?.let { sObj ->
                        sObj.keys().forEach { k -> styleMap[k] = sObj.optString(k) }
                    }
                    val ov = FilmOverride(
                        at = obj.optString("at", "").ifBlank { null },
                        text = if (obj.has("text")) obj.optString("text") else null,
                        scale = if (obj.has("s")) obj.optDouble("s") else null,
                        rotateDeg = if (obj.has("r")) obj.optDouble("r") else null,
                        lock = if (obj.has("lock")) obj.optBoolean("lock") else null,
                        style = styleMap,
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

    private fun loadFilmDoc(dir: File): FilmDoc {
        val filmFile = File(dir, FilmProtocol.FILM_FILE)
        if (!filmFile.isFile) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "未找到 film.html：${filmFile.absolutePath}"))
        }
        return FilmDocParser.parse(filmFile.readText(Charsets.UTF_8))
    }
}
