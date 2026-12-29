package app.pi.ui.film

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import app.pi.bridge.studio.PiStudioEngine
import app.pi.film.audio.CaptionCue
import app.pi.film.audio.FilmAudioPlan
import app.pi.film.audio.FilmCaptions
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDiff
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmDocParser
import app.pi.film.doc.FilmDocWriter
import app.pi.film.doc.FilmHistoryEntry
import app.pi.film.doc.FilmHistoryStore
import app.pi.film.doc.FilmMarker
import app.pi.film.doc.FilmOp
import app.pi.film.doc.FilmOpActor
import app.pi.film.doc.FilmOpEngine
import app.pi.film.doc.FilmProtocol
import app.pi.film.doc.FilmRef
import app.pi.film.doc.FilmSidecarStore
import app.pi.film.doc.MediaFragment
import app.pi.film.export.FilmExporters
import app.pi.film.render.FilmCompiler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.roundToLong

enum class FilmEditorTab { CUT, COLOR, CAPTIONS, HISTORY, EXPORT }

data class FilmNormalizedBox(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
)

data class FilmEditorUiState(
    val projectDir: String? = null,
    val projectName: String = "",
    val doc: FilmDoc? = null,
    val rev: String = "",
    val durationSec: Double = 0.0,
    val playheadSec: Double = 0.0,
    val rangeStartSec: Double? = null,
    val rangeEndSec: Double? = null,
    val selectedBox: FilmNormalizedBox? = null,
    val selectedClipId: String? = null,
    val selectedTrackIndex: Int = 0,
    val markers: List<FilmMarker> = emptyList(),
    val history: List<FilmHistoryEntry> = emptyList(),
    val cues: List<CaptionCue> = emptyList(),
    val activeTab: FilmEditorTab = FilmEditorTab.CUT,
    val annotateMode: Boolean = false,
    val isExpanded: Boolean = false,
    val isCollapsedToComposer: Boolean = false,
    val isPlaying: Boolean = false,
    val isScrubbing: Boolean = false,
    val scrubPreviewBitmap: Bitmap? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastExportPaths: List<String> = emptyList(),
    val renderJobId: String? = null,
    val executionTierLabel: String = "M1",
    val requiredWebViewLayers: Int = 0,
    val planWarnings: List<String> = emptyList(),
    val abLoopEnabled: Boolean = false,
    val waveforms: Map<String, FloatArray> = emptyMap(),
    val scopeData: app.pi.film.color.FilmScopeData? = null,
) {
    val hasActiveProject: Boolean get() = projectDir != null && doc != null

    val selectedClip: FilmClip?
        get() = selectedClipId?.let { id -> doc?.findClip(id)?.second }

    fun buildRef(): FilmRef = FilmRef(
        path = projectDir?.let { "${File(it).name}/${FilmProtocol.FILM_FILE}" } ?: FilmProtocol.FILM_FILE,
        startSec = rangeStartSec ?: playheadSec,
        endSec = rangeEndSec,
        boxX = selectedBox?.x,
        boxY = selectedBox?.y,
        boxW = selectedBox?.w,
        boxH = selectedBox?.h,
        clipId = selectedClipId,
    )
}

/**
 * Process-level holder for the collapsible native Compose Director Console.
 *
 * Keeps editing state, scrub frame cache, undo history, and collapse-to-composer dock
 * alive across chat <-> editor transitions without losing scroll or playhead position.
 */
object FilmEditorSessionHolder {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(FilmEditorUiState())
    val state: StateFlow<FilmEditorUiState> = _state.asStateFlow()

    // Bounded preview bitmap cache cleared via PiMemoryTrimmer.
    private val frameCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private var settleFrameJob: Job? = null
    private var playbackJob: Job? = null

    fun clearCaches(aggressive: Boolean) {
        if (aggressive) {
            frameCache.evictAll()
            _state.update { it.copy(scrubPreviewBitmap = null) }
        } else {
            frameCache.trimToSize(8 * 1024)
        }
    }

