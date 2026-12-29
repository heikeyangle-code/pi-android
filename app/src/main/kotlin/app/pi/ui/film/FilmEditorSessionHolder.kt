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

enum class FilmEditorTab { CUT, COLOR, CAPTIONS, CANVAS, HISTORY, EXPORT }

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
    val renderActive: Boolean = false,
    val renderProgress: Int = 0,
    val renderStage: String = "",
    val docIssues: List<String> = emptyList(),
    val executionTierLabel: String = "M1",
    val requiredWebViewLayers: Int = 0,
    val planWarnings: List<String> = emptyList(),
    val abLoopEnabled: Boolean = false,
    val waveforms: Map<String, FloatArray> = emptyMap(),
    val scopeData: app.pi.film.color.FilmScopeData? = null,
    val mediaDurationsSec: Map<String, Double> = emptyMap(),
    val clipThumbnails: Map<String, List<Bitmap>> = emptyMap(),
    val liveGradeOverride: FilmColorGrade? = null,
    val canvasBoard: app.pi.film.canvas.CanvasBoard? = null,
    val canvasRev: String = "",
    val canvasBoardId: String = app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD,
    val canvasBoards: List<org.json.JSONObject> = emptyList(),
) {
    val hasActiveProject: Boolean get() = projectDir != null && doc != null

    val selectedClip: FilmClip?
        get() = selectedClipId?.let { id -> doc?.findClip(id)?.second }

    fun clipDurationSec(clip: FilmClip): Double {
        val inSec = clip.fragment.startSec ?: 0.0
        val outSec = when {
            clip.fragment.endSec != null -> clip.fragment.endSec!!
            mediaDurationsSec[clip.src] != null -> mediaDurationsSec[clip.src]!!
            else -> inSec + 3.0
        }
        if (outSec <= inSec) return 0.05
        if (clip.speedCurve.size >= 2) {
            return app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, inSec, outSec).coerceAtLeast(0.05)
        }
        return ((outSec - inSec) / clip.speed.coerceAtLeast(0.1)).coerceAtLeast(0.05)
    }

    fun activeVideoClipAt(sec: Double): FilmClip? {
        val d = doc ?: return null
        for (track in d.tracks) {
            if (track.hidden || track.isCaptionTrack) continue
            for (clip in track.clips) {
                if (clip.disabled || clip.kind != FilmClipKind.VIDEO) continue
                val dur = clipDurationSec(clip)
                if (sec >= clip.atSec - 0.02 && sec <= clip.atSec + dur + 0.02) return clip
            }
        }
        return null
    }

    /** Active HTML page clips at [sec], bottom track first (top track last) for z-ordered overlay. */
    fun activePageClipsAt(sec: Double): List<Pair<app.pi.film.doc.FilmTrack, FilmClip>> {
        val d = doc ?: return emptyList()
        val out = ArrayList<Pair<app.pi.film.doc.FilmTrack, FilmClip>>()
        for (track in d.tracks.reversed()) {
            if (track.hidden || track.isCaptionTrack) continue
            for (clip in track.clips) {
                if (clip.disabled || clip.kind != FilmClipKind.PAGE) continue
                val dur = clipDurationSec(clip)
                if (sec >= clip.atSec - 0.001 && sec < clip.atSec + dur + 0.001) out.add(track to clip)
            }
        }
        return out
    }

    fun activePageClipAt(sec: Double): FilmClip? {
        val d = doc ?: return null
        for (track in d.tracks) {
            if (track.hidden || track.isCaptionTrack) continue
            for (clip in track.clips) {
                if (clip.disabled || clip.kind != FilmClipKind.PAGE) continue
                val dur = clipDurationSec(clip)
                if (sec >= clip.atSec && sec <= clip.atSec + dur) return clip
            }
        }
        return null
    }

    fun buildRef(): FilmRef {
        val stage = doc?.stage ?: app.pi.film.doc.FilmStage()
        return FilmRef(
            path = projectDir?.let { "${File(it).name}/${FilmProtocol.FILM_FILE}" } ?: FilmProtocol.FILM_FILE,
            startSec = rangeStartSec ?: playheadSec,
            endSec = rangeEndSec,
            boxX = selectedBox?.let { it.x * stage.width },
            boxY = selectedBox?.let { it.y * stage.height },
            boxW = selectedBox?.let { it.w * stage.width },
            boxH = selectedBox?.let { it.h * stage.height },
            clipId = selectedClipId,
        )
    }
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
    private var openProjectJob: Job? = null
    private var watchDebounceJob: Job? = null
    @Volatile
    private var watchedDirPath: String? = null
    @Suppress("DEPRECATION")
    private var filmFileObserver: android.os.FileObserver? = null

    fun clearCaches(aggressive: Boolean) {
        if (aggressive) {
            frameCache.evictAll()
            _state.update { it.copy(scrubPreviewBitmap = null, clipThumbnails = emptyMap()) }
        } else {
            frameCache.trimToSize(8 * 1024)
        }
    }

    private fun stopWatching() {
        watchDebounceJob?.cancel()
        watchDebounceJob = null
        runCatching { filmFileObserver?.stopWatching() }
        filmFileObserver = null
        watchedDirPath = null
    }

    @Suppress("DEPRECATION")
    private fun startWatching(dir: File) {
        val abs = dir.absolutePath
        if (watchedDirPath == abs && filmFileObserver != null) return
        stopWatching()
        watchedDirPath = abs
        val mask = android.os.FileObserver.CLOSE_WRITE or
            android.os.FileObserver.MOVED_TO or
            android.os.FileObserver.MODIFY
        val observer = object : android.os.FileObserver(abs, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || !path.equals(FilmProtocol.FILM_FILE, ignoreCase = true)) return
                watchDebounceJob?.cancel()
                watchDebounceJob = scope.launch {
                    delay(250L)
                    if (_state.value.projectDir == abs) {
                        openProject(abs, expand = _state.value.isExpanded, preservePosition = true)
                    }
                }
            }
        }
        runCatching {
            observer.startWatching()
            filmFileObserver = observer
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
            openProject(abs, expand = cur.isExpanded, preservePosition = true)
        } else if (!cur.isExpanded) {
            openProject(abs, expand = false, preservePosition = false)
        }
    }

    fun openProject(
        projectDir: String,
        initialRef: FilmRef? = null,
        expand: Boolean = true,
        preservePosition: Boolean = false,
    ) {
        val dir = File(projectDir)
        if (!dir.exists()) {
            _state.update { it.copy(errorMessage = "Project folder not found: $projectDir") }
            return
        }
        val abs = dir.absolutePath
        val cur = _state.value
        val switchingProject = cur.projectDir != abs
        val keepPos = preservePosition && !switchingProject && initialRef == null

        // Cancel any previous in-flight project load so rapid A -> B switches can never race.
        openProjectJob?.cancel()
        if (switchingProject) {
            stopPlayback()
            frameCache.evictAll()
            _state.update {
                FilmEditorUiState(
                    projectDir = abs,
                    projectName = dir.name.ifBlank { "Film" },
                    activeTab = it.activeTab,
                    isExpanded = expand,
                    isCollapsedToComposer = !expand,
                )
            }
        }

        openProjectJob = scope.launch {
            val loadedResult = withContext(Dispatchers.IO) {
                runCatching {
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
                    val durations = probeMediaDurations(dir, doc)
                    val markers = FilmSidecarStore.loadMarkers(dir)
                    val history = FilmHistoryStore(dir).list()
                    val plan = FilmCompiler.compile(doc, mediaDurationsSec = durations)
                    val cues = loadAllCues(dir, doc)
                    val canvasStore = app.pi.film.canvas.FilmCanvasStore(dir)
                    val canvasPair = runCatching { canvasStore.read(app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD) }.getOrNull()
                    val canvasBoards = runCatching { canvasStore.listBoards() }.getOrDefault(emptyList())
                    val issues = doc.issues
                        .filter { it.severity == app.pi.film.doc.FilmIssueSeverity.ERROR }
                        .map { i -> "L${i.line ?: 0}:${i.column ?: 0} ${i.message}" }
                    LoadedProject(doc, markers, history, plan.totalDurationSec, cues, plan.tier.name.substringBefore('_'), plan.requiredWebViewLayers, plan.warnings, durations, issues, canvasPair?.first, canvasPair?.second ?: "", canvasBoards)
                }
            }
            val loaded = loadedResult.getOrElse { err ->
                if (_state.value.projectDir == abs) {
                    _state.update { it.copy(errorMessage = "打开工程失败：${err.message ?: err.javaClass.simpleName}") }
                }
                return@launch
            }
            val latest = _state.value
            if (latest.projectDir != null && latest.projectDir != abs) return@launch

            val nextRev = loaded.doc.contentRev()
            if (keepPos && latest.rev == nextRev && latest.doc != null &&
                latest.markers == loaded.markers && latest.history == loaded.history) {
                // Identical film + sidecars (e.g. our own write triggered FileObserver) — skip redundant reload.
                return@launch
            }
            val targetTime = if (keepPos) {
                latest.playheadSec.coerceIn(0.0, loaded.durationSec.coerceAtLeast(0.1))
            } else {
                (initialRef?.startSec ?: 0.0).coerceIn(0.0, loaded.durationSec.coerceAtLeast(0.1))
            }
            val targetBox = if (keepPos) {
                latest.selectedBox
            } else if (initialRef?.hasBox == true) {
                FilmNormalizedBox(initialRef.boxX!!, initialRef.boxY!!, initialRef.boxW!!, initialRef.boxH!!)
            } else null
            val targetClip = when {
                initialRef?.clipId != null && loaded.doc.findClip(initialRef.clipId) != null -> initialRef.clipId
                keepPos && latest.selectedClipId != null && loaded.doc.findClip(latest.selectedClipId) != null -> latest.selectedClipId
                else -> loaded.doc.allClips().firstOrNull()?.id
            }

            _state.update {
                it.copy(
                    projectDir = abs,
                    projectName = dir.name.ifBlank { "Film" },
                    doc = loaded.doc,
                    rev = nextRev,
                    durationSec = loaded.durationSec,
                    playheadSec = targetTime,
                    rangeStartSec = if (keepPos) it.rangeStartSec else initialRef?.startSec,
                    rangeEndSec = if (keepPos) it.rangeEndSec else initialRef?.endSec,
                    selectedBox = targetBox,
                    selectedClipId = targetClip,
                    markers = loaded.markers,
                    history = loaded.history,
                    cues = loaded.cues,
                    executionTierLabel = loaded.tierLabel,
                    requiredWebViewLayers = loaded.webViewLayers,
                    planWarnings = loaded.warnings,
                    mediaDurationsSec = loaded.durations,
                    docIssues = loaded.issues,
                    canvasBoard = loaded.canvas,
                    canvasRev = loaded.canvasRev,
                    canvasBoards = loaded.canvasBoards,
                    isExpanded = expand,
                    isCollapsedToComposer = !expand,
                    errorMessage = if (loaded.issues.isNotEmpty()) {
                        "film.html: ${loaded.issues.first()}" + (if (loaded.issues.size > 1) " (+${loaded.issues.size - 1})" else "")
                    } else null,
                    statusMessage = if (keepPos) "Synced film.html" else null,
                )
            }
            startWatching(dir)
            requestSettledFrame(targetTime, immediate = true)
            refreshWaveforms(abs, loaded.doc)
            refreshClipThumbnails(abs, loaded.doc)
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

    /** Opens active project, latest film.html project under filesDir/film-projects, or creates a clean one. */
    fun openOrCreateDefault(context: Context) {
        if (_state.value.hasActiveProject) {
            expandFromComposer()
            return
        }
        val root = File(context.applicationContext.filesDir, "film-projects").apply { mkdirs() }
        val existing = root.listFiles()
            ?.filter { it.isDirectory && File(it, FilmProtocol.FILM_FILE).isFile }
            ?.maxByOrNull { File(it, FilmProtocol.FILM_FILE).lastModified() }
        val target = existing ?: File(root, "untitled").apply { mkdirs() }
        openProject(target.absolutePath, expand = true)
    }

    fun closeProject() {
        openProjectJob?.cancel()
        openProjectJob = null
        stopWatching()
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
            FilmOp.SetOverride(
                clipId = clip.id,
                override = app.pi.film.doc.FilmOverride(audio = next),
                replaceAudio = true,
            ),
            "Audio DSP updated",
        )
    }

    fun clearRefOverlay() {
        _state.update { it.copy(selectedBox = null, rangeStartSec = null, rangeEndSec = null, abLoopEnabled = false) }
    }

    fun refreshCanvas(board: String = _state.value.canvasBoardId) {
        val dirPath = _state.value.projectDir ?: return
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val store = app.pi.film.canvas.FilmCanvasStore(File(dirPath))
                        val (canvas, rev) = store.read(board)
                        Triple(canvas, rev, store.listBoards())
                    }
                }
            }
            res.onSuccess { (canvas, rev, boards) ->
                _state.update { it.copy(canvasBoard = canvas, canvasRev = rev, canvasBoardId = board, canvasBoards = boards) }
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = "画布读取失败：${err.message ?: err.javaClass.simpleName}") }
            }
        }
    }

    fun applyCanvasOps(steps: List<org.json.JSONObject>, label: String) {
        val dirPath = _state.value.projectDir ?: return
        val board = _state.value.canvasBoardId
        val base = _state.value.canvasRev
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val store = app.pi.film.canvas.FilmCanvasStore(File(dirPath))
                        val applied = store.apply(board, org.json.JSONArray().apply { for (s in steps) put(s) }, base, "director-console")
                        val (canvas, rev) = store.read(board)
                        applied to Pair(canvas, rev)
                    }
                }
            }
            res.onSuccess { (applied, pair) ->
                if (applied.optBoolean("stale", false)) {
                    _state.update { it.copy(canvasBoard = pair.first, canvasRev = pair.second, errorMessage = "画布已被修改，已刷新，请重试") }
                } else {
                    _state.update {
                        it.copy(
                            canvasBoard = pair.first,
                            canvasRev = pair.second,
                            statusMessage = label,
                            errorMessage = null,
                        )
                    }
                }
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = "画布操作失败：${err.message ?: err.javaClass.simpleName}") }
            }
        }
    }

    fun addCanvasNote(text: String) {
        if (text.isBlank()) return
        val steps = listOf(
            org.json.JSONObject().put("op", "add").put("kind", "note").put("text", text.trim()),
        )
        applyCanvasOps(steps, "Add note")
    }

    fun removeCanvasNode(id: String) {
        applyCanvasOps(listOf(org.json.JSONObject().put("op", "remove").put("id", id)), "Remove node")
    }

    fun importMediaToCanvas(context: Context, uris: List<android.net.Uri>) {
        val dirPath = _state.value.projectDir ?: return
        if (uris.isEmpty()) return
        scope.launch {
            val copied = withContext(Dispatchers.IO) {
                val mediaDir = File(dirPath, "media").apply { mkdirs() }
                val out = ArrayList<String>()
                for (uri in uris) {
                    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
                    val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                        ?: when {
                            mime.startsWith("video/") -> "mp4"
                            mime.startsWith("audio/") -> "m4a"
                            else -> "jpg"
                        }
                    val fileName = "canvas_${System.currentTimeMillis().toString(36)}_${UUID.randomUUID().toString().take(4)}.$ext"
                    val target = File(mediaDir, fileName)
                    val ok = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        } != null
                    }.getOrDefault(false)
                    if (ok && target.isFile) out.add("media/$fileName")
                }
                out
            }
            if (copied.isEmpty()) {
                _state.update { it.copy(errorMessage = "导入画布失败：未能读取文件") }
                return@launch
            }
            val dir = File(dirPath)
            val board = _state.value.canvasBoardId
            val base = _state.value.canvasRev
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val store = app.pi.film.canvas.FilmCanvasStore(dir)
                        val applied = store.addFiles(board, copied)
                        val (canvas, rev) = store.read(board)
                        applied to Pair(canvas, rev)
                    }
                }
            }
            res.onSuccess { (_, pair) ->
                _state.update { it.copy(canvasBoard = pair.first, canvasRev = pair.second, statusMessage = "Added ${copied.size} file(s) to canvas", errorMessage = null) }
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = "画布添加失败：${err.message ?: err.javaClass.simpleName}") }
            }
        }
    }

    /** Sends project files (in order) onto the timeline as new clips (used by storyboard → timeline). */
    fun sendCanvasToTimeline(paths: List<String>? = null, board: String = _state.value.canvasBoardId) {
        val dirPath = _state.value.projectDir ?: return
        if (_state.value.doc == null) return
        scope.launch {
            val relPaths = paths ?: withContext(Dispatchers.IO) {
                runCatching {
                    app.pi.film.canvas.FilmCanvasStore(File(dirPath)).orderedPaths(board, null)
                }.getOrDefault(emptyList())
            }
            if (relPaths.isEmpty()) {
                _state.update { it.copy(errorMessage = "分镜里没有可送到时间轴的素材") }
                return@launch
            }
            val dir = File(dirPath)
            val kinds = HashMap<String, String>()
            val durations = HashMap<String, Double>()
            withContext(Dispatchers.IO) {
                val mmr = MediaMetadataRetriever()
                try {
                    for (rel in relPaths) {
                        val f = File(dir, rel)
                        if (!f.isFile) continue
                        val ext = f.extension.lowercase()
                        val kind = when (ext) {
                            "mp4", "mov", "m4v", "webm", "mkv", "3gp" -> "video"
                            "mp3", "m4a", "wav", "aac", "ogg", "opus", "flac" -> "audio"
                            else -> "image"
                        }
                        kinds[rel] = kind
                        if (kind != "image") {
                            durations[rel] = runCatching {
                                mmr.setDataSource(f.absolutePath)
                                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    ?.toLongOrNull()?.takeIf { it > 0L }?.div(1000.0)
                            }.getOrNull() ?: 5.0
                        }
                    }
                } finally {
                    runCatching { mmr.release() }
                }
            }
            if (durations.isNotEmpty()) {
                _state.update { it.copy(mediaDurationsSec = it.mediaDurationsSec + durations) }
            }
            applyUserOpsComputed("Canvas → timeline (${relPaths.size})") { doc, _, _ ->
                val durMap = _state.value.mediaDurationsSec
                val ops = ArrayList<FilmOp>()
                var visualTrack = doc.tracks.indexOfFirst { t ->
                    !t.isCaptionTrack && t.clips.isNotEmpty() && t.clips.all { it.kind != FilmClipKind.SOUND && it.kind != FilmClipKind.PAGE }
                }
                var audioTrack = doc.tracks.indexOfFirst { t ->
                    !t.isCaptionTrack && t.clips.isNotEmpty() && t.clips.all { it.kind == FilmClipKind.SOUND }
                }
                var nextNew = doc.tracks.size
                if (visualTrack < 0) visualTrack = nextNew++
                if (audioTrack < 0) audioTrack = nextNew++
                fun trackEnd(idx: Int): Double {
                    val t = doc.tracks.getOrNull(idx) ?: return 0.0
                    return t.clips.maxOfOrNull { c ->
                        val inSec = c.fragment.startSec ?: 0.0
                        val outSec = c.fragment.endSec ?: durMap[c.src] ?: (inSec + 3.0)
                        val dur = if (c.speedCurve.size >= 2) {
                            app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(c.speedCurve, inSec, outSec)
                        } else {
                            (outSec - inSec) / c.speed.coerceAtLeast(0.1)
                        }
                        c.atSec + dur.coerceAtLeast(0.05)
                    } ?: 0.0
                }
                var visualCursor = trackEnd(visualTrack)
                var audioCursor = trackEnd(audioTrack)
                val existingIds = doc.allClips().map { it.id }.toMutableSet()
                for (rel in relPaths) {
                    if (!File(dir, rel).isFile) continue
                    val kindStr = kinds[rel] ?: "video"
                    val clipKind = when (kindStr) {
                        "image" -> FilmClipKind.STILL
                        "audio" -> FilmClipKind.SOUND
                        else -> FilmClipKind.VIDEO
                    }
                    var id = "clip_${UUID.randomUUID().toString().take(6)}"
                    while (!existingIds.add(id)) id = "clip_${UUID.randomUUID().toString().take(6)}"
                    val clipDur = if (clipKind == FilmClipKind.STILL) 3.0 else (durations[rel] ?: 5.0).coerceAtLeast(0.2)
                    val clip = FilmClip(
                        id = id,
                        kind = clipKind,
                        src = rel,
                        fragment = MediaFragment(0.0, clipDur),
                        atSec = if (clipKind == FilmClipKind.SOUND) audioCursor else visualCursor,
                    )
                    if (clipKind == FilmClipKind.SOUND) {
                        ops.add(FilmOp.AddClip(audioTrack, clip, ensureTrack = true))
                        audioCursor += clipDur
                    } else {
                        ops.add(FilmOp.AddClip(visualTrack, clip, ensureTrack = true))
                        visualCursor += clipDur
                    }
                }
                ops
            }
        }
    }

    fun clearStatus() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun setErrorMessage(message: String?) {
        _state.update { it.copy(errorMessage = message) }
    }

    /** Progressive 3-tier scrub: instant playhead update; ExoPlayer renders live frames and fallback retriever settles when paused. */
    fun seekTo(sec: Double, dragging: Boolean) {
        val dur = _state.value.durationSec.coerceAtLeast(0.1)
        val clamped = sec.coerceIn(0.0, dur)
        _state.update { it.copy(playheadSec = clamped, isScrubbing = dragging) }
        if (!dragging && !_state.value.isPlaying) {
            requestSettledFrame(clamped, immediate = true)
        }
    }

    /** Called by the real Media3 ExoPlayer clock inside `ScreeningCanvas` (or HTML/still clock when no video is active). */
    fun setPlayheadFromPlayer(sec: Double) {
        val cur = _state.value
        val dur = cur.durationSec.coerceAtLeast(0.1)
        val rStart = cur.rangeStartSec
        val rEnd = cur.rangeEndSec
        val loopOn = cur.abLoopEnabled && rStart != null && rEnd != null && rEnd > rStart
        if (loopOn) {
            val endAt = rEnd.coerceAtMost(dur)
            val startAt = rStart.coerceIn(0.0, endAt)
            if (sec >= endAt - 0.03) {
                _state.update { it.copy(playheadSec = startAt) }
                return
            }
        } else if (sec >= dur - 0.03) {
            _state.update { it.copy(playheadSec = dur, isPlaying = false) }
            requestSettledFrame(dur, immediate = true)
            return
        }
        _state.update { it.copy(playheadSec = sec.coerceIn(0.0, dur)) }
    }

    fun setLiveGradeOverride(grade: FilmColorGrade?) {
        _state.update { it.copy(liveGradeOverride = grade) }
    }

    fun toggleSelectedTreat(stabilize: Boolean? = null, deflicker: Boolean? = null) {
        val clip = _state.value.selectedClip ?: return
        val parts = clip.style.orEmpty()
            .split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        fun setProp(name: String, enabled: Boolean) {
            parts.removeAll { it.startsWith("$name:", ignoreCase = true) }
            if (enabled) {
                val value = when (name) {
                    "--of-stabilize" -> "50"
                    "--of-deflicker" -> "on"
                    "--of-denoise" -> "50"
                    else -> "50"
                }
                parts.add("$name: $value")
            }
        }
        stabilize?.let { setProp("--of-stabilize", it) }
        deflicker?.let { setProp("--of-deflicker", it) }
        val label = when {
            stabilize != null -> if (stabilize) "Enable stabilize" else "Disable stabilize"
            deflicker != null -> if (deflicker) "Enable deflicker" else "Disable deflicker"
            else -> "Update treatment"
        }
        applyUserOp(FilmOp.UpdateClipAttrs(clipId = clip.id, style = parts.joinToString("; ")), label)
    }

    fun togglePlayback() {
        if (_state.value.isPlaying) {
            stopPlayback()
            return
        }
        val st = _state.value
        val dur = st.durationSec
        if (dur <= 0.1) return
        val rStart = st.rangeStartSec
        val rEnd = st.rangeEndSec
        val loopOn = st.abLoopEnabled && rStart != null && rEnd != null && rEnd > rStart
        val initPlayhead = when {
            loopOn && st.playheadSec !in rStart..rEnd -> rStart.coerceIn(0.0, dur)
            st.playheadSec >= dur - 0.15 -> 0.0
            else -> st.playheadSec
        }
        _state.update { it.copy(isPlaying = true, playheadSec = initPlayhead, isScrubbing = false) }
    }

    fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        val t = _state.value.playheadSec
        _state.update { it.copy(isPlaying = false) }
        requestSettledFrame(t, immediate = true)
    }

    fun applyUserOp(op: FilmOp, label: String = op.opName) {
        applyUserOps(listOf(op), label)
    }

    fun applyUserOps(ops: List<FilmOp>, label: String) {
        applyUserOpsComputed(label) { _, _, _ -> ops }
    }

    /**
     * Applies ops computed from the latest on-disk document under the process-wide
     * [app.pi.film.doc.FilmFileLock] so UI edits and agent `film apply` calls never clobber each other.
     */
    fun applyUserOpsComputed(
        label: String,
        compute: (FilmDoc, List<FilmMarker>, app.pi.film.doc.FilmAiState) -> List<FilmOp>,
    ) {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        if (st.doc == null) return
        scope.launch {
            val dir = File(dirPath)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val filmFile = File(dir, FilmProtocol.FILM_FILE)
                        // Always apply user edits on top of the latest on-disk film.html so an Agent
                        // edit to other clips is never clobbered by a stale UI snapshot.
                        val diskDoc = if (filmFile.isFile) {
                            runCatching { FilmDocParser.parse(filmFile.readText(Charsets.UTF_8)) }.getOrNull()
                        } else null
                        val baseDoc = diskDoc ?: st.doc
                        val markers = FilmSidecarStore.loadMarkers(dir)
                        val ai = FilmSidecarStore.loadAiState(dir)
                        val ops = compute(baseDoc, markers, ai)
                        if (ops.isEmpty()) {
                            ApplyOutcome(null, st.history, null, loadAllCues(dir, baseDoc))
                        } else {
                            val res = FilmOpEngine.applyBatch(
                                doc = baseDoc,
                                ops = ops,
                                actor = FilmOpActor.USER,
                                markers = markers,
                                aiState = ai,
                            )
                            if (res.ok) {
                                val diff = FilmDiff.diff(baseDoc, res.doc)
                                FilmHistoryStore(dir).record(
                                    filmHtml = baseDoc.rawHtml,
                                    actor = "user",
                                    label = "Before: $label",
                                    affectedClipIds = res.affectedClipIds,
                                    summary = diff.changes.joinToString("; ") { it.summary }.take(180),
                                    markersJson = FilmSidecarStore.encodeMarkers(markers),
                                    aiJson = FilmSidecarStore.encodeAiState(ai),
                                )
                                writeAtomic(filmFile, res.doc.rawHtml)
                                FilmSidecarStore.saveMarkers(dir, res.markers)
                                FilmSidecarStore.saveAiState(dir, res.aiState)
                                val hist = FilmHistoryStore(dir).list()
                                val durations = _state.value.mediaDurationsSec
                                val plan = FilmCompiler.compile(res.doc, mediaDurationsSec = durations)
                                ApplyOutcome(res, hist, plan, loadAllCues(dir, res.doc))
                            } else {
                                ApplyOutcome(res, st.history, null, st.cues)
                            }
                        }
                    }
                }
            }
            val outcome = result.getOrElse { err ->
                _state.update { it.copy(errorMessage = "编辑失败：${err.message ?: err.javaClass.simpleName}") }
                return@launch
            }
            val res = outcome.res ?: return@launch
            val hist = outcome.history
            val plan = outcome.plan
            if (res.ok && plan != null) {
                val issues = res.doc.issues
                    .filter { it.severity == app.pi.film.doc.FilmIssueSeverity.ERROR }
                    .map { i -> "L${i.line ?: 0}:${i.column ?: 0} ${i.message}" }
                val prevCount = st.doc?.allClips()?.size ?: 0
                val addedClips = res.doc.allClips().size > prevCount
                _state.update {
                    it.copy(
                        doc = res.doc,
                        rev = res.rev,
                        durationSec = plan.totalDurationSec,
                        markers = res.markers,
                        history = hist,
                        cues = outcome.cues,
                        docIssues = issues,
                        executionTierLabel = plan.tier.name.substringBefore('_'),
                        requiredWebViewLayers = plan.requiredWebViewLayers,
                        planWarnings = plan.warnings,
                        statusMessage = label,
                        errorMessage = null,
                    )
                }
                if (addedClips) {
                    refreshWaveforms(dirPath, res.doc)
                    refreshClipThumbnails(dirPath, res.doc)
                }
                requestSettledFrame(_state.value.playheadSec, immediate = true)
            } else {
                _state.update {
                    it.copy(
                        errorMessage = res.error?.message ?: "Edit failed",
                        liveGradeOverride = null,
                    )
                }
            }
        }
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

    /** Trim-in by a film-time delta, exact for speed curves (uses upstream speed-curve math). */
    fun computeTrimIn(clip: FilmClip, deltaFilmSec: Double, mediaDurations: Map<String, Double>): Pair<Double, Double>? {
        val inBase = clip.fragment.startSec ?: 0.0
        val outSec = clip.fragment.endSec ?: mediaDurations[clip.src] ?: (inBase + 3.0)
        if (clip.speedCurve.size >= 2) {
            if (deltaFilmSec >= 0.0) {
                val srcOff = app.pi.film.audio.SpeedCurveMath.filmOffsetToSource(
                    deltaFilmSec, inBase, outSec, clip.speed, clip.speedCurve,
                ).coerceAtMost((outSec - inBase - 0.05).coerceAtLeast(0.0))
                return (inBase + srcOff) to (clip.atSec + deltaFilmSec).coerceAtLeast(0.0)
            }
            val sp = app.pi.film.audio.SpeedCurveMath.speedAtSource(clip.speedCurve, inBase, clip.speed)
                .coerceAtLeast(0.05)
            val newIn = (inBase - (-deltaFilmSec) * sp).coerceAtLeast(0.0)
            val extFilm = app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, newIn, inBase)
            return newIn to (clip.atSec - extFilm).coerceAtLeast(0.0)
        }
        val speed = clip.speed.coerceAtLeast(0.1)
        val d = deltaFilmSec.coerceAtLeast(-kotlin.math.min(inBase / speed, clip.atSec))
        return (inBase + d * speed).coerceAtLeast(0.0) to (clip.atSec + d).coerceAtLeast(0.0)
    }

    /** Trim-out by a film-time delta, exact for speed curves. */
    fun computeTrimOut(clip: FilmClip, deltaFilmSec: Double, mediaDurations: Map<String, Double>): Double {
        val inBase = clip.fragment.startSec ?: 0.0
        val outSec = clip.fragment.endSec ?: mediaDurations[clip.src] ?: (inBase + 3.0)
        val baseFilmDur = if (clip.speedCurve.size >= 2) {
            app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, inBase, outSec)
        } else {
            (outSec - inBase) / clip.speed.coerceAtLeast(0.1)
        }
        val targetFilmDur = (baseFilmDur + deltaFilmSec).coerceAtLeast(0.05)
        if (clip.speedCurve.size >= 2) {
            return if (targetFilmDur <= baseFilmDur) {
                val srcOff = app.pi.film.audio.SpeedCurveMath.filmOffsetToSource(
                    targetFilmDur, inBase, outSec, clip.speed, clip.speedCurve,
                )
                (inBase + srcOff).coerceAtLeast(inBase + 0.05)
            } else {
                val sp = app.pi.film.audio.SpeedCurveMath.speedAtSource(clip.speedCurve, outSec, clip.speed)
                    .coerceAtLeast(0.05)
                outSec + (targetFilmDur - baseFilmDur) * sp
            }
        }
        val speed = clip.speed.coerceAtLeast(0.1)
        return (outSec + deltaFilmSec * speed).coerceAtLeast(inBase + 0.05)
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

    fun duplicateClip(clipId: String) {
        val st = _state.value
        val doc = st.doc ?: return
        val (track, clip) = doc.findClip(clipId) ?: return
        val existing = doc.allClips().map { it.id }.toSet()
        var idx = 2
        while ("${clip.id}-copy$idx" in existing || "${clip.id}-copy$idx" == clip.id) idx++
        val newId = "${clip.id}-copy$idx"
        val trackEnd = track.clips.maxOfOrNull { it.atSec + st.clipDurationSec(it) } ?: 0.0
        val copy = clip.copy(
            id = newId,
            atSec = maxOf(trackEnd, clip.atSec + st.clipDurationSec(clip)),
            span = null,
            rawSrcAttr = null,
        )
        applyUserOp(FilmOp.AddClip(track.index, copy), "Duplicate ${clip.id}")
    }

    fun deleteTrack(trackIndex: Int) {
        applyUserOp(FilmOp.RemoveTrack(trackIndex), "Remove track $trackIndex")
    }

    fun moveTrack(trackIndex: Int, delta: Int) {
        val st = _state.value
        val count = st.doc?.tracks?.size ?: return
        val target = (trackIndex + delta).coerceIn(0, count - 1)
        if (target == trackIndex) return
        applyUserOp(FilmOp.ReorderTracks(trackIndex, target), "Move track $trackIndex")
    }

    fun addCaptionTrack() {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        if (doc.tracks.any { it.captionTrack != null }) return
        scope.launch {
            val rel = "captions/subtitles.vtt"
            withContext(Dispatchers.IO) {
                val f = File(dirPath, rel)
                if (!f.isFile) {
                    f.parentFile?.mkdirs()
                    writeAtomic(f, "WEBVTT\n\n00:00:00.000 --> 00:00:02.000\n字幕\n")
                }
            }
            applyUserOp(
                FilmOp.SetCaptionTrack(
                    trackIndex = null,
                    captionTrack = app.pi.film.doc.FilmCaptionTrack(src = rel, kind = "captions", label = "字幕"),
                ),
                "Add caption track",
            )
        }
    }

    fun splitSelectedAtPlayhead() {
        val st = _state.value
        val clip = st.selectedClip
        if (clip == null) {
            _state.update { it.copy(errorMessage = "先选中一个片段再分割") }
            return
        }
        val t = st.playheadSec
        val dur = st.clipDurationSec(clip)
        if (t <= clip.atSec + 0.05 || t >= clip.atSec + dur - 0.05) {
            _state.update { it.copy(errorMessage = "播放头不在所选片段内（${clip.id}）") }
            return
        }
        applyUserOp(FilmOp.SplitClip(clip.id, t), "Split clip")
    }

    fun toggleSelectedClipLock() {
        val clip = _state.value.selectedClip ?: return
        val locked = clip.overrides.firstOrNull { it.isClipLevel }?.lock == true
        applyUserOp(
            FilmOp.SetOverride(
                clipId = clip.id,
                override = app.pi.film.doc.FilmOverride(lock = !locked),
            ),
            if (locked) "Unlock clip" else "Lock clip",
        )
    }

    fun removeMarker(id: String) {
        applyUserOp(FilmOp.RemoveMarker(id), "Remove marker")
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
        stopPlayback()
        frameCache.evictAll()
        scope.launch {
            val restoredResult = withContext(Dispatchers.IO) {
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val dir = File(dirPath)
                        val doc = FilmHistoryStore(dir).restore(entryId) ?: return@synchronized null
                        val markers = FilmSidecarStore.loadMarkers(dir)
                        val hist = FilmHistoryStore(dir).list()
                        val durations = probeMediaDurations(dir, doc)
                        val plan = FilmCompiler.compile(doc, mediaDurationsSec = durations)
                        Triple(doc, markers to hist, plan)
                    }
                }
            }
            val restored = restoredResult.getOrElse { err ->
                _state.update { it.copy(errorMessage = "恢复失败：${err.message ?: err.javaClass.simpleName}") }
                return@launch
            } ?: return@launch
            val plan = restored.third
            val issues = restored.first.issues
                .filter { it.severity == app.pi.film.doc.FilmIssueSeverity.ERROR }
                .map { i -> "L${i.line ?: 0}:${i.column ?: 0} ${i.message}" }
            _state.update {
                it.copy(
                    doc = restored.first,
                    rev = restored.first.contentRev(),
                    markers = restored.second.first,
                    history = restored.second.second,
                    durationSec = plan.totalDurationSec,
                    docIssues = issues,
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

    fun importMediaUris(context: Context, uris: List<android.net.Uri>) {
        val st = _state.value
        val dirPath = st.projectDir ?: return
        if (uris.isEmpty() || st.doc == null) return
        scope.launch {
            val copied = withContext(Dispatchers.IO) {
                val mediaDir = File(dirPath, "media").apply { mkdirs() }
                data class Imported(val rel: String, val kind: String, val durationSec: Double?)
                val out = ArrayList<Imported>()
                val mmr = MediaMetadataRetriever()
                try {
                    for (uri in uris) {
                        val mime = context.contentResolver.getType(uri).orEmpty().lowercase().let { m ->
                            if (m.isNotBlank()) m else {
                                val name = runCatching {
                                    context.contentResolver.query(
                                        uri,
                                        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                        null,
                                        null,
                                        null,
                                    )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                                }.getOrNull().orEmpty()
                                android.webkit.MimeTypeMap.getSingleton()
                                    .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                                    .orEmpty()
                            }
                        }
                        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                            ?: when {
                                mime.startsWith("video/") -> "mp4"
                                mime.startsWith("audio/") -> "m4a"
                                else -> "jpg"
                            }
                        val fileName = "import_${System.currentTimeMillis().toString(36)}_${UUID.randomUUID().toString().take(4)}.$ext"
                        val target = File(mediaDir, fileName)
                        val ok = runCatching {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                target.outputStream().use { output -> input.copyTo(output) }
                            } != null
                        }.getOrDefault(false)
                        if (!ok || !target.isFile) continue
                        val kind = when {
                            mime.startsWith("audio/") -> "audio"
                            mime.startsWith("image/") -> "image"
                            mime.startsWith("video/") -> "video"
                            else -> "video"
                        }
                        var dur: Double? = null
                        if (kind != "image") {
                            dur = runCatching {
                                mmr.setDataSource(target.absolutePath)
                                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    ?.toLongOrNull()?.takeIf { it > 0L }?.div(1000.0)
                            }.getOrNull()
                        }
                        val rel = "media/$fileName"
                        out.add(Imported(rel, kind, dur))
                    }
                } finally {
                    runCatching { mmr.release() }
                }
                out
            }
            if (copied.isEmpty()) {
                _state.update { it.copy(errorMessage = "导入失败：未能读取所选文件") }
                return@launch
            }
            val probedDurations = copied.mapNotNull { c -> c.durationSec?.let { c.rel to it } }.toMap()
            if (probedDurations.isNotEmpty()) {
                _state.update { it.copy(mediaDurationsSec = it.mediaDurationsSec + probedDurations) }
            }
            applyUserOpsComputed("Import ${copied.size} file(s)") { doc, _, _ ->
                val durMap = _state.value.mediaDurationsSec
                val ops = ArrayList<FilmOp>()
                var visualTrack = doc.tracks.indexOfFirst { t ->
                    !t.isCaptionTrack && t.clips.isNotEmpty() && t.clips.all { it.kind != FilmClipKind.SOUND && it.kind != FilmClipKind.PAGE }
                }
                var audioTrack = doc.tracks.indexOfFirst { t ->
                    !t.isCaptionTrack && t.clips.isNotEmpty() && t.clips.all { it.kind == FilmClipKind.SOUND }
                }
                var nextNew = doc.tracks.size
                if (visualTrack < 0) visualTrack = nextNew++
                if (audioTrack < 0) audioTrack = nextNew++
                fun trackEnd(idx: Int): Double {
                    val t = doc.tracks.getOrNull(idx) ?: return 0.0
                    return t.clips.maxOfOrNull { c ->
                        val inSec = c.fragment.startSec ?: 0.0
                        val outSec = c.fragment.endSec ?: durMap[c.src] ?: (inSec + 3.0)
                        val dur = if (c.speedCurve.size >= 2) {
                            app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(c.speedCurve, inSec, outSec)
                        } else {
                            (outSec - inSec) / c.speed.coerceAtLeast(0.1)
                        }
                        c.atSec + dur.coerceAtLeast(0.05)
                    } ?: 0.0
                }
                var visualCursor = trackEnd(visualTrack)
                var audioCursor = trackEnd(audioTrack)
                val existingIds = doc.allClips().map { it.id }.toMutableSet()
                for (c in copied) {
                    val clipKind = when (c.kind) {
                        "image" -> FilmClipKind.STILL
                        "audio" -> FilmClipKind.SOUND
                        else -> FilmClipKind.VIDEO
                    }
                    var id = "clip_${UUID.randomUUID().toString().take(6)}"
                    while (!existingIds.add(id)) id = "clip_${UUID.randomUUID().toString().take(6)}"
                    val clipDur = if (clipKind == FilmClipKind.STILL) 3.0 else (c.durationSec ?: 5.0).coerceAtLeast(0.2)
                    val clip = FilmClip(
                        id = id,
                        kind = clipKind,
                        src = c.rel,
                        fragment = MediaFragment(0.0, clipDur),
                        atSec = if (clipKind == FilmClipKind.SOUND) audioCursor else visualCursor,
                    )
                    if (clipKind == FilmClipKind.SOUND) {
                        ops.add(FilmOp.AddClip(audioTrack, clip, ensureTrack = true))
                        audioCursor += clipDur
                    } else {
                        ops.add(FilmOp.AddClip(visualTrack, clip, ensureTrack = true))
                        visualCursor += clipDur
                    }
                }
                ops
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
                runCatching {
                    synchronized(app.pi.film.doc.FilmFileLock.lock) {
                        val dir = File(dirPath)
                        var remaining = index
                        for (track in doc.tracks) {
                            val cap = track.captionTrack ?: continue
                            val f = File(dir, cap.src)
                            if (!f.isFile) continue
                            val existingDoc = FilmCaptions.parseVtt(f.readText(Charsets.UTF_8))
                            if (remaining in existingDoc.cues.indices) {
                                val local = existingDoc.cues.toMutableList()
                                local[remaining] = local[remaining].copy(text = newText)
                                writeAtomic(f, FilmCaptions.formatVtt(existingDoc.copy(cues = local)))
                                return@synchronized
                            }
                            remaining -= existingDoc.cues.size
                        }
                    }
                }.onFailure { err ->
                    _state.update { it.copy(errorMessage = "字幕保存失败：${err.message ?: err.javaClass.simpleName}") }
                }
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
                    "xmeml", "xml", "premiere", "resolve", "davinci" -> {
                        val f = File(outDir, "${st.projectName}.xml")
                        f.writeText(FilmExporters.exportXmeml(doc, st.projectName, 30, File(dirPath)), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "fcpxml" -> {
                        val f = File(outDir, "${st.projectName}.fcpxml")
                        f.writeText(FilmExporters.exportFcpxml(doc, st.projectName, 30, File(dirPath)), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "otio" -> {
                        val f = File(outDir, "${st.projectName}.otio")
                        f.writeText(FilmExporters.exportOtio(doc, st.projectName, 30, File(dirPath)), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "jianying" -> {
                        val d = File(outDir, "${st.projectName}_jianying").apply { mkdirs() }
                        val (c, m) = FilmExporters.exportJianyingDraft(doc, st.projectName, 30, File(dirPath))
                        val f1 = File(d, "draft_content.json").apply { writeText(c, Charsets.UTF_8) }
                        val f1Mac = File(d, "draft_info.json").apply { writeText(c, Charsets.UTF_8) }
                        val f2 = File(d, "draft_meta_info.json").apply { writeText(m, Charsets.UTF_8) }
                        listOf(f1.absolutePath, f1Mac.absolutePath, f2.absolutePath)
                    }
                    "srt" -> {
                        val f = File(outDir, "${st.projectName}.srt")
                        f.writeText(FilmExporters.exportSrt(st.cues), Charsets.UTF_8)
                        listOf(f.absolutePath)
                    }
                    "vtt" -> {
                        val f = File(outDir, "${st.projectName}.vtt")
                        f.writeText(FilmExporters.exportVtt(st.cues), Charsets.UTF_8)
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
        if (st.renderActive) return
        val dirPath = st.projectDir ?: return
        val doc = st.doc ?: return
        _state.update { it.copy(renderActive = true, renderProgress = 0, renderStage = "queued", errorMessage = null, statusMessage = "Render starting…") }
        scope.launch {
            val started = runCatching {
                withContext(Dispatchers.IO) {
                    val plan = FilmCompiler.compile(doc, mediaDurationsSec = st.mediaDurationsSec)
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
            }.getOrElse { err ->
                _state.update {
                    it.copy(
                        renderActive = false,
                        renderProgress = 0,
                        renderStage = "",
                        errorMessage = "Render failed: ${err.message ?: err.javaClass.simpleName}",
                        statusMessage = null,
                    )
                }
                return@launch
            }
            val jobId = started.optString("jobId", "").ifBlank { null }
            if (jobId == null) {
                val directPath = started.optString("hostPath", "").ifBlank { started.optString("path", "") }.ifBlank { null }
                _state.update {
                    it.copy(
                        renderActive = false,
                        renderProgress = 100,
                        renderStage = "completed",
                        renderJobId = null,
                        lastExportPaths = directPath?.let { p -> listOf(p) } ?: it.lastExportPaths,
                        statusMessage = directPath?.let { p -> "Rendered: $p" } ?: "Render queued",
                        errorMessage = null,
                    )
                }
                return@launch
            }
            _state.update { it.copy(renderJobId = jobId, statusMessage = "Render started ($jobId)") }
            while (true) {
                delay(500L)
                val job = app.pi.bridge.MediaJobManager.get(jobId) ?: break
                when (job.status) {
                    app.pi.bridge.MediaJobManager.Status.COMPLETED -> {
                        val out = job.output
                        val outPath = out?.optString("hostPath", "")?.ifBlank { out.optString("path", "") }?.ifBlank { null }
                        val bytes = out?.optLong("bytes", 0L) ?: 0L
                        _state.update {
                            it.copy(
                                renderActive = false,
                                renderProgress = 100,
                                renderStage = "completed",
                                renderJobId = null,
                                lastExportPaths = outPath?.let { p -> listOf(p) } ?: it.lastExportPaths,
                                statusMessage = outPath?.let { p ->
                                    "Rendered ${if (bytes > 0) String.format(java.util.Locale.US, "%.1f MB", bytes / 1_000_000.0) + " → " else ""}$p"
                                } ?: "Render completed",
                                errorMessage = null,
                            )
                        }
                        break
                    }
                    app.pi.bridge.MediaJobManager.Status.FAILED -> {
                        _state.update {
                            it.copy(
                                renderActive = false,
                                renderProgress = 0,
                                renderStage = "",
                                renderJobId = null,
                                errorMessage = "Render failed: ${job.error ?: "unknown error"}",
                                statusMessage = null,
                            )
                        }
                        break
                    }
                    app.pi.bridge.MediaJobManager.Status.CANCELLED -> {
                        _state.update {
                            it.copy(renderActive = false, renderProgress = 0, renderStage = "", renderJobId = null, statusMessage = "Render cancelled", errorMessage = null)
                        }
                        break
                    }
                    else -> {
                        val pct = job.progress
                        val stage = job.stage
                        _state.update {
                            if (it.renderActive) it.copy(renderProgress = pct, renderStage = stage, statusMessage = "Rendering $pct% · $stage") else it
                        }
                    }
                }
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
            val dirPath = st.projectDir ?: return@launch
            val activeClip = st.activeVideoClipAt(filmSec) ?: run {
                // Still-image clip fallback for scrub preview.
                val still = st.doc?.tracks?.firstNotNullOfOrNull { tr ->
                    if (tr.hidden || tr.isCaptionTrack) null else tr.clips.firstOrNull { c ->
                        c.kind == FilmClipKind.STILL && !c.disabled && filmSec >= c.atSec - 0.02 && filmSec <= c.atSec + st.clipDurationSec(c) + 0.02
                    }
                }
                if (still != null) {
                    val f = if (still.src.startsWith("/")) File(still.src) else File(dirPath, still.src)
                    val bmp = runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                    if (bmp != null) {
                        _state.update { it.copy(scrubPreviewBitmap = bmp) }
                        refreshScopeIfNeeded(bmp)
                    }
                }
                return@launch
            }

            val inSecFrame = activeClip.fragment.startSec ?: 0.0
            val outSecFrame = activeClip.fragment.endSec ?: st.mediaDurationsSec[activeClip.src] ?: (inSecFrame + 3.0)
            val filmOffsetFrame = (filmSec - activeClip.atSec).coerceAtLeast(0.0)
            val srcOffsetSec = if (activeClip.speedCurve.size >= 2) {
                app.pi.film.audio.SpeedCurveMath.filmOffsetToSource(
                    filmOffsetFrame, inSecFrame, outSecFrame, activeClip.speed, activeClip.speedCurve,
                )
            } else {
                inSecFrame + filmOffsetFrame * activeClip.speed
            }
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
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            bucketMs * 1000L,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            960,
                            540,
                        )
                    } else {
                        retriever.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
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
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                        if (durMs != null && durMs > 0L) {
                            out[clip.src] = durMs / 1000.0
                        }
                    } catch (_: Exception) {
                        // ignore unreadable media
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
                FilmClipKind.STILL -> Unit
            }
        }
        return out
    }

    private fun refreshClipThumbnails(dirPath: String, doc: FilmDoc) {
        scope.launch {
            val thumbs = withContext(Dispatchers.IO) {
                val map = LinkedHashMap<String, List<Bitmap>>()
                val durs = _state.value.mediaDurationsSec
                for (clip in doc.allClips()) {
                    if (clip.kind != FilmClipKind.VIDEO) continue
                    val file = if (clip.src.startsWith("/")) File(clip.src) else File(dirPath, clip.src)
                    if (!file.isFile) continue
                    val inSec = clip.fragment.startSec ?: 0.0
                    val endSec = clip.fragment.endSec ?: durs[clip.src] ?: (inSec + 3.0)
                    val span = (endSec - inSec).coerceAtLeast(0.2)
                    val count = 6
                    val list = ArrayList<Bitmap>(count)
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        for (i in 0 until count) {
                            val tUs = ((inSec + span * (i + 0.5) / count) * 1_000_000.0).toLong()
                            val bmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                                mmr.getScaledFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 144, 84)
                            } else {
                                mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            }
                            if (bmp != null) list.add(bmp)
                        }
                    } catch (_: Exception) {
                        // ignore thumbnail failure
                    } finally {
                        runCatching { mmr.release() }
                    }
                    if (list.isNotEmpty()) map[clip.id] = list
                }
                map
            }
            if (thumbs.isNotEmpty()) {
                _state.update { it.copy(clipThumbnails = thumbs) }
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

    private data class ApplyOutcome(
        val res: app.pi.film.doc.FilmApplyResult?,
        val history: List<FilmHistoryEntry>,
        val plan: app.pi.film.render.FilmRenderPlan?,
        val cues: List<CaptionCue>,
    )

    private data class LoadedProject(
        val doc: FilmDoc,
        val markers: List<FilmMarker>,
        val history: List<FilmHistoryEntry>,
        val durationSec: Double,
        val cues: List<CaptionCue>,
        val tierLabel: String = "M1",
        val webViewLayers: Int = 0,
        val warnings: List<String> = emptyList(),
        val durations: Map<String, Double> = emptyMap(),
        val issues: List<String> = emptyList(),
        val canvas: app.pi.film.canvas.CanvasBoard? = null,
        val canvasRev: String = "",
        val canvasBoards: List<org.json.JSONObject> = emptyList(),
    )
}