    /**
     * Called when Pi invokes the `film` tool (`init`/`inspect`/`apply`/`mix`/`render`/etc.).
     * Surfaces the collapsed Director chip on the composer top bar (without stealing focus)
     * or live-refreshes the open Director Console if it is already watching this project.
     */
    fun notifyAgentProjectActivity(projectDir: String) {
        val dir = File(projectDir)
        if (!dir.isDirectory || !File(dir, FilmProtocol.FILM_FILE).isFile) return
        val abs = dir.absolutePath
        val cur = _state.value
        if (cur.projectDir == abs) {
            // Preserve current expand/playhead state; just refresh the doc/rev/sidecars.
            openProject(abs, expand = cur.isExpanded)
        } else {
            openProject(abs, expand = false)
        }
    }

    fun openProject(
        projectDir: String,
        initialRef: FilmRef? = null,
        expand: Boolean = true,
    ) {
        val dir = File(projectDir)
        if (!dir.exists()) {
            _state.update { it.copy(errorMessage = "Project folder not found: $projectDir") }
            return
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val filmFile = File(dir, FilmProtocol.FILM_FILE)
                if (!filmFile.isFile) {
                    val emptyHtml = FilmDocWriter.createEmpty(1080, 1920)
                    filmFile.writeText(emptyHtml, Charsets.UTF_8)
                    File(dir, "assets").mkdirs()
                    File(dir, "scenes").mkdirs()
                    File(dir, FilmProtocol.STATE_DIR).mkdirs()
                    FilmHistoryStore(dir).record(emptyHtml, actor = "user", label = "New film.html")
                }
                val doc = FilmDocParser.parse(filmFile.readText(Charsets.UTF_8))
                val markers = FilmSidecarStore.loadMarkers(dir)
                val history = FilmHistoryStore(dir).list()
                val plan = FilmCompiler.compile(doc)
                val cues = loadAllCues(dir, doc)
                LoadedProject(doc, markers, history, plan.totalDurationSec, cues, plan.tier.name.substringBefore('_'), plan.requiredWebViewLayers, plan.warnings)
            }
            val targetTime = (initialRef?.startSec ?: 0.0).coerceIn(0.0, loaded.durationSec.coerceAtLeast(0.1))
            val targetBox = if (initialRef?.hasBox == true) {
                FilmNormalizedBox(initialRef.boxX!!, initialRef.boxY!!, initialRef.boxW!!, initialRef.boxH!!)
            } else null
            val firstClip = initialRef?.clipId?.takeIf { loaded.doc.findClip(it) != null }
                ?: loaded.doc.allClips().firstOrNull()?.id

            _state.update {
                it.copy(
                    projectDir = dir.absolutePath,
                    projectName = dir.name.ifBlank { "Film" },
                    doc = loaded.doc,
                    rev = loaded.doc.contentRev(),
                    durationSec = loaded.durationSec,
                    playheadSec = targetTime,
                    rangeStartSec = initialRef?.startSec,
                    rangeEndSec = initialRef?.endSec,
                    selectedBox = targetBox,
                    selectedClipId = firstClip,
                    markers = loaded.markers,
                    history = loaded.history,
                    cues = loaded.cues,
                    executionTierLabel = loaded.tierLabel,
                    requiredWebViewLayers = loaded.webViewLayers,
                    planWarnings = loaded.warnings,
                    isExpanded = expand,
                    isCollapsedToComposer = !expand,
                    errorMessage = null,
                    statusMessage = null,
                )
            }
            requestSettledFrame(targetTime, immediate = true)
            refreshWaveforms(dir.absolutePath, loaded.doc)
        }
    }

    fun collapseToComposer() {
        stopPlayback()
        _state.update {
            it.copy(
                isExpanded = false,
                isCollapsedToComposer = it.hasActiveProject,
            )
        }
    }

    fun expandFromComposer() {
        if (!_state.value.hasActiveProject) return
        _state.update {
            it.copy(
                isExpanded = true,
                isCollapsedToComposer = false,
            )
        }
        requestSettledFrame(_state.value.playheadSec, immediate = true)
    }

    fun closeProject() {
        stopPlayback()
        frameCache.evictAll()
        _state.value = FilmEditorUiState()
    }

    fun setTab(tab: FilmEditorTab) {
        _state.update { it.copy(activeTab = tab) }
        if (tab == FilmEditorTab.COLOR) {
            refreshScopeIfNeeded(_state.value.scrubPreviewBitmap)
        }
    }

    fun setAnnotateMode(enabled: Boolean) {
        _state.update { it.copy(annotateMode = enabled) }
    }

    fun selectClip(clipId: String, trackIndex: Int) {
        _state.update { it.copy(selectedClipId = clipId, selectedTrackIndex = trackIndex) }
    }

    fun setSelectionBox(box: FilmNormalizedBox?) {
        _state.update { it.copy(selectedBox = box) }
    }

    fun setRange(startSec: Double?, endSec: Double?) {
        _state.update { it.copy(rangeStartSec = startSec, rangeEndSec = endSec) }
    }

    fun setRangeInAtPlayhead() {
        val t = _state.value.playheadSec
        _state.update { it.copy(rangeStartSec = t, rangeEndSec = it.rangeEndSec?.takeIf { e -> e > t + 0.1 }, statusMessage = "In @ ${FilmCaptions.formatTimecode(t)}") }
    }

    fun setRangeOutAtPlayhead() {
        val t = _state.value.playheadSec
        val start = _state.value.rangeStartSec ?: 0.0
        if (t <= start + 0.1) {
            _state.update { it.copy(errorMessage = "Out must be after In") }
            return
        }
        _state.update { it.copy(rangeStartSec = start, rangeEndSec = t, abLoopEnabled = true, statusMessage = "A/B loop ${FilmCaptions.formatTimecode(start)}–${FilmCaptions.formatTimecode(t)}") }
    }

    fun toggleAbLoop() {
        _state.update { it.copy(abLoopEnabled = !it.abLoopEnabled && it.rangeStartSec != null && it.rangeEndSec != null) }
    }

    fun clearRange() {
        _state.update { it.copy(rangeStartSec = null, rangeEndSec = null, abLoopEnabled = false) }
    }

    fun refreshScopeIfNeeded(bmp: Bitmap?) {
        if (bmp == null || _state.value.activeTab != FilmEditorTab.COLOR) return
        scope.launch {
            val scopeData = withContext(Dispatchers.Default) {
                val w = bmp.width.coerceAtLeast(1)
                val h = bmp.height.coerceAtLeast(1)
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                app.pi.film.color.FilmScopeData.computeFromArgb(pixels, w, h)
            }
            _state.update { it.copy(scopeData = scopeData) }
        }
    }

    fun refreshWaveforms(dirPath: String, doc: FilmDoc) {
        scope.launch {
            val peaksMap = withContext(Dispatchers.IO) {
                val out = LinkedHashMap<String, FloatArray>()
                for (clip in doc.allClips()) {
                    if (clip.kind != FilmClipKind.VIDEO && clip.kind != FilmClipKind.SOUND) continue
                    val file = if (clip.src.startsWith("/")) File(clip.src) else File(dirPath, clip.src)
                    if (!file.isFile) continue
                    app.pi.film.audio.FilmWaveformExtractor.extractPeaks(file)?.let { out[clip.id] = it }
                }
                out
            }
            if (peaksMap.isNotEmpty()) {
                _state.update { it.copy(waveforms = peaksMap) }
            }
        }
    }

    fun updateSelectedAudioDsp(
        enhance: Double? = null,
        denoise: Double? = null,
        dereverb: Double? = null,
        place: String? = null,
        wet: Double? = null,
        eq: List<Double>? = null,
        clearPlace: Boolean = false,
    ) {
        val clip = _state.value.selectedClip ?: return
        val existing = clip.overrides.firstOrNull { it.isClipLevel }?.audio ?: app.pi.film.doc.FilmAudioOverride()
        val next = existing.copy(
            enhance = enhance ?: existing.enhance,
            denoise = denoise ?: existing.denoise,
            dereverb = dereverb ?: existing.dereverb,
            place = if (clearPlace) null else (place ?: existing.place),
            wet = if (clearPlace) null else (wet ?: existing.wet),
            eq = eq ?: existing.eq,
        )
        applyUserOp(
            FilmOp.SetOverride(clipId = clip.id, override = app.pi.film.doc.FilmOverride(audio = next)),
            "Audio DSP updated",
        )
    }

    fun clearRefOverlay() {
        _state.update { it.copy(selectedBox = null, rangeStartSec = null, rangeEndSec = null, abLoopEnabled = false) }
    }

    fun clearStatus() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    /** Progressive 3-tier scrub: instant playhead move during drag, exact frame decode after 120ms settle. */
    fun seekTo(sec: Double, dragging: Boolean) {
        val dur = _state.value.durationSec.coerceAtLeast(0.1)
        val clamped = sec.coerceIn(0.0, dur)
        _state.update { it.copy(playheadSec = clamped, isScrubbing = dragging) }
        requestSettledFrame(clamped, immediate = !dragging)
    }

    fun togglePlayback() {
        if (_state.value.isPlaying) {
            stopPlayback()
            return
        }
        val dur = _state.value.durationSec
        if (dur <= 0.1) return
        val startSt = _state.value
        val loopStart = if (startSt.abLoopEnabled && startSt.rangeStartSec != null && startSt.rangeEndSec != null) {
            startSt.rangeStartSec.coerceIn(0.0, dur)
        } else 0.0
        val initPlayhead = if (startSt.abLoopEnabled && startSt.playheadSec !in loopStart..(startSt.rangeEndSec ?: dur)) {
            loopStart
        } else startSt.playheadSec
        _state.update { it.copy(isPlaying = true, playheadSec = initPlayhead) }
        playbackJob?.cancel()
        playbackJob = scope.launch {
            val stepMs = 50L
            while (_state.value.isPlaying) {
                delay(stepMs)
                val cur = _state.value
                val loopOn = cur.abLoopEnabled && cur.rangeStartSec != null && cur.rangeEndSec != null && cur.rangeEndSec > cur.rangeStartSec
                val endAt = if (loopOn) cur.rangeEndSec!!.coerceAtMost(dur) else dur
                val restartAt = if (loopOn) cur.rangeStartSec!!.coerceIn(0.0, endAt) else 0.0
                val next = cur.playheadSec + stepMs / 1000.0
                if (next >= endAt) {
                    if (loopOn) {
                        _state.update { it.copy(playheadSec = restartAt) }
                        requestSettledFrame(restartAt, immediate = true)
                    } else {
                        _state.update { it.copy(playheadSec = 0.0, isPlaying = false) }
                        requestSettledFrame(0.0, immediate = true)
                        break
                    }
                } else {
                    _state.update { it.copy(playheadSec = next) }
                    requestSettledFrame(next, immediate = false)
                }
            }
        }
    }

    fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        _state.update { it.copy(isPlaying = false) }
    }

    fun applyUserOp(op: FilmOp, label: String = op.opName) {
        applyUserOps(listOf(op), label)
    }

    fun applyUserOps(ops: List<FilmOp>, label: String) {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        scope.launch {
            val dir = File(dirPath)
            val result = withContext(Dispatchers.IO) {
                val ai = FilmSidecarStore.loadAiState(dir)
                val res = FilmOpEngine.applyBatch(
                    doc = doc,
                    ops = ops,
                    actor = FilmOpActor.USER,
                    markers = st.markers,
                    aiState = ai,
                )
                if (res.ok) {
                    val diff = FilmDiff.diff(doc, res.doc)
                    FilmHistoryStore(dir).record(
                        filmHtml = doc.rawHtml,
                        actor = "user",
                        label = label,
                        affectedClipIds = res.affectedClipIds,
                        summary = diff.changes.joinToString("; ") { it.summary }.take(180),
                    )
                    File(dir, FilmProtocol.FILM_FILE).writeText(res.doc.rawHtml, Charsets.UTF_8)
                    FilmSidecarStore.saveMarkers(dir, res.markers)
                    FilmSidecarStore.saveAiState(dir, res.aiState)
                    val hist = FilmHistoryStore(dir).list()
                    val plan = FilmCompiler.compile(res.doc)
                    Triple(res, hist, plan)
                } else {
                    Triple(res, st.history, null)
                }
            }
            val (res, hist, plan) = result
            if (res.ok && plan != null) {
                _state.update {
                    it.copy(
                        doc = res.doc,
                        rev = res.rev,
                        durationSec = plan.totalDurationSec,
                        markers = res.markers,
                        history = hist,
                        executionTierLabel = plan.tier.name.substringBefore('_'),
                        requiredWebViewLayers = plan.requiredWebViewLayers,
                        planWarnings = plan.warnings,
                        statusMessage = label,
                        errorMessage = null,
                    )
                }
                requestSettledFrame(_state.value.playheadSec, immediate = true)
            } else {
                _state.update { it.copy(errorMessage = res.error?.message ?: "Edit failed") }
            }
        }
    }

    fun addMarkerAtPlayhead(name: String? = null) {
        val t = _state.value.playheadSec
        val clipId = _state.value.selectedClipId
        val marker = FilmMarker(
            id = "m_${UUID.randomUUID().toString().take(8)}",
            t = t,
            clip = clipId,
            name = name ?: "Pin @ ${FilmCaptions.formatTimecode(t)}",
        )
        applyUserOp(FilmOp.SetMarker(marker), "Add marker")
    }

    fun splitSelectedAtPlayhead() {
        val clipId = _state.value.selectedClipId ?: return
        applyUserOp(FilmOp.SplitClip(clipId, _state.value.playheadSec), "Split clip")
    }

    fun applyColorGradeToSelected(grade: FilmColorGrade) {
        val clip = _state.value.selectedClip ?: return
        val existing = clip.style.orEmpty()
            .split(';')
            .map { it.trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.startsWith("--color-", ignoreCase = true) &&
                    !it.startsWith("--of-lut", ignoreCase = true)
            }
            .toMutableList()
        for ((k, v) in grade.toCssProperties()) {
            existing.add("$k: $v")
        }
        val nextStyle = existing.joinToString("; ")
        applyUserOp(FilmOp.UpdateClipAttrs(clipId = clip.id, style = nextStyle), "Update color grade")
    }

    fun restoreHistory(entryId: String) {
        val dirPath = _state.value.projectDir ?: return
        scope.launch {
            val restored = withContext(Dispatchers.IO) {
                val dir = File(dirPath)
                val doc = FilmHistoryStore(dir).restore(entryId) ?: return@withContext null
                val markers = FilmSidecarStore.loadMarkers(dir)
                val hist = FilmHistoryStore(dir).list()
                val plan = FilmCompiler.compile(doc)
                Triple(doc, markers to hist, plan)
            }
            if (restored != null) {
                val plan = restored.third
                _state.update {
                    it.copy(
                        doc = restored.first,
                        rev = restored.first.contentRev(),
                        markers = restored.second.first,
                        history = restored.second.second,
                        durationSec = plan.totalDurationSec,
                        executionTierLabel = plan.tier.name.substringBefore('_'),
                        requiredWebViewLayers = plan.requiredWebViewLayers,
                        planWarnings = plan.warnings,
                        statusMessage = "Restored snapshot",
                        errorMessage = null,
                    )
                }
                requestSettledFrame(_state.value.playheadSec, immediate = true)
            }
        }
    }

    fun addImportedMedia(path: String, isImage: Boolean, isAudio: Boolean) {
        val st = _state.value
        val doc = st.doc ?: return
        val kind = when {
            isAudio -> FilmClipKind.SOUND
            isImage -> FilmClipKind.STILL
            else -> FilmClipKind.VIDEO
        }
        val src = if (st.projectDir != null && path.startsWith(st.projectDir)) {
            path.removePrefix(st.projectDir).trimStart('/')
        } else path
        val clip = FilmClip(
            id = "clip_${UUID.randomUUID().toString().take(6)}",
            kind = kind,
            src = src,
            fragment = if (isImage) MediaFragment(0.0, 3.0) else MediaFragment(0.0, 5.0),
            atSec = doc.estimateDurationSec(),
        )
        val targetTrack = if (isAudio) {
            doc.tracks.indexOfFirst { !it.isCaptionTrack && it.clips.all { c -> c.kind == FilmClipKind.SOUND } }
                .takeIf { it >= 0 } ?: doc.tracks.size
        } else {
            doc.tracks.indexOfFirst { !it.isCaptionTrack }.takeIf { it >= 0 } ?: 0
        }
        applyUserOp(FilmOp.AddClip(targetTrack, clip, ensureTrack = true), "Import ${File(path).name}")
    }

    fun importMediaUris(context: Context, uris: List<android.net.Uri>) {
        val dirPath = _state.value.projectDir ?: return
        if (uris.isEmpty()) return
        scope.launch {
            val copied = withContext(Dispatchers.IO) {
                val mediaDir = File(dirPath, "media").apply { mkdirs() }
                uris.mapNotNull { uri ->
                    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
                    val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                        ?: when {
                            mime.startsWith("video/") -> "mp4"
                            mime.startsWith("audio/") -> "m4a"
                            else -> "jpg"
                        }
                    val fileName = "import_${System.currentTimeMillis().toString(36)}_${UUID.randomUUID().toString().take(4)}.$ext"
                    val target = File(mediaDir, fileName)
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        } ?: return@mapNotNull null
                        Triple(target.absolutePath, mime.startsWith("image/"), mime.startsWith("audio/"))
                    }.getOrNull()
                }
            }
            for ((path, isImage, isAudio) in copied) {
                addImportedMedia(path, isImage = isImage, isAudio = isAudio)
            }
        }
    }

    fun updateCueText(index: Int, newText: String) {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        if (index !in st.cues.indices) return
        val updated = st.cues.toMutableList()
        updated[index] = updated[index].copy(text = newText)
        _state.update { it.copy(cues = updated, statusMessage = "Caption updated") }
        scope.launch {
            withContext(Dispatchers.IO) {
                val capTrack = doc.tracks.firstOrNull { it.captionTrack != null }?.captionTrack ?: return@withContext
                val vttFile = File(dirPath, capTrack.src)
                val existingDoc = if (vttFile.isFile) FilmCaptions.parseVtt(vttFile.readText(Charsets.UTF_8)) else app.pi.film.audio.CaptionDocument(emptyList())
                vttFile.parentFile?.mkdirs()
                vttFile.writeText(FilmCaptions.formatVtt(existingDoc.copy(cues = updated)), Charsets.UTF_8)
            }
        }
    }

    fun exportNle(format: String) {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        scope.launch {
            val outPaths = withContext(Dispatchers.IO) {
                val dir = File(dirPath)
                val outDir = File(dir, "exports").apply { mkdirs() }
                when (format) {
                    "fcpxml" -> {
                        val f = File(outDir, "${st.projectName}.fcpxml")
                        f.writeText(FilmExporters.exportFcpxml(doc, st.projectName), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "otio" -> {
                        val f = File(outDir, "${st.projectName}.otio")
                        f.writeText(FilmExporters.exportOtio(doc, st.projectName), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "jianying" -> {
                        val d = File(outDir, "${st.projectName}_jianying").apply { mkdirs() }
                        val (c, m) = FilmExporters.exportJianyingDraft(doc, st.projectName)
                        val f1 = File(d, "draft_content.json").apply { writeText(c, Charsets.UTF_8) }
                        val f2 = File(d, "draft_meta_info.json").apply { writeText(m, Charsets.UTF_8) }
                        listOf(f1.absolutePath, f2.absolutePath)
                    }
                    "srt" -> {
                        val f = File(outDir, "${st.projectName}.srt")
                        f.writeText(FilmExporters.exportSrt(st.cues), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    else -> emptyList()
                }
            }
            _state.update {
                it.copy(
                    lastExportPaths = outPaths,
                    statusMessage = "Exported ${format.uppercase()}",
                    errorMessage = null,
                )
            }
        }
    }

    fun startHardwareRender(context: Context, quality: String = "balanced") {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val plan = FilmCompiler.compile(doc)
                    val useMultiLayer = plan.requiresMultiLayerPipeline()
                    if (useMultiLayer) {
                        PiStudioEngine.startFilmMultiLayerRender(
                            context = context,
                            projectDir = File(dirPath),
                            plan = plan,
                            quality = quality,
                            filmRev = doc.contentRev(),
                        )
                    } else {
                        val spec = plan.toStudioSpecJson(dirPath, quality = quality)
                        PiStudioEngine.startRender(context, spec, previewMode = false)
                    }
                }
            }.onSuccess { res ->
                val jobId = res.optString("jobId", "").ifBlank { null }
                _state.update {
                    it.copy(
                        renderJobId = jobId,
                        statusMessage = if (jobId != null) "Render started ($jobId)" else "Render queued",
                        errorMessage = null,
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = err.message ?: "Render failed") }
            }
        }
    }

    fun runQuickMix(context: Context) {
        val st = _state.value
        val doc = st.doc ?: return
        val dirPath = st.projectDir ?: return
        _state.update { it.copy(statusMessage = "Measuring loudness…") }
        scope.launch {
            val (plan, measuredCount) = withContext(Dispatchers.IO) {
                val clips = FilmAudioPlan.resolveClips(doc)
                val measured = LinkedHashMap<String, Double>()
                for (clip in clips) {
                    val file = if (clip.src.startsWith("/")) File(clip.src) else File(dirPath, clip.src)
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
                            measured[clip.clipId] = report.integratedLufs
                        }
                    }
                }
                FilmAudioPlan.computeAutoMixPlan(clips, measured) to measured.size
            }
            val ops = ArrayList<FilmOp>()
            for ((clipId, gain) in plan.clipGains) {
                ops.add(FilmOp.UpdateClipAttrs(clipId = clipId, volume = gain))
            }
            for (clipId in plan.duckClipIds) {
                ops.add(
                    FilmOp.SetOverride(
                        clipId = clipId,
                        override = app.pi.film.doc.FilmOverride(
                            audio = app.pi.film.doc.FilmAudioOverride(duck = plan.defaultDuckDb),
                        ),
                    ),
                )
            }
            if (ops.isEmpty()) {
                _state.update { it.copy(statusMessage = "Mix checked (no active audio clips)") }
            } else {
                applyUserOps(ops, "Auto-mix (${measuredCount} measured, -16 LUFS)")
            }
        }
    }

    private fun requestSettledFrame(filmSec: Double, immediate: Boolean) {
        settleFrameJob?.cancel()
        settleFrameJob = scope.launch {
            if (!immediate) delay(120L)
            val st = _state.value
            val doc = st.doc ?: return@launch
            val dirPath = st.projectDir ?: return@launch
            val activeClip = doc.tracks
                .filterNot { it.hidden || it.isCaptionTrack }
                .flatMap { it.clips }
                .firstOrNull { c ->
                    !c.disabled && c.kind == FilmClipKind.VIDEO &&
                        filmSec >= c.atSec &&
                        filmSec <= c.atSec + ((c.fragment.endSec ?: (c.fragment.startSec ?: 0.0) + 10.0) - (c.fragment.startSec ?: 0.0)) / c.speed.coerceAtLeast(0.1)
                } ?: return@launch

            val srcOffsetSec = (activeClip.fragment.startSec ?: 0.0) + (filmSec - activeClip.atSec) * activeClip.speed
            val bucketMs = (srcOffsetSec * 10.0).roundToLong() * 100L
            val cacheKey = "${activeClip.src}@$bucketMs"
            frameCache.get(cacheKey)?.let { hit ->
                _state.update { it.copy(scrubPreviewBitmap = hit) }
                refreshScopeIfNeeded(hit)
                return@launch
            }
            val bmp = withContext(Dispatchers.IO) {
                val file = if (activeClip.src.startsWith("/")) File(activeClip.src) else File(dirPath, activeClip.src)
                if (!file.isFile) return@withContext null
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    // Mobile optimization: decode crisp 960px thumbnail instead of full 4K ARGB_8888 (~16x less RAM).
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            bucketMs * 1000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            960,
                            540,
                        )
                    } else {
                        retriever.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }
            if (bmp != null) {
                frameCache.put(cacheKey, bmp)
                _state.update { it.copy(scrubPreviewBitmap = bmp) }
                refreshScopeIfNeeded(bmp)
            }
        }
    }

    private fun loadAllCues(dir: File, doc: FilmDoc): List<CaptionCue> {
        val out = ArrayList<CaptionCue>()
        for (track in doc.tracks) {
            val cap = track.captionTrack ?: continue
            val f = File(dir, cap.src)
            if (f.isFile) {
                out.addAll(FilmCaptions.parseVtt(f.readText(Charsets.UTF_8)).cues)
            }
        }
        return out
    }

    private data class LoadedProject(
        val doc: FilmDoc,
        val markers: List<FilmMarker>,
        val history: List<FilmHistoryEntry>,
        val durationSec: Double,
        val cues: List<CaptionCue>,
        val tierLabel: String = "M1",
        val webViewLayers: Int = 0,
        val warnings: List<String> = emptyList(),
    )
}
