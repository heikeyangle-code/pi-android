package app.pi.ui.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.compose.runtime.Immutable
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaLibraryEngine
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.AudioAnalysisReport
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.editor.StudioAppHistoryEntry
import app.pi.bridge.studio.editor.StudioAtomicFileStore
import app.pi.bridge.studio.editor.StudioCanvasAnnotation
import app.pi.bridge.studio.editor.StudioCaptionWord
import app.pi.bridge.studio.editor.StudioCatalogItem
import app.pi.bridge.studio.editor.StudioClipKind
import app.pi.bridge.studio.editor.StudioComputedStyleSnapshot
import app.pi.bridge.studio.editor.StudioExportJobState
import app.pi.bridge.studio.editor.StudioExternalChangeConflict
import app.pi.bridge.studio.editor.StudioGsapAnimationItem
import app.pi.bridge.studio.editor.StudioHistoryEntry
import app.pi.bridge.studio.editor.StudioLintIssueItem
import app.pi.bridge.studio.editor.StudioOfficialRegistries
import app.pi.bridge.studio.editor.StudioOverlayRect
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioPreviewAudioEngine
import app.pi.bridge.studio.editor.StudioPreviewProxyTranscoder
import app.pi.bridge.studio.editor.StudioProjectHistory
import app.pi.bridge.studio.editor.StudioProjectScanner
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.bridge.studio.editor.StudioRecoveryDraft
import app.pi.bridge.studio.editor.StudioRegistryUnpacker
import app.pi.bridge.studio.editor.StudioRenderArtifact
import app.pi.bridge.studio.editor.StudioScopeHistogram
import app.pi.bridge.studio.editor.StudioSfxItem
import app.pi.bridge.studio.editor.StudioSlideshowSlide
import app.pi.bridge.studio.editor.StudioSourceCoreBridge
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.bridge.studio.editor.StudioTimelineParser
import app.pi.i18n.tr
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class StudioMode {
    Closed,
    Open,
    Minimized,
}

enum class StudioStageMode {
    Browse,
    Inspect,
    Fullscreen,
}

enum class StudioPanel {
    None,
    Projects,
    StyleAndMask,
    GsapAndPath,
    Variables,
    CatalogAndSfx,
    Captions,
    ColorAndVfx,
    AudioAndBeat,
    MotionBlur,
    Lint,
    Export,
    Renders,
    Storyboard,
    Slideshow,
    History,
    SourceViewer,
    AskAi,
}

@Immutable
data class PiStudioUiState(
    val mode: StudioMode = StudioMode.Closed,
    val stageMode: StudioStageMode = StudioStageMode.Browse,
    val activePanel: StudioPanel = StudioPanel.None,
    val workspaceDir: File? = null,
    val projects: List<StudioProjectSummary> = emptyList(),
    val project: StudioProjectSummary? = null,
    val breadcrumbs: List<String> = listOf("index.html"),
    val composition: StudioParsedComposition? = null,
    val playheadMs: Long = 0L,
    val isPlaying: Boolean = false,
    val playbackRate: Float = 1.0f,
    val previewMuted: Boolean = false,
    val selectedHfIds: Set<String> = emptySet(),
    val selectedOverlay: StudioOverlayRect? = null,
    val selectedStyle: StudioComputedStyleSnapshot = StudioComputedStyleSnapshot(),
    val scopeHistogram: StudioScopeHistogram = StudioScopeHistogram(),
    val showSafeArea: Boolean = false,
    val showGrid: Boolean = false,
    val rippleMode: Boolean = false,
    val multiSelectMode: Boolean = false,
    val linkedSelection: Boolean = true,
    val cropMaskMode: Boolean = false,
    val recordingMotionPath: Boolean = false,
    val annotationMode: Boolean = false,
    val annotations: List<StudioCanvasAnnotation> = emptyList(),
    val activeAnnotationId: String? = null,
    val reloadVersion: Int = 1,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val historyEntries: List<StudioHistoryEntry> = emptyList(),
    val recoveryDraft: StudioRecoveryDraft? = null,
    val externalConflict: StudioExternalChangeConflict? = null,
    val audioReport: AudioAnalysisReport? = null,
    val projectLutFiles: List<String> = emptyList(),
    val gsapAnimations: List<StudioGsapAnimationItem> = emptyList(),
    val lintIssues: List<StudioLintIssueItem> = emptyList(),
    val lintChecking: Boolean = false,
    val exportJob: StudioExportJobState = StudioExportJobState(),
    val renders: List<StudioRenderArtifact> = emptyList(),
    val catalogItems: List<StudioCatalogItem> = emptyList(),
    val sfxItems: List<StudioSfxItem> = emptyList(),
    val captionWords: List<StudioCaptionWord> = emptyList(),
    val officialRegistries: StudioOfficialRegistries = StudioOfficialRegistries(),
    val syncOffsets: Map<String, Int> = emptyMap(),
    val statusNotice: String? = null,
    val isBusy: Boolean = false,
) {
    val activeRelativeHtml: String get() = breadcrumbs.lastOrNull() ?: "index.html"
    val primarySelectedClip: StudioTimelineClip?
        get() {
            val firstId = selectedHfIds.firstOrNull() ?: return null
            return composition?.clips?.firstOrNull { it.hfId == firstId || it.domId == firstId }
        }
}

/**
 * Single process-wide controller for the native HyperFrames Studio workspace.
 *
 * Zero overhead while [StudioMode.Closed]: holds no WebView, no V8 isolate, no FileObserver,
 * no ExoPlayer, and no Media3 proxy transcoder until explicitly opened.
 */
object PiStudioController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(PiStudioUiState())
    val state: StateFlow<PiStudioUiState> = _state.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var previewWebView: WebView? = null
    @Volatile private var sourceBridge: StudioSourceCoreBridge? = null
    @Volatile private var projectHistory: StudioProjectHistory? = null
    @Volatile private var fileWatcher: StudioAtomicFileStore.ProjectFileWatcher? = null
    @Volatile private var proxyTranscoder: StudioPreviewProxyTranscoder? = null
    @Volatile private var audioEngine: StudioPreviewAudioEngine? = null
    @Volatile private var isDraggingOnCanvas: Boolean = false
    @Volatile private var unsavedLocalHtml: String? = null
    private var exportPollJob: Job? = null
    private val fallbackAsyncSeq = AtomicInteger(0)
    private val fallbackAsyncPending = ConcurrentHashMap<String, CancellableContinuation<String?>>()

    internal fun activeProxyTranscoder(): StudioPreviewProxyTranscoder? = proxyTranscoder

    fun openWorkspace(context: Context, workspaceDir: File) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureAudioAndBridge(ctx)

        val current = _state.value
        if (current.mode == StudioMode.Minimized && current.project != null) {
            _state.update { it.copy(mode = StudioMode.Open) }
            return
        }

        _state.update {
            it.copy(
                mode = StudioMode.Open,
                workspaceDir = workspaceDir,
                isBusy = true,
                statusNotice = null,
            )
        }
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                StudioProjectScanner.scanWorkspaceProjects(workspaceDir)
            }
            val catalog = withContext(Dispatchers.IO) { StudioRegistryUnpacker.loadCatalog(ctx) }
            val sfx = withContext(Dispatchers.IO) { StudioRegistryUnpacker.loadBundledSfx(ctx) }
            _state.update {
                it.copy(
                    projects = list,
                    catalogItems = catalog,
                    sfxItems = sfx,
                    isBusy = false,
                    activePanel = if (list.isEmpty()) StudioPanel.Projects else it.activePanel,
                )
            }
            val latest = list.firstOrNull()
            if (latest != null) {
                openProject(ctx, latest.projectDir)
            }
        }
    }

    fun openProject(context: Context, projectDir: File, relativeHtml: String = "index.html") {
        val ctx = context.applicationContext
        appContext = ctx
        ensureAudioAndBridge(ctx)

        _state.update {
            it.copy(
                mode = StudioMode.Open,
                isBusy = true,
                externalConflict = null,
                statusNotice = null,
            )
        }

        scope.launch {
            val resolvedDir = withContext(Dispatchers.IO) {
                StudioProjectScanner.findNearestProjectRoot(projectDir) ?: projectDir
            }
            val summary = withContext(Dispatchers.IO) {
                StudioProjectScanner.summarizeProject(resolvedDir)
            }
            if (summary == null) {
                _state.update {
                    it.copy(
                        isBusy = false,
                        activePanel = StudioPanel.Projects,
                        statusNotice = tr("目录不是有效的视频工程", "Folder is not a valid video project"),
                    )
                }
                return@launch
            }

            // Tear down previous project's watcher & serial proxy transcoder cleanly
            fileWatcher?.stop()
            fileWatcher = null
            proxyTranscoder?.cancelAll()
            proxyTranscoder = null
            unsavedLocalHtml = null

            val historyRoot = withContext(Dispatchers.IO) {
                StudioProjectHistory.resolveActiveHistoryRoot(ctx)
            }
            val history = withContext(Dispatchers.IO) {
                StudioProjectHistory(resolvedDir, historyRoot)
            }
            projectHistory = history

            // Open official @hyperframes/sdk session & stamp stable data-hf-id attributes if missing
            val targetRel = relativeHtml.trimStart('/').ifBlank { "index.html" }
            val htmlFile = File(resolvedDir, targetRel)
            val rawHtml = withContext(Dispatchers.IO) {
                runCatching { htmlFile.readText(Charsets.UTF_8) }.getOrDefault("")
            }
            if (rawHtml.isNotBlank()) {
                val stamped = sourceBridge?.openSession(rawHtml) ?: rawHtml
                if (!rawHtml.contains("data-hf-id=") && stamped != rawHtml) {
                    withContext(Dispatchers.IO) {
                        StudioAtomicFileStore.writeTextAtomic(htmlFile, stamped)
                    }
                } else if (htmlFile.isFile) {
                    withContext(Dispatchers.IO) {
                        StudioAtomicFileStore.recordObservedDiskHash(htmlFile, StudioAtomicFileStore.sha256Text(rawHtml))
                    }
                }
            }

            val parsed = withContext(Dispatchers.IO) {
                StudioTimelineParser.parseCompositionFile(resolvedDir, targetRel)
            }
            val recovery = withContext(Dispatchers.IO) {
                StudioAtomicFileStore.loadRecoveryDraft(resolvedDir, targetRel)
            }
            val renders = withContext(Dispatchers.IO) { StudioProjectScanner.listRenders(resolvedDir) }
            val catalog = if (_state.value.catalogItems.isEmpty()) {
                withContext(Dispatchers.IO) { StudioRegistryUnpacker.loadCatalog(ctx) }
            } else {
                _state.value.catalogItems
            }
            val sfx = if (_state.value.sfxItems.isEmpty()) {
                withContext(Dispatchers.IO) { StudioRegistryUnpacker.loadBundledSfx(ctx) }
            } else {
                _state.value.sfxItems
            }
            val gsapAnims = parsed?.scriptBody?.let { sourceBridge?.parseGsapAnimations(it) }.orEmpty()
            val registries = if (_state.value.officialRegistries.isLoaded) {
                _state.value.officialRegistries
            } else {
                sourceBridge?.getOfficialRegistries() ?: StudioOfficialRegistries()
            }
            val sdkQuery = if (parsed != null) {
                sourceBridge?.querySession(parsed.rawHtml, parsed.fps)
            } else {
                null
            }
            val captionWords = withContext(Dispatchers.IO) {
                val capFile = File(resolvedDir, "compositions/captions.html")
                if (capFile.isFile) {
                    val capHtml = runCatching { capFile.readText(Charsets.UTF_8) }.getOrDefault("")
                    sourceBridge?.extractCaptionWords(capHtml).orEmpty()
                } else {
                    emptyList()
                }
            }

            // Start serial short-GOP preview proxy transcoder if autoProxy is enabled
            val autoProxy = withContext(Dispatchers.IO) { StudioProjectScanner.readAutoProxyEnabled(resolvedDir) }
            if (autoProxy && parsed != null) {
                val cacheDir = StudioProjectHistory.resolveDisposableProjectCacheDir(ctx, history.getHistoryId())
                val transcoder = StudioPreviewProxyTranscoder(ctx, cacheDir) { _, _ ->
                    // Silently refresh stage when proxy becomes ready
                    _state.update { it.copy(reloadVersion = it.reloadVersion + 1) }
                }
                proxyTranscoder = transcoder
                enqueueProxiesForComposition(resolvedDir, parsed, transcoder)
            }

            // Start recursive multi-dir watcher with 150ms trailing debounce
            val watcher = StudioAtomicFileStore.ProjectFileWatcher(resolvedDir, debounceMs = 150L) { changedPaths ->
                handleExternalDiskBatchChange(resolvedDir, changedPaths)
            }
            watcher.start()
            fileWatcher = watcher

            // Load audio analysis (waveform + LUFS + BPM beats) asynchronously
            if (parsed != null) {
                loadPrimaryAudioAnalysisAsync(ctx, resolvedDir, parsed)
            }

            val workspaceDir = _state.value.workspaceDir ?: resolvedDir.parentFile?.parentFile
            val refreshedProjects = if (workspaceDir != null && workspaceDir.isDirectory) {
                withContext(Dispatchers.IO) { StudioProjectScanner.scanWorkspaceProjects(workspaceDir) }
            } else {
                listOf(summary)
            }

            _state.update {
                it.copy(
                    mode = StudioMode.Open,
                    stageMode = StudioStageMode.Browse,
                    activePanel = StudioPanel.None,
                    workspaceDir = workspaceDir,
                    projects = refreshedProjects,
                    project = summary,
                    breadcrumbs = listOf(targetRel),
                    composition = parsed,
                    playheadMs = 0L,
                    isPlaying = false,
                    previewMuted = false,
                    selectedHfIds = emptySet(),
                    selectedOverlay = null,
                    annotationMode = false,
                    annotations = emptyList(),
                    activeAnnotationId = null,
                    reloadVersion = it.reloadVersion + 1,
                    canUndo = history.canUndo(),
                    canRedo = history.canRedo(),
                    historyEntries = history.listEntries(),
                    recoveryDraft = recovery,
                    externalConflict = null,
                    gsapAnimations = gsapAnims,
                    renders = renders,
                    catalogItems = catalog,
                    sfxItems = sfx,
                    captionWords = captionWords,
                    officialRegistries = registries,
                    syncOffsets = sdkQuery?.syncOffsets.orEmpty(),
                    isBusy = false,
                )
            }
        }
    }

    fun createAndOpenProject(
        context: Context,
        slug: String,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        durationSec: Int,
    ) {
        val ws = _state.value.workspaceDir ?: return
        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val created = withContext(Dispatchers.IO) {
                StudioProjectScanner.createBlankProject(ws, slug, width, height, fps, durationSec, title)
            }
            openProject(context, created.projectDir)
        }
    }

    fun minimize() {
        setPlaying(false)
        _state.update { it.copy(mode = StudioMode.Minimized, activePanel = StudioPanel.None) }
    }

    fun restoreFromMinimized() {
        _state.update { it.copy(mode = StudioMode.Open) }
    }

    /** Completely closes Studio and releases WebView, V8 Isolate, SFX player, Transformer, Watcher & caches. */
    fun close() {
        exportPollJob?.cancel()
        exportPollJob = null
        fileWatcher?.stop()
        fileWatcher = null
        proxyTranscoder?.cancelAll()
        proxyTranscoder = null
        audioEngine?.release()
        audioEngine = null
        previewWebView = null
        clearPendingFallbackAsync()
        projectHistory = null
        unsavedLocalHtml = null
        isDraggingOnCanvas = false
        val bridge = sourceBridge
        sourceBridge = null
        scope.launch { bridge?.close() }
        StudioThumbWaveformCache.clearAll()
        StudioTimelineParser.clearMediaDurationCache()
        StudioRegistryUnpacker.clearMemoryCaches()
        StudioAtomicFileStore.clearTracking()
        clearOfficialPreviewRuntimeCache()
        _state.value = PiStudioUiState(mode = StudioMode.Closed)
    }

    fun trimMemory(aggressive: Boolean) {
        if (aggressive) {
            StudioThumbWaveformCache.clearAll()
            StudioTimelineParser.clearMediaDurationCache()
            StudioRegistryUnpacker.clearMemoryCaches()
            clearOfficialPreviewRuntimeCache()
        } else {
            StudioThumbWaveformCache.trimHalf()
        }
    }

    // ---- Stage & Panel State Machine ----

    fun openPanel(panel: StudioPanel) {
        _state.update {
            it.copy(
                activePanel = panel,
                stageMode = if (panel == StudioPanel.None) StudioStageMode.Browse else StudioStageMode.Inspect,
                annotationMode = if (panel == StudioPanel.AskAi) it.annotationMode else false,
            )
        }
        when (panel) {
            StudioPanel.StyleAndMask -> refreshSelectedComputedStyle()
            StudioPanel.ColorAndVfx -> {
                sampleScopeHistogram()
                refreshProjectLutFiles()
            }
            else -> Unit
        }
    }

    fun closePanel() {
        _state.update {
            it.copy(
                activePanel = StudioPanel.None,
                stageMode = StudioStageMode.Browse,
                recordingMotionPath = false,
            )
        }
    }

    fun toggleFullscreen() {
        _state.update {
            val next = if (it.stageMode == StudioStageMode.Fullscreen) {
                if (it.activePanel == StudioPanel.None) StudioStageMode.Browse else StudioStageMode.Inspect
            } else {
                StudioStageMode.Fullscreen
            }
            it.copy(stageMode = next)
        }
    }

    fun toggleSafeArea() = _state.update { it.copy(showSafeArea = !it.showSafeArea) }

    fun toggleGrid() = _state.update { it.copy(showGrid = !it.showGrid) }

    fun togglePreviewMuted() = _state.update { it.copy(previewMuted = !it.previewMuted) }

    fun toggleRippleMode() = _state.update { it.copy(rippleMode = !it.rippleMode) }

    fun toggleMultiSelectMode() = _state.update { it.copy(multiSelectMode = !it.multiSelectMode) }

    fun toggleLinkedSelection() = _state.update { it.copy(linkedSelection = !it.linkedSelection) }

    fun toggleCropMaskMode() = _state.update { it.copy(cropMaskMode = !it.cropMaskMode) }

    fun setRecordingMotionPath(active: Boolean) {
        _state.update { it.copy(recordingMotionPath = active, annotationMode = if (active) false else it.annotationMode) }
        if (active) setPlaying(true)
    }

    // ---- Canvas Visual Annotations (Pins ①②③ & Region Boxes for Multimodal AI) ----

    fun toggleAnnotationMode() {
        val entering = !_state.value.annotationMode
        if (entering) setPlaying(false)
        _state.update {
            it.copy(
                annotationMode = entering,
                cropMaskMode = false,
                recordingMotionPath = false,
                activePanel = if (entering) StudioPanel.None else it.activePanel,
                stageMode = if (entering && it.stageMode == StudioStageMode.Inspect) StudioStageMode.Browse else it.stageMode,
            )
        }
    }

    fun addCanvasAnnotation(
        leftNorm: Float,
        topNorm: Float,
        widthNorm: Float = 0f,
        heightNorm: Float = 0f,
        isBox: Boolean = false,
    ) {
        val cur = _state.value
        val nextNum = (cur.annotations.maxOfOrNull { it.number } ?: 0) + 1
        val annId = "ann-${System.currentTimeMillis()}-$nextNum"
        val cx = if (isBox) (leftNorm + widthNorm * 0.5f).coerceIn(0f, 1f) else leftNorm.coerceIn(0f, 1f)
        val cy = if (isBox) (topNorm + heightNorm * 0.5f).coerceIn(0f, 1f) else topNorm.coerceIn(0f, 1f)
        val draft = StudioCanvasAnnotation(
            id = annId,
            number = nextNum,
            timeMs = cur.playheadMs,
            leftNorm = leftNorm.coerceIn(0f, 1f),
            topNorm = topNorm.coerceIn(0f, 1f),
            widthNorm = widthNorm.coerceIn(0f, 1f),
            heightNorm = heightNorm.coerceIn(0f, 1f),
            isBox = isBox,
        )
        _state.update {
            it.copy(
                annotations = it.annotations + draft,
                activeAnnotationId = annId,
            )
        }
        // Automatically resolve the exact underlying DOM element via official `__hfHitTestAt`
        val wv = previewWebView ?: return
        mainHandler.post {
            wv.evaluateJavascript("window.__piEditorHitTest && window.__piEditorHitTest($cx, $cy)") { raw ->
                val unwrapped = StudioSourceCoreBridge.unwrapWebViewJsString(raw ?: "")
                val rect = parseOverlayRectJson(unwrapped) ?: return@evaluateJavascript
                _state.update { s ->
                    s.copy(
                        annotations = s.annotations.map { a ->
                            if (a.id == annId) {
                                a.copy(
                                    hitHfId = rect.hfId,
                                    hitDomId = rect.domId,
                                    hitTag = rect.tag,
                                    hitText = rect.textContent.take(80),
                                )
                            } else a
                        },
                    )
                }
            }
        }
    }

    fun selectAnnotation(id: String?) {
        _state.update { it.copy(activeAnnotationId = id) }
        val ann = _state.value.annotations.firstOrNull { it.id == id } ?: return
        if (kotlin.math.abs(ann.timeMs - _state.value.playheadMs) > 60L) {
            seekTo(ann.timeMs)
        }
    }

    fun updateAnnotationNote(id: String, note: String) {
        _state.update { s ->
            s.copy(annotations = s.annotations.map { if (it.id == id) it.copy(note = note) else it })
        }
    }

    fun removeAnnotation(id: String) {
        _state.update { s ->
            val kept = s.annotations.filterNot { it.id == id }
                .mapIndexed { idx, a -> a.copy(number = idx + 1) }
            s.copy(
                annotations = kept,
                activeAnnotationId = if (s.activeAnnotationId == id) kept.lastOrNull()?.id else s.activeAnnotationId,
            )
        }
    }

    fun clearAnnotations() {
        _state.update { it.copy(annotations = emptyList(), activeAnnotationId = null) }
    }

    fun setDraggingOnCanvas(dragging: Boolean) {
        isDraggingOnCanvas = dragging
    }

    fun clearStatusNotice() = _state.update { it.copy(statusNotice = null) }

    // ---- Playback & Scrubbing (100% Official Single-Clock HyperFrames Runtime) ----

    fun setPlaying(playing: Boolean) {
        _state.update { it.copy(isPlaying = playing) }
    }

    fun togglePlayback() = setPlaying(!_state.value.isPlaying)

    fun seekTo(ms: Long) {
        val maxMs = _state.value.composition?.durationMs ?: 5_000L
        val clamped = ms.coerceIn(0L, maxMs)
        _state.update { it.copy(playheadMs = clamped, isPlaying = false) }
        remeasureSelectedElement()
        if (_state.value.activePanel == StudioPanel.ColorAndVfx) {
            mainHandler.postDelayed({ sampleScopeHistogram() }, 80L)
        }
    }

    fun stepFrame(deltaFrames: Int) {
        val fps = _state.value.composition?.fps?.coerceAtLeast(1) ?: 30
        val stepMs = (1000.0 / fps * deltaFrames).roundToLong()
        seekTo(_state.value.playheadMs + stepMs)
    }

    fun onPlayheadFromWebView(ms: Long) {
        mainHandler.post {
            val s = _state.value
            if (!s.isPlaying) return@post
            _state.update { it.copy(playheadMs = ms) }
        }
    }

    /** Ingests the live official `hf-preview` `type: "timeline"` manifest emitted by `hyperframe.runtime.iife.js`. */
    fun onRuntimeTimelineFromWebView(manifestJson: String) {
        scope.launch {
            val proj = _state.value.project ?: return@launch
            val base = _state.value.composition ?: return@launch
            val merged = withContext(Dispatchers.IO) {
                StudioTimelineParser.mergeRuntimeTimelineManifest(base, manifestJson, proj.projectDir)
            }
            _state.update { s ->
                if (s.composition?.rawHtml != base.rawHtml) s
                else s.copy(
                    composition = merged,
                    playheadMs = s.playheadMs.coerceIn(0L, merged.durationMs),
                )
            }
        }
    }

    fun onStageSizeFromWebView(width: Int, height: Int, durationMs: Long) {
        if (width < 64 || height < 64) return
        mainHandler.post {
            _state.update { s ->
                val comp = s.composition ?: return@update s
                val nextDur = if (durationMs > 100L) durationMs else comp.durationMs
                if (comp.width == width && comp.height == height && comp.durationMs == nextDur) s
                else s.copy(composition = comp.copy(width = width, height = height, durationMs = nextDur))
            }
        }
    }

    fun flashEditedElements(selectors: List<String>, durationMs: Int = 1200) {
        if (selectors.isEmpty()) return
        val wv = previewWebView ?: return
        val arr = JSONArray(selectors)
        mainHandler.post {
            wv.evaluateJavascript("window.__piStudioFlashElements && window.__piStudioFlashElements($arr, $durationMs);", null)
        }
    }

    fun onWebViewReady(wv: WebView) {
        previewWebView = wv
    }

    fun onWebViewDisposed() {
        previewWebView = null
        clearPendingFallbackAsync()
    }

    internal fun onFallbackAsyncResult(reqId: String, payload: String) {
        val cont = fallbackAsyncPending.remove(reqId) ?: return
        if (cont.isActive) {
            cont.resume(payload.ifEmpty { null })
        }
    }

    private fun clearPendingFallbackAsync() {
        val keys = fallbackAsyncPending.keys.toList()
        for (k in keys) {
            val cont = fallbackAsyncPending.remove(k)
            if (cont != null && cont.isActive) cont.resume(null)
        }
    }

    // ---- Selection, Live Geometry, Computed Style & Pixel Scopes ----

    fun selectClip(hfId: String?, multiSelect: Boolean = false) {
        _state.update { s ->
            val useMulti = multiSelect || s.multiSelectMode
            val linkedExtras = if (s.linkedSelection && !hfId.isNullOrBlank()) {
                val targetLink = s.composition?.clips?.firstOrNull { it.hfId == hfId }?.linkId.orEmpty()
                if (targetLink.isNotBlank()) {
                    s.composition?.clips?.filter { it.linkId == targetLink }?.map { it.hfId }?.toSet().orEmpty()
                } else {
                    emptySet()
                }
            } else {
                emptySet()
            }
            val next = when {
                hfId.isNullOrBlank() -> emptySet()
                useMulti && hfId in s.selectedHfIds -> s.selectedHfIds - hfId
                useMulti -> s.selectedHfIds + hfId + linkedExtras
                else -> setOf(hfId) + linkedExtras
            }
            val primary = next.firstOrNull()?.let { id ->
                s.composition?.clips?.firstOrNull { it.hfId == id || it.domId == id }
            }
            val instantStyle = primary?.let { StudioTimelineParser.parseInlineStyleSnapshot(it.inlineStyle) }
                ?: StudioComputedStyleSnapshot()
            s.copy(selectedHfIds = next, selectedStyle = instantStyle, cropMaskMode = false)
        }
        remeasureSelectedElement()
        refreshSelectedComputedStyle()
    }

    fun hitTestAtNormalizedPoint(normX: Float, normY: Float, onResult: (StudioOverlayRect?) -> Unit = {}) {
        val wv = previewWebView ?: run { onResult(null); return }
        val js = "window.__piEditorHitTest && window.__piEditorHitTest($normX, $normY)"
        wv.evaluateJavascript(js) { raw ->
            val rect = parseOverlayRectJson(StudioSourceCoreBridge.unwrapWebViewJsString(raw.orEmpty()))
            if (rect != null && rect.hfId.isNotBlank()) {
                val useMulti = _state.value.multiSelectMode
                val nextIds = if (useMulti) {
                    if (rect.hfId in _state.value.selectedHfIds) _state.value.selectedHfIds - rect.hfId
                    else _state.value.selectedHfIds + rect.hfId
                } else {
                    setOf(rect.hfId)
                }
                val clip = _state.value.composition?.clips?.firstOrNull { it.hfId == rect.hfId || it.domId == rect.domId }
                val instantStyle = clip?.let { StudioTimelineParser.parseInlineStyleSnapshot(it.inlineStyle) }
                    ?: StudioComputedStyleSnapshot()
                _state.update { it.copy(selectedHfIds = nextIds, selectedOverlay = rect, selectedStyle = instantStyle) }
                refreshSelectedComputedStyle()
            } else {
                _state.update { it.copy(selectedHfIds = emptySet(), selectedOverlay = null) }
            }
            onResult(rect)
        }
    }

    fun previewCanvasOffset(
        hfId: String,
        domId: String,
        dxLogicalPx: Float,
        dyLogicalPx: Float,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        dRotateDeg: Float = 0f,
        clear: Boolean = false,
    ) {
        val wv = previewWebView ?: return
        val js = "window.__piEditorPreviewOffset && window.__piEditorPreviewOffset(" +
            "${JSONObject.quote(hfId)}, ${JSONObject.quote(domId)}, " +
            "$dxLogicalPx, $dyLogicalPx, $scaleX, $scaleY, $dRotateDeg, $clear);"
        wv.evaluateJavascript(js, null)
    }

    fun remeasureSelectedElement() {
        val wv = previewWebView ?: return
        val clip = _state.value.primarySelectedClip ?: run {
            _state.update { it.copy(selectedOverlay = null) }
            return
        }
        val js = "window.__piEditorMeasureId && window.__piEditorMeasureId(" +
            "${JSONObject.quote(clip.hfId)}, ${JSONObject.quote(clip.domId)})"
        wv.evaluateJavascript(js) { raw ->
            val rect = parseOverlayRectJson(StudioSourceCoreBridge.unwrapWebViewJsString(raw.orEmpty()))
            _state.update { it.copy(selectedOverlay = rect) }
        }
    }

    fun refreshSelectedComputedStyle() {
        val clip = _state.value.primarySelectedClip ?: return
        val wv = previewWebView ?: return
        val js = "window.__piEditorReadComputedStyle && window.__piEditorReadComputedStyle(" +
            "${JSONObject.quote(clip.hfId)}, ${JSONObject.quote(clip.domId)})"
        wv.evaluateJavascript(js) { raw ->
            val json = StudioSourceCoreBridge.unwrapWebViewJsString(raw.orEmpty()) ?: return@evaluateJavascript
            val parsed = runCatching {
                val o = JSONObject(json)
                StudioComputedStyleSnapshot(
                    colorHex = o.optString("colorHex", "#ffffff").ifBlank { "#ffffff" },
                    backgroundHex = o.optString("backgroundHex", ""),
                    fontFamily = o.optString("fontFamily", ""),
                    fontSizePx = o.optDouble("fontSizePx", 64.0).toFloat().coerceIn(10f, 320f),
                    fontWeight = o.optInt("fontWeight", 600).coerceIn(100, 900),
                    letterSpacingPx = o.optDouble("letterSpacingPx", 0.0).toFloat().coerceIn(-10f, 40f),
                    textAlign = o.optString("textAlign", "left").ifBlank { "left" },
                    opacity = o.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                    borderRadiusPx = o.optDouble("borderRadiusPx", 0.0).toFloat().coerceIn(0f, 240f),
                    mixBlendMode = o.optString("mixBlendMode", "normal").ifBlank { "normal" },
                    boxShadow = o.optString("boxShadow", ""),
                    insetTopPct = o.optDouble("insetTopPct", 0.0).toFloat().coerceIn(0f, 45f),
                    insetRightPct = o.optDouble("insetRightPct", 0.0).toFloat().coerceIn(0f, 45f),
                    insetBottomPct = o.optDouble("insetBottomPct", 0.0).toFloat().coerceIn(0f, 45f),
                    insetLeftPct = o.optDouble("insetLeftPct", 0.0).toFloat().coerceIn(0f, 45f),
                    rotateDeg = o.optDouble("rotateDeg", 0.0).toFloat(),
                    perspectivePx = o.optDouble("perspectivePx", 0.0).toFloat().coerceIn(0f, 2400f),
                    rotateXDeg = o.optDouble("rotateXDeg", 0.0).toFloat().coerceIn(-75f, 75f),
                    rotateYDeg = o.optDouble("rotateYDeg", 0.0).toFloat().coerceIn(-75f, 75f),
                )
            }.getOrNull() ?: return@evaluateJavascript
            _state.update { it.copy(selectedStyle = parsed) }
        }
    }

    fun sampleScopeHistogram() {
        val wv = previewWebView ?: return
        wv.evaluateJavascript("window.__piEditorSampleScope && window.__piEditorSampleScope()") { raw ->
            val json = StudioSourceCoreBridge.unwrapWebViewJsString(raw.orEmpty()) ?: return@evaluateJavascript
            val hist = runCatching {
                val o = JSONObject(json)
                fun arrFloats(name: String): List<Float> {
                    val a = o.optJSONArray(name) ?: return emptyList()
                    return List(a.length()) { i -> a.optDouble(i, 0.0).toFloat().coerceIn(0f, 1f) }
                }
                StudioScopeHistogram(
                    red = arrFloats("red"),
                    green = arrFloats("green"),
                    blue = arrFloats("blue"),
                    luma = arrFloats("luma"),
                    avgLuma = o.optDouble("avgLuma", 0.5).toFloat().coerceIn(0f, 1f),
                    peakPct = o.optDouble("peakPct", 0.0).toFloat().coerceIn(0f, 1f),
                )
            }.getOrNull() ?: return@evaluateJavascript
            _state.update { it.copy(scopeHistogram = hist) }
        }
    }

    fun refreshProjectLutFiles() {
        val dir = _state.value.project?.projectDir ?: return
        scope.launch {
            val luts = withContext(Dispatchers.IO) {
                val assetsDir = File(dir, "assets")
                if (!assetsDir.isDirectory) emptyList()
                else assetsDir.walkTopDown()
                    .maxDepth(4)
                    .filter { it.isFile && it.extension.equals("cube", ignoreCase = true) }
                    .map { it.relativeTo(dir).path.replace('\\', '/') }
                    .sorted()
                    .toList()
            }
            _state.update { it.copy(projectLutFiles = luts) }
        }
    }

    // ---- Silent Real-Time AI -> Studio Sync & Conflict Resolution ----

    private fun handleExternalDiskBatchChange(projectDir: File, changedPaths: List<String>) {
        val activeRel = _state.value.activeRelativeHtml
        if (unsavedLocalHtml != null || isDraggingOnCanvas) {
            _state.update {
                it.copy(
                    externalConflict = StudioExternalChangeConflict(
                        changedRelativePaths = changedPaths,
                        detectedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
            return
        }
        // Silent zero-noise Shadow Reload: refresh timeline, history, renders & preview keeping playheadMs
        scope.launch {
            val prevHtml = _state.value.composition?.rawHtml
            val parsed = withContext(Dispatchers.IO) {
                StudioTimelineParser.parseCompositionFile(projectDir, activeRel)
            } ?: return@launch
            withContext(Dispatchers.IO) {
                if (prevHtml != null && prevHtml != parsed.rawHtml) {
                    projectHistory?.recordExternalAgentChange(activeRel, prevHtml, parsed.rawHtml, "AI update")
                }
            }
            val renders = withContext(Dispatchers.IO) { StudioProjectScanner.listRenders(projectDir) }
            val gsapAnims = sourceBridge?.parseGsapAnimations(parsed.scriptBody).orEmpty()
            val prevSelected = _state.value.selectedHfIds
            val validIds = parsed.clips.flatMap { listOf(it.hfId, it.domId) }.toSet()
            val keptSelected = prevSelected.filter { it in validIds }.toSet()
            val clampedPlayhead = _state.value.playheadMs.coerceIn(0L, parsed.durationMs)

            val prevClips = _state.value.composition?.clips.orEmpty().associateBy { it.hfId }
            val changedSelectors = parsed.clips.mapNotNull { c ->
                val old = prevClips[c.hfId]
                if (old == null || old.inlineStyle != c.inlineStyle || old.textContent != c.textContent ||
                    old.startMs != c.startMs || old.durationMs != c.durationMs
                ) {
                    if (c.hfId.isNotBlank() && !c.hfId.startsWith("el-")) "[data-hf-id=\"${c.hfId}\"]"
                    else if (c.domId.isNotBlank()) "#${c.domId}"
                    else null
                } else null
            }.take(24)

            proxyTranscoder?.let { enqueueProxiesForComposition(projectDir, parsed, it) }

            _state.update {
                it.copy(
                    composition = parsed,
                    playheadMs = clampedPlayhead,
                    selectedHfIds = keptSelected,
                    reloadVersion = it.reloadVersion + 1,
                    canUndo = projectHistory?.canUndo() ?: false,
                    canRedo = projectHistory?.canRedo() ?: false,
                    historyEntries = projectHistory?.listEntries().orEmpty(),
                    gsapAnimations = gsapAnims,
                    renders = renders,
                    externalConflict = null,
                )
            }
            delay(280L)
            remeasureSelectedElement()
            if (changedSelectors.isNotEmpty()) {
                flashEditedElements(changedSelectors, 1400)
            }
        }
    }

    fun resolveConflictKeepMine() {
        val draft = unsavedLocalHtml
        val proj = _state.value.project ?: return
        val rel = _state.value.activeRelativeHtml
        _state.update { it.copy(externalConflict = null) }
        if (draft != null) {
            unsavedLocalHtml = null
            commitHtmlChange("Keep local edits", draft, emptyList())
            StudioAtomicFileStore.clearRecoveryDraft(proj.projectDir, rel)
        }
    }

    fun resolveConflictAcceptAi() {
        val proj = _state.value.project ?: return
        val rel = _state.value.activeRelativeHtml
        unsavedLocalHtml = null
        StudioAtomicFileStore.clearRecoveryDraft(proj.projectDir, rel)
        _state.update { it.copy(externalConflict = null) }
        handleExternalDiskBatchChange(proj.projectDir, listOf(rel))
    }

    fun restoreRecoveryDraft() {
        val draft = _state.value.recoveryDraft ?: return
        val proj = _state.value.project ?: return
        _state.update { it.copy(recoveryDraft = null) }
        commitHtmlChange("Restore draft", draft.htmlContent, emptyList())
        StudioAtomicFileStore.clearRecoveryDraft(proj.projectDir, draft.targetRelativePath)
    }

    fun dismissRecoveryDraft() {
        val draft = _state.value.recoveryDraft ?: return
        val proj = _state.value.project ?: return
        StudioAtomicFileStore.clearRecoveryDraft(proj.projectDir, draft.targetRelativePath)
        _state.update { it.copy(recoveryDraft = null) }
    }

    // ---- Undo / Redo ----

    fun undo() {
        val proj = _state.value.project ?: return
        scope.launch {
            val undone = withContext(Dispatchers.IO) { projectHistory?.undo() } ?: return@launch
            reloadCurrentCompositionFromDisk(proj.projectDir, undone.label)
        }
    }

    fun redo() {
        val proj = _state.value.project ?: return
        scope.launch {
            val redone = withContext(Dispatchers.IO) { projectHistory?.redo() } ?: return@launch
            reloadCurrentCompositionFromDisk(proj.projectDir, redone.label)
        }
    }

    // ---- Sub-composition Drill-Down ----

    fun drillIntoSubComposition(relativePath: String) {
        val proj = _state.value.project ?: return
        val clean = relativePath.trimStart('/')
        if (clean.isBlank() || !File(proj.projectDir, clean).isFile) return
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                StudioTimelineParser.parseCompositionFile(proj.projectDir, clean)
            } ?: return@launch
            val gsapAnims = sourceBridge?.parseGsapAnimations(parsed.scriptBody).orEmpty()
            _state.update {
                it.copy(
                    breadcrumbs = it.breadcrumbs + clean,
                    composition = parsed,
                    playheadMs = 0L,
                    isPlaying = false,
                    selectedHfIds = emptySet(),
                    selectedOverlay = null,
                    gsapAnimations = gsapAnims,
                    reloadVersion = it.reloadVersion + 1,
                )
            }
        }
    }

    fun navigateBreadcrumb(index: Int) {
        val proj = _state.value.project ?: return
        val crumbs = _state.value.breadcrumbs
        if (index !in crumbs.indices || index == crumbs.lastIndex) return
        val trimmed = crumbs.take(index + 1)
        val targetRel = trimmed.last()
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                StudioTimelineParser.parseCompositionFile(proj.projectDir, targetRel)
            } ?: return@launch
            val gsapAnims = sourceBridge?.parseGsapAnimations(parsed.scriptBody).orEmpty()
            _state.update {
                it.copy(
                    breadcrumbs = trimmed,
                    composition = parsed,
                    playheadMs = 0L,
                    isPlaying = false,
                    selectedHfIds = emptySet(),
                    selectedOverlay = null,
                    gsapAnimations = gsapAnims,
                    reloadVersion = it.reloadVersion + 1,
                )
            }
        }
    }

    // ---- Core Source Mutations (100% Unified via Official @hyperframes/sdk) ----

    private fun dispatchSdk(
        label: String,
        targetHfIds: List<String>,
        vararg ops: JSONObject,
        onCommitted: (() -> Unit)? = null,
    ) {
        dispatchSdkList(label, targetHfIds, ops.toList(), onCommitted)
    }

    private fun dispatchSdkList(
        label: String,
        targetHfIds: List<String>,
        ops: List<JSONObject>,
        onCommitted: (() -> Unit)? = null,
    ) {
        val comp = _state.value.composition ?: return
        if (ops.isEmpty()) return
        scope.launch {
            val arr = JSONArray()
            for (op in ops) arr.put(op)
            val res = sourceBridge?.dispatchOps(comp.rawHtml, arr) ?: return@launch
            if (res.ok && res.html != comp.rawHtml) {
                commitHtmlChange(label, res.html, targetHfIds)
                onCommitted?.invoke()
            } else if (!res.ok && !res.error.isNullOrBlank()) {
                setNotice(res.error)
            }
        }
    }

    fun updateCompositionMetadata(width: Int, height: Int, durationSec: Double) {
        dispatchSdk(
            label = "Update canvas metadata",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp(
                "setCompositionMetadata",
                "width" to width.coerceIn(240, 3840),
                "height" to height.coerceIn(240, 3840),
                "duration" to durationSec.coerceIn(1.0, 600.0),
            ),
        )
    }

    fun moveClipIntoSync(clip: StudioTimelineClip) {
        val comp = _state.value.composition ?: return
        val target = StudioSourceCoreBridge.targetId(clip.hfId, clip.domId)
        scope.launch {
            val res = sourceBridge?.syncClipAction(comp.rawHtml, "moveIntoSync", target) ?: return@launch
            if (res.ok && res.html != comp.rawHtml) {
                commitHtmlChange("Move into sync", res.html, listOf(clip.hfId))
            }
        }
    }

    fun slipClipIntoSync(clip: StudioTimelineClip) {
        val comp = _state.value.composition ?: return
        val target = StudioSourceCoreBridge.targetId(clip.hfId, clip.domId)
        scope.launch {
            val res = sourceBridge?.syncClipAction(comp.rawHtml, "slipIntoSync", target) ?: return@launch
            if (res.ok && res.html != comp.rawHtml) {
                commitHtmlChange("Slip into sync", res.html, listOf(clip.hfId))
            }
        }
    }

    fun updateElementText(hfId: String, domId: String, newText: String) {
        dispatchSdk(
            label = "Edit text",
            targetHfIds = listOf(hfId),
            StudioSourceCoreBridge.sdkOp("setText", "target" to StudioSourceCoreBridge.targetId(hfId, domId), "value" to newText),
        )
    }

    fun patchElementStyles(hfId: String, domId: String, label: String, styles: Map<String, String?>) {
        dispatchSdk(
            label = label,
            targetHfIds = listOf(hfId),
            StudioSourceCoreBridge.sdkOp(
                "setStyle",
                "target" to StudioSourceCoreBridge.targetId(hfId, domId),
                "styles" to StudioSourceCoreBridge.jsonMap(styles),
            ),
        )
    }

    fun patchElementAttributes(hfId: String, domId: String, label: String, attrs: Map<String, String?>) {
        val target = StudioSourceCoreBridge.targetId(hfId, domId)
        val ops = attrs.map { (k, v) ->
            val attrName = if (k.startsWith("data-") || k == "muted" || k == "src") k else "data-$k"
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to attrName, "value" to v)
        }
        dispatchSdkList(label = label, targetHfIds = listOf(hfId), ops = ops)
    }

    /**
     * Commits a direct canvas move / resize / rotate gesture via official `@hyperframes/sdk`.
     * GSAP-aware: routes to SDK `addGsapTween` when GSAP owns movement, otherwise atomic `setStyle`.
     */
    fun commitCanvasTransform(
        overlay: StudioOverlayRect,
        dxLogicalPx: Float,
        dyLogicalPx: Float,
        newWidthPx: Float?,
        newHeightPx: Float?,
        newAngleDeg: Float?,
    ) {
        val comp = _state.value.composition ?: return
        val target = StudioSourceCoreBridge.targetId(overlay.hfId, overlay.domId)
        if (overlay.gsapControlsMove && comp.scriptBody.isNotBlank() && newWidthPx == null && newAngleDeg == null) {
            val props = JSONObject()
                .put("x", String.format(Locale.US, "+=%.1f", dxLogicalPx))
                .put("y", String.format(Locale.US, "+=%.1f", dyLogicalPx))
            val tween = JSONObject()
                .put("method", "to")
                .put("position", _state.value.playheadMs / 1000.0)
                .put("duration", 0.35)
                .put("ease", "power2.out")
                .put("properties", props)
            dispatchSdk(
                label = "Move GSAP layer",
                targetHfIds = listOf(overlay.hfId),
                StudioSourceCoreBridge.sdkOp("addGsapTween", "target" to target, "tween" to tween),
            )
            return
        }

        val leftPx = (overlay.leftNorm * comp.width + dxLogicalPx).roundToLong()
        val topPx = (overlay.topNorm * comp.height + dyLogicalPx).roundToLong()
        val styles = LinkedHashMap<String, String?>()
        styles["position"] = "absolute"
        styles["left"] = "${leftPx}px"
        styles["top"] = "${topPx}px"
        if (newWidthPx != null && newWidthPx >= 16f) styles["width"] = "${newWidthPx.roundToLong()}px"
        if (newHeightPx != null && newHeightPx >= 16f) styles["height"] = "${newHeightPx.roundToLong()}px"
        if (newAngleDeg != null) styles["rotate"] = String.format(Locale.US, "%.1fdeg", newAngleDeg)
        patchElementStyles(overlay.hfId, overlay.domId, "Transform layer", styles)
    }

    fun reorderSelectedLayer(deltaZ: Int) {
        val comp = _state.value.composition ?: return
        val selected = _state.value.primarySelectedClip ?: return
        val ordered = comp.clips.sortedBy { it.zIndex }.toMutableList()
        val idx = ordered.indexOfFirst { it.hfId == selected.hfId }
        if (idx < 0) return
        val nextIdx = (idx + deltaZ).coerceIn(0, ordered.lastIndex)
        if (nextIdx == idx) return
        val moved = ordered.removeAt(idx)
        ordered.add(nextIdx, moved)

        val entries = JSONArray()
        ordered.forEachIndexed { i, clip ->
            entries.put(JSONObject().put("target", StudioSourceCoreBridge.targetId(clip.hfId, clip.domId)).put("zIndex", (i + 1) * 10))
        }
        dispatchSdk(
            label = "Reorder layer",
            targetHfIds = listOf(selected.hfId),
            StudioSourceCoreBridge.sdkOp("reorderElements", "entries" to entries),
        )
    }

    fun trimClip(clip: StudioTimelineClip, newStartMs: Long, newDurationMs: Long) {
        val comp = _state.value.composition ?: return
        val safeStart = newStartMs.coerceAtLeast(0L)
        val safeDur = newDurationMs.coerceAtLeast(150L)
        scope.launch {
            val (html, refusal) = sourceBridge?.trimElement(
                html = comp.rawHtml,
                target = StudioSourceCoreBridge.targetByHfOrId(clip.hfId, clip.domId),
                fromStartSec = clip.startMs / 1000.0,
                toStartSec = safeStart / 1000.0,
                toDurationSec = safeDur / 1000.0,
            ) ?: return@launch
            if (refusal == null && html != comp.rawHtml) {
                commitHtmlChange("Trim ${clip.label}", html, listOf(clip.hfId))
            }
        }
    }

    /** Moves clip timing via official SDK `setTiming` (automatically retimes GSAP tweens + linked partners). */
    fun moveClip(clip: StudioTimelineClip, newStartMs: Long, newTrackIndex: Int) {
        dispatchSdk(
            label = "Move ${clip.label}",
            targetHfIds = listOf(clip.hfId),
            StudioSourceCoreBridge.sdkOp(
                "setTiming",
                "target" to StudioSourceCoreBridge.targetId(clip.hfId, clip.domId),
                "start" to newStartMs.coerceAtLeast(0L) / 1000.0,
                "trackIndex" to newTrackIndex.coerceAtLeast(0),
                "linked" to _state.value.linkedSelection,
            ),
        )
    }

    /** Splits selected clip + any `data-link` partners cleanly (passing `playbackStart` & `playbackRate` matching upstream). */
    fun splitSelectedClipAtPlayhead() {
        val comp = _state.value.composition ?: return
        val clip = _state.value.primarySelectedClip ?: return
        val tMs = _state.value.playheadMs
        val splitSec = tMs / 1000.0
        val members = if (_state.value.linkedSelection && clip.linkId.isNotBlank()) {
            comp.clips.filter { it.linkId == clip.linkId && tMs > it.startMs + 50L && tMs < it.endMs - 50L }
        } else {
            listOf(clip).filter { tMs > it.startMs + 50L && tMs < it.endMs - 50L }
        }
        if (members.isEmpty()) {
            setNotice(tr("请将播放头移至片段内部再切分", "Move playhead inside the clip to split"))
            return
        }
        scope.launch {
            var html = comp.rawHtml
            val rightIds = ArrayList<String>()
            val skipped = LinkedHashSet<String>()
            for (m in members) {
                val res = sourceBridge?.splitElement(
                    html = html,
                    target = StudioSourceCoreBridge.targetByHfOrId(m.hfId, m.domId),
                    splitTimeSec = splitSec,
                    newId = "${m.domId.ifBlank { "clip" }}-r",
                    fallbackStartSec = m.startMs / 1000.0,
                    fallbackDurationSec = m.durationMs / 1000.0,
                    fallbackTrack = m.trackIndex,
                    playbackStartSec = m.mediaInMs / 1000.0,
                    playbackRate = m.playbackRate,
                )
                if (res != null && res.matched) {
                    html = res.html
                    res.newId?.let(rightIds::add)
                    skipped.addAll(res.skippedSelectors)
                }
            }
            if (rightIds.isNotEmpty()) {
                html = sourceBridge?.relinkSplitHalves(html, rightIds) ?: html
                commitHtmlChange("Split ${clip.label}", html, listOf(clip.hfId) + rightIds)
                if (skipped.isNotEmpty()) {
                    setNotice(tr("部分非 ID 选择器动画未自动拆分：${skipped.joinToString()}", "Non-ID selector animations skipped: ${skipped.joinToString()}"))
                }
            }
        }
    }

    fun splitAllTracksAtPlayhead() {
        val comp = _state.value.composition ?: return
        val tMs = _state.value.playheadMs
        val targets = comp.clips.filter { tMs > it.startMs + 60L && tMs < it.endMs - 60L }
        if (targets.isEmpty()) {
            setNotice(tr("播放头位置没有可切分的片段", "No clips to split at playhead"))
            return
        }
        scope.launch {
            var html = comp.rawHtml
            val rightIds = ArrayList<String>()
            for (c in targets) {
                val res = sourceBridge?.splitElement(
                    html = html,
                    target = StudioSourceCoreBridge.targetByHfOrId(c.hfId, c.domId),
                    splitTimeSec = tMs / 1000.0,
                    newId = "${c.domId.ifBlank { "clip" }}-r",
                    fallbackStartSec = c.startMs / 1000.0,
                    fallbackDurationSec = c.durationMs / 1000.0,
                    fallbackTrack = c.trackIndex,
                    playbackStartSec = c.mediaInMs / 1000.0,
                    playbackRate = c.playbackRate,
                )
                if (res != null && res.matched) {
                    html = res.html
                    res.newId?.let { rightIds.add(it) }
                }
            }
            if (rightIds.isNotEmpty()) {
                html = sourceBridge?.relinkSplitHalves(html, rightIds) ?: html
                commitHtmlChange("Split all tracks", html, rightIds)
            }
        }
    }

    /** Single atomic SDK batch: removes clip (+ cascade GSAP cleanup) and shifts subsequent clips on same track. */
    fun rippleDeleteSelectedClip() {
        val comp = _state.value.composition ?: return
        val clip = _state.value.primarySelectedClip ?: return
        val ops = ArrayList<JSONObject>()
        ops.add(StudioSourceCoreBridge.sdkOp("removeElement", "target" to StudioSourceCoreBridge.targetId(clip.hfId, clip.domId)))
        val later = comp.clips.filter { it.trackIndex == clip.trackIndex && it.startMs >= clip.endMs - 20L }
        for (c in later) {
            ops.add(
                StudioSourceCoreBridge.sdkOp(
                    "setTiming",
                    "target" to StudioSourceCoreBridge.targetId(c.hfId, c.domId),
                    "start" to (c.startMs - clip.durationMs).coerceAtLeast(0L) / 1000.0,
                    "linked" to _state.value.linkedSelection,
                ),
            )
        }
        dispatchSdkList(
            label = "Ripple delete ${clip.label}",
            targetHfIds = emptyList(),
            ops = ops,
            onCommitted = { _state.update { it.copy(selectedHfIds = emptySet(), selectedOverlay = null) } },
        )
    }

    /** Removes selected clips via official SDK `removeElement` (auto-cascades dangling GSAP tweens). */
    fun deleteSelectedClips() {
        val comp = _state.value.composition ?: return
        val ids = _state.value.selectedHfIds
        if (ids.isEmpty()) return
        val targets = ids.map { id ->
            val clip = comp.clips.firstOrNull { it.hfId == id || it.domId == id }
            StudioSourceCoreBridge.targetId(clip?.hfId ?: id, clip?.domId.orEmpty())
        }
        dispatchSdk(
            label = "Delete selection",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("removeElement", "target" to if (targets.size == 1) targets[0] else JSONArray(targets)),
            onCommitted = { _state.update { it.copy(selectedHfIds = emptySet(), selectedOverlay = null) } },
        )
    }

    fun duplicateSelectedClip() {
        val comp = _state.value.composition ?: return
        val clip = _state.value.primarySelectedClip ?: return
        scope.launch {
            val res = sourceBridge?.duplicateElement(
                html = comp.rawHtml,
                target = StudioSourceCoreBridge.targetByHfOrId(clip.hfId, clip.domId),
                newId = "${clip.domId.ifBlank { "clip" }}-copy",
                atSec = clip.endMs / 1000.0,
                fallbackDurationSec = clip.durationMs / 1000.0,
            )
            if (res != null && res.matched) {
                commitHtmlChange("Duplicate ${clip.label}", res.html, listOfNotNull(res.newId))
            }
        }
    }

    fun toggleSelectedClipHidden() {
        val clip = _state.value.primarySelectedClip ?: return
        val next = !clip.hidden
        patchElementAttributes(
            hfId = clip.hfId,
            domId = clip.domId,
            label = if (next) "Hide ${clip.label}" else "Show ${clip.label}",
            attrs = mapOf("data-hidden" to if (next) "true" else null),
        )
    }

    fun toggleSelectedClipMuted() {
        val clip = _state.value.primarySelectedClip ?: return
        val next = !clip.muted
        patchElementAttributes(
            hfId = clip.hfId,
            domId = clip.domId,
            label = if (next) "Mute ${clip.label}" else "Unmute ${clip.label}",
            attrs = mapOf(
                "data-muted" to if (next) "true" else null,
                "data-has-audio" to if (next) "false" else "true",
            ),
        )
    }

    fun toggleSelectedClipLink() {
        val comp = _state.value.composition ?: return
        val clip = _state.value.primarySelectedClip ?: return
        if (clip.linkId.isNotBlank()) {
            // Official upstream semantics: Unlink clears data-link on the group while preserving
            // data-sync-origin so @hyperframes/sdk syncOffset / moveIntoSync / slipIntoSync track drift.
            val oldLink = clip.linkId
            val members = comp.clips.filter { it.linkId == oldLink }.ifEmpty { listOf(clip) }
            val ops = members.flatMap { m ->
                val target = StudioSourceCoreBridge.targetId(m.hfId, m.domId)
                listOf(
                    StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-link", "value" to null),
                    StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-sync-origin", "value" to oldLink),
                )
            }
            dispatchSdkList(label = "Unlink clips", targetHfIds = members.map { it.hfId }, ops = ops)
        } else {
            val selected = comp.clips.filter { it.hfId in _state.value.selectedHfIds || it.domId in _state.value.selectedHfIds }
                .ifEmpty { listOf(clip) }
            val newLink = "link-${System.currentTimeMillis() % 100000}"
            val ops = selected.flatMap { m ->
                val target = StudioSourceCoreBridge.targetId(m.hfId, m.domId)
                listOf(
                    StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-link", "value" to newLink),
                    StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-sync-origin", "value" to newLink),
                )
            }
            dispatchSdkList(label = "Link clips", targetHfIds = selected.map { it.hfId }, ops = ops)
        }
    }

    fun groupSelectedClips() {
        val comp = _state.value.composition ?: return
        val selected = comp.clips.filter { it.hfId in _state.value.selectedHfIds || it.domId in _state.value.selectedHfIds }
        if (selected.size < 2) {
            setNotice(tr("至少选中 2 个片段才能编组", "Select at least 2 clips to group"))
            return
        }
        scope.launch {
            val targets = JSONArray()
            val rebases = JSONArray()
            for (c in selected) {
                val t = StudioSourceCoreBridge.targetByHfOrId(c.hfId, c.domId)
                targets.put(t)
                rebases.put(JSONObject().put("target", t).put("left", 0).put("top", 0).put("track", c.trackIndex))
            }
            val bbox = JSONObject().put("left", 0).put("top", 0).put("width", comp.width).put("height", comp.height)
            val groupId = "group-${System.currentTimeMillis() % 10000}"
            val (html, matched) = sourceBridge?.wrapElements(comp.rawHtml, targets, groupId, bbox, rebases) ?: return@launch
            if (matched) {
                commitHtmlChange("Group layers", html, listOf(groupId))
            }
        }
    }

    fun ungroupSelectedClip() {
        val comp = _state.value.composition ?: return
        val clip = _state.value.primarySelectedClip ?: return
        if (clip.groupId.isBlank()) return
        scope.launch {
            val (html, unwrapped) = sourceBridge?.unwrapElements(
                comp.rawHtml,
                StudioSourceCoreBridge.targetByHfOrId(clip.hfId, clip.domId),
            ) ?: return@launch
            if (unwrapped) {
                commitHtmlChange("Ungroup ${clip.groupId}", html, emptyList())
            }
        }
    }

    /**
     * Extracts exact frame at playhead into `assets/freeze/` and applies official upstream
     * `applyFreezeFrameToHtml` (splits video + linked partner, inserts 2s still in gap,
     * shifts subsequent clips & GSAP tweens, and grows root duration if needed).
     */
    fun insertFreezeFrameAtPlayhead() {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        val tMs = _state.value.playheadMs
        val videoClip = _state.value.primarySelectedClip?.takeIf { it.kind == StudioClipKind.VIDEO && it.src.isNotBlank() }
            ?: comp.clips.firstOrNull { it.kind == StudioClipKind.VIDEO && it.src.isNotBlank() && tMs > it.startMs && tMs < it.endMs }
            ?: comp.clips.firstOrNull { it.kind == StudioClipKind.VIDEO && it.src.isNotBlank() }
            ?: run {
                setNotice(tr("当前工程没有可定格的视频片段", "No video clip available to freeze"))
                return
            }

        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val freezeRel = withContext(Dispatchers.IO) {
                val srcFile = File(proj.projectDir, videoClip.src).takeIf { it.isFile }
                    ?: runCatching { MediaPathResolver.resolveExistingFile(ctx, videoClip.src) }.getOrNull()
                    ?: return@withContext null
                val freezeDir = File(proj.projectDir, "assets/freeze").apply { mkdirs() }
                val mediaMs = (videoClip.mediaInMs + ((tMs - videoClip.startMs) * videoClip.playbackRate).roundToLong()).coerceAtLeast(0L)
                val outName = "${videoClip.domId.ifBlank { "clip" }}-${mediaMs}ms.png"
                val outFile = File(freezeDir, outName)
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(srcFile.absolutePath)
                    val bmp = mmr.getFrameAtTime(mediaMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: mmr.getFrameAtTime(mediaMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: return@withContext null
                    FileOutputStream(outFile).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
                    bmp.recycle()
                    "assets/freeze/$outName"
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { mmr.release() }
                }
            }
            _state.update { it.copy(isBusy = false) }
            if (freezeRel == null) {
                setNotice(tr("定格帧提取失败", "Failed to extract freeze frame"))
                return@launch
            }
            val official = sourceBridge?.applyFreezeFrame(
                html = comp.rawHtml,
                target = StudioSourceCoreBridge.targetByHfOrId(videoClip.hfId, videoClip.domId),
                playheadSec = tMs / 1000.0,
                imageSrc = freezeRel,
                holdSeconds = 2.0,
            )
            if (official != null) {
                commitHtmlChange("Freeze frame", official.first, listOfNotNull(videoClip.hfId, official.second))
                return@launch
            }
            // Fallback when playhead sits at clip boundary (not strictly inside): insert still via SDK addElement
            val startSec = formatSecAttr(tMs / 1000.0)
            val id = "freeze-${System.currentTimeMillis() % 10000}"
            val tag = """<img id="$id" class="clip" src="$freezeRel" data-start="$startSec" data-duration="2" data-track-index="${videoClip.trackIndex + 1}" data-timeline-label="Freeze" style="position:absolute;left:0px;top:0px;width:${comp.width}px;height:${comp.height}px;object-fit:cover;z-index:20" />"""
            dispatchSdk("Freeze frame", emptyList(), StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to tag))
        }
    }

    /** Inserts text layer at current playhead via official SDK `addElement` (auto-mints `data-hf-id`). */
    fun insertTextLayer(initialText: String = tr("双击编辑文字", "Double-tap to edit")) {
        val comp = _state.value.composition ?: return
        val startSec = formatSecAttr(_state.value.playheadMs / 1000.0)
        val id = "text-${System.currentTimeMillis() % 10000}"
        val nextTrack = (comp.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
        val left = (comp.width * 0.1).toInt()
        val top = (comp.height * 0.42).toInt()
        val width = (comp.width * 0.8).toInt()
        val fontSize = (minOf(comp.width, comp.height) * 0.065).toInt().coerceIn(32, 92)
        val tag = """<div id="$id" class="clip" data-start="$startSec" data-duration="3" data-track-index="$nextTrack" style="position:absolute;left:${left}px;top:${top}px;width:${width}px;text-align:center;font-size:${fontSize}px;font-weight:700;color:#ffffff;z-index:30">${escapeHtml(initialText)}</div>"""
        dispatchSdk("Add text layer", emptyList(), StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to tag))
    }

    /** Imports local gallery URIs directly in ONE atomic SDK batch + queues serial short-GOP proxies. */
    fun importLocalMediaUris(uris: List<Uri>) {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        if (uris.isEmpty()) return

        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val addOps = ArrayList<JSONObject>()
            var cursorStartSec = _state.value.playheadMs / 1000.0
            var nextTrack = (comp.clips.maxOfOrNull { it.trackIndex } ?: -1) + 1

            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val mime = ctx.contentResolver.getType(uri).orEmpty().lowercase(Locale.US)
                    val resolvedFile = runCatching { MediaPathResolver.resolveExistingFile(ctx, uri.toString()) }.getOrNull()
                    val srcRef = resolvedFile?.let { file ->
                        val canonProj = runCatching { proj.projectDir.canonicalPath }.getOrDefault(proj.projectDir.absolutePath)
                        val canonFile = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                        if (canonFile.startsWith("$canonProj/")) {
                            file.relativeTo(proj.projectDir).path.replace(File.separatorChar, '/')
                        } else {
                            file.absolutePath
                        }
                    } ?: uri.toString()

                    val id = "media-${System.currentTimeMillis() % 100000}-${addOps.size}"
                    val elementHtml = when {
                        mime.startsWith("video/") -> {
                            val durSec = probeMediaDurationSec(ctx, uri, resolvedFile).coerceIn(1.0, 120.0)
                            if (resolvedFile != null) proxyTranscoder?.enqueueIfNeeded(resolvedFile)
                            val tag = """<video id="$id" class="clip" src="${escapeHtml(srcRef)}" data-start="${formatSecAttr(cursorStartSec)}" data-duration="${formatSecAttr(durSec)}" data-track-index="$nextTrack" playsinline style="position:absolute;left:0px;top:0px;width:${comp.width}px;height:${comp.height}px;object-fit:cover;z-index:1"></video>"""
                            cursorStartSec += durSec
                            tag
                        }
                        mime.startsWith("audio/") -> {
                            val durSec = probeMediaDurationSec(ctx, uri, resolvedFile).coerceIn(1.0, 300.0)
                            """<audio id="$id" class="clip" src="${escapeHtml(srcRef)}" data-start="${formatSecAttr(cursorStartSec)}" data-duration="${formatSecAttr(durSec)}" data-track-index="${nextTrack + 1}"></audio>"""
                        }
                        else -> {
                            val tag = """<img id="$id" class="clip" src="${escapeHtml(srcRef)}" data-start="${formatSecAttr(cursorStartSec)}" data-duration="3" data-track-index="$nextTrack" style="position:absolute;left:0px;top:0px;width:${comp.width}px;height:${comp.height}px;object-fit:cover;z-index:5" />"""
                            cursorStartSec += 3.0
                            tag
                        }
                    }
                    addOps.add(StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to elementHtml))
                    nextTrack++
                }
            }
            _state.update { it.copy(isBusy = false) }
            dispatchSdkList("Import media (${uris.size})", emptyList(), addOps)
        }
    }

    // ---- Variables (Full SDK CRUD: declare / update / remove / setValue), Catalog/SFX, Captions, Color/VFX, Audio/Beat, MotionBlur, GSAP ----

    fun declareNewVariable(rawId: String, label: String, type: String, defaultValue: String) {
        val cleanId = rawId.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "_")
        if (cleanId.isEmpty()) return
        val sdkType = when (type) {
            "color", "number", "boolean" -> type
            else -> "string"
        }
        val decl = JSONObject()
            .put("id", cleanId)
            .put("type", sdkType)
            .put("label", label.ifBlank { cleanId })
            .put("default", coerceVarDefault(sdkType, defaultValue))
        dispatchSdk(
            label = "Declare variable $cleanId",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("declareVariable", "declaration" to decl),
        )
    }

    fun updateVariableDeclaration(id: String, label: String, type: String, defaultValue: String) {
        val sdkType = when (type) {
            "color", "number", "boolean" -> type
            else -> "string"
        }
        val decl = JSONObject()
            .put("id", id)
            .put("type", sdkType)
            .put("label", label.ifBlank { id })
            .put("default", coerceVarDefault(sdkType, defaultValue))
        dispatchSdk(
            label = "Update variable $id",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("updateVariableDeclaration", "id" to id, "declaration" to decl),
        )
    }

    fun removeVariableDeclaration(id: String) {
        dispatchSdk(
            label = "Remove variable $id",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("removeVariableDeclaration", "id" to id),
        )
    }

    private fun coerceVarDefault(sdkType: String, raw: String): Any = when (sdkType) {
        "number" -> raw.toDoubleOrNull() ?: 0.0
        "boolean" -> raw.equals("true", ignoreCase = true) || raw == "1"
        else -> raw
    }

    fun saveVariables(values: Map<String, String>) {
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                StudioAtomicFileStore.writeRenderVariables(proj.projectDir, values)
            }
            val ops = ArrayList<JSONObject>()
            val declaredMap = comp.variables.associateBy { it.name }
            for ((k, v) in values) {
                val decl = declaredMap[k]
                if (decl != null) {
                    ops.add(StudioSourceCoreBridge.sdkOp("setVariableValue", "id" to k, "value" to coerceVarDefault(decl.type, v)))
                }
            }
            ops.add(
                StudioSourceCoreBridge.sdkOp(
                    "setAttribute",
                    "target" to StudioSourceCoreBridge.ROOT_TARGET,
                    "name" to "data-variable-values",
                    "value" to JSONObject(values).toString(),
                ),
            )
            val res = sourceBridge?.dispatchOps(comp.rawHtml, JSONArray(ops))
            if (res != null && res.ok && res.html != comp.rawHtml) {
                commitHtmlChange("Update variables", res.html, emptyList())
            } else {
                reloadCurrentCompositionFromDisk(proj.projectDir, tr("变量已保存", "Variables saved"))
            }
        }
    }

    fun installCatalogItem(item: StudioCatalogItem) {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val result = withContext(Dispatchers.IO) {
                StudioRegistryUnpacker.installRegistryItem(ctx, proj.projectDir, item.name)
            }
            _state.update { it.copy(isBusy = false) }
            if (!result.ok || result.entryRelativePath == null) {
                setNotice(result.error ?: tr("安装组件失败", "Failed to install item"))
                return@launch
            }
            if (result.isMountableSubComposition || result.entryRelativePath.endsWith(".html", ignoreCase = true)) {
                val startSec = formatSecAttr(_state.value.playheadMs / 1000.0)
                val durSec = formatSecAttr((result.durationSec ?: 4.0).coerceIn(0.5, 60.0))
                val id = "comp-${item.name.take(18)}-${System.currentTimeMillis() % 1000}"
                val nextTrack = (comp.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
                val tag = """<div id="$id" class="clip" data-composition-src="${result.entryRelativePath}" data-start="$startSec" data-duration="$durSec" data-track-index="$nextTrack" style="position:absolute;left:0px;top:0px;width:${comp.width}px;height:${comp.height}px;z-index:25"></div>"""
                dispatchSdk("Add ${item.title}", emptyList(), StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to tag))
            } else {
                setNotice(tr("已安装到 ${result.entryRelativePath}", "Installed to ${result.entryRelativePath}"))
            }
        }
    }

    fun auditionBundledSfx(sfx: StudioSfxItem) {
        audioEngine?.auditionBundledSfx(sfx.assetPath)
    }

    fun insertBundledSfx(sfx: StudioSfxItem) {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        scope.launch {
            val relPath = withContext(Dispatchers.IO) {
                StudioRegistryUnpacker.copyBundledSfxToProject(ctx, proj.projectDir, sfx)
            } ?: return@launch
            val startSec = formatSecAttr(_state.value.playheadMs / 1000.0)
            val id = "sfx-${sfx.name}-${System.currentTimeMillis() % 1000}"
            val nextTrack = (comp.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
            val tag = """<audio id="$id" class="clip" src="$relPath" data-start="$startSec" data-duration="2" data-track-index="$nextTrack"></audio>"""
            dispatchSdk("Add SFX ${sfx.label}", emptyList(), StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to tag))
        }
    }

    fun applyCaptions(
        words: List<StudioCaptionWord>,
        fontSizePx: Int,
        textColor: String,
        activeColor: String,
        animationPreset: String,
        wordsPerGroup: Int,
        verticalPosition: String = "bottom",
        backgroundPill: Boolean = false,
        fontWeight: Int = 700,
    ) {
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        if (words.isEmpty()) return
        scope.launch {
            val styleOverride = JSONObject()
                .put("fontSize", fontSizePx)
                .put("fontWeight", fontWeight)
                .put("color", textColor)
                .put("activeColor", activeColor)
                .apply {
                    if (backgroundPill) {
                        put("backgroundColor", "rgba(0,0,0,0.68)")
                        put("padding", "10px 22px")
                        put("borderRadius", "14px")
                    }
                }
            val containerOverride = JSONObject().apply {
                when (verticalPosition) {
                    "top" -> put("top", "10%").put("bottom", "auto")
                    "middle" -> put("top", "50%").put("bottom", "auto").put("transform", "translateY(-50%)")
                    else -> put("bottom", "12%").put("top", "auto")
                }
            }
            val capHtml = sourceBridge?.generateCaptionCompositionHtml(
                words = words,
                width = comp.width,
                height = comp.height,
                durationSec = comp.durationMs / 1000.0,
                wordsPerGroup = wordsPerGroup,
                styleOverride = styleOverride,
                containerOverride = containerOverride,
                animationPreset = animationPreset,
            ) ?: return@launch

            withContext(Dispatchers.IO) {
                StudioAtomicFileStore.writeTextAtomic(File(proj.projectDir, "compositions/captions.html"), capHtml)
            }
            _state.update { it.copy(captionWords = words) }

            val alreadyMounted = comp.clips.any { it.subCompositionSrc == "compositions/captions.html" }
            if (!alreadyMounted) {
                val nextTrack = (comp.clips.maxOfOrNull { it.trackIndex } ?: 0) + 1
                val mount = """<div id="captions-layer" class="clip" data-composition-src="compositions/captions.html" data-start="0" data-duration="${formatSecAttr(comp.durationMs / 1000.0)}" data-track-index="$nextTrack" style="position:absolute;inset:0;z-index:40"></div>"""
                dispatchSdk("Generate captions", emptyList(), StudioSourceCoreBridge.sdkOp("addElement", "parent" to StudioSourceCoreBridge.ROOT_TARGET, "index" to 999_999, "html" to mount))
            } else {
                _state.update { it.copy(reloadVersion = it.reloadVersion + 1) }
                setNotice(tr("字幕已更新", "Captions updated"))
            }
        }
    }

    fun applyColorGrading(targetClip: StudioTimelineClip?, gradingJson: JSONObject?) {
        val target = if (targetClip != null) StudioSourceCoreBridge.targetId(targetClip.hfId, targetClip.domId) else StudioSourceCoreBridge.ROOT_TARGET
        dispatchSdk(
            label = "Update color grading",
            targetHfIds = listOfNotNull(targetClip?.hfId),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-color-grading", "value" to gradingJson?.toString()),
            onCommitted = { mainHandler.postDelayed({ sampleScopeHistogram() }, 240L) },
        )
    }

    fun applyVfxChain(targetClip: StudioTimelineClip?, vfxChainObj: JSONObject?) {
        val target = if (targetClip != null) StudioSourceCoreBridge.targetId(targetClip.hfId, targetClip.domId) else StudioSourceCoreBridge.ROOT_TARGET
        dispatchSdk(
            label = "Update VFX chain",
            targetHfIds = listOfNotNull(targetClip?.hfId),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to target, "name" to "data-vfx-chain", "value" to vfxChainObj?.toString()),
            onCommitted = { mainHandler.postDelayed({ sampleScopeHistogram() }, 240L) },
        )
    }

    fun applyAudioSettings(
        clip: StudioTimelineClip,
        volume: Double,
        playbackRate: Double,
        fadeInSec: Double = 0.0,
        fadeOutSec: Double = 0.0,
        autoDuck: Boolean,
        fxChainObj: JSONObject?,
    ) {
        val hasNodes = (fxChainObj?.optJSONArray("nodes")?.length() ?: 0) > 0
        patchElementAttributes(
            hfId = clip.hfId,
            domId = clip.domId,
            label = "Update audio FX",
            attrs = mapOf(
                "data-volume" to String.format(Locale.US, "%.2f", volume.coerceIn(0.0, 3.98)),
                "data-playback-rate" to String.format(Locale.US, "%.2f", playbackRate.coerceIn(0.25, 4.0)),
                "data-fade-in" to if (fadeInSec > 0.01) formatSecAttr(fadeInSec) else null,
                "data-fade-out" to if (fadeOutSec > 0.01) formatSecAttr(fadeOutSec) else null,
                "data-auto-duck" to if (autoDuck) "true" else null,
                "data-fx-chain" to if (hasNodes) fxChainObj?.toString() else null,
            ),
        )
    }

    /** Snaps selected clip start to the nearest detected BPM beat timestamp. */
    fun snapSelectedClipToNearestBeat() {
        val clip = _state.value.primarySelectedClip ?: return
        val beats = _state.value.audioReport?.beatsMs.orEmpty()
        if (beats.isEmpty()) {
            setNotice(tr("当前没有检测到节拍点", "No BPM beats detected yet"))
            return
        }
        val nearest = beats.minByOrNull { kotlin.math.abs(it - clip.startMs) } ?: return
        moveClip(clip, nearest, clip.trackIndex)
    }

    /** Splits the selected clip sequentially at up to 8 interior BPM beat markers. */
    fun splitSelectedClipOnBeats() {
        val clip = _state.value.primarySelectedClip ?: return
        val comp = _state.value.composition ?: return
        val beats = _state.value.audioReport?.beatsMs.orEmpty()
            .filter { it > clip.startMs + 250L && it < clip.endMs - 250L }
            .sorted()
            .take(8)
        if (beats.isEmpty()) {
            setNotice(tr("当前片段范围内没有可切分的节拍点", "No beat points inside selected clip"))
            return
        }
        scope.launch {
            var html = comp.rawHtml
            var curTarget = StudioSourceCoreBridge.targetByHfOrId(clip.hfId, clip.domId)
            var curStart = clip.startMs / 1000.0
            var curEnd = clip.endMs / 1000.0
            var curMediaStart = clip.mediaInMs / 1000.0
            var splitCount = 0
            for (beatMs in beats) {
                val beatSec = beatMs / 1000.0
                if (beatSec <= curStart + 0.15 || beatSec >= curEnd - 0.15) continue
                val newId = "${clip.domId.ifBlank { "clip" }}-b${splitCount + 1}-${System.currentTimeMillis() % 1000}"
                val res = sourceBridge?.splitElement(
                    html = html,
                    target = curTarget,
                    splitTimeSec = beatSec,
                    newId = newId,
                    fallbackStartSec = curStart,
                    fallbackDurationSec = (curEnd - curStart).coerceAtLeast(0.2),
                    fallbackTrack = clip.trackIndex,
                    playbackStartSec = curMediaStart,
                    playbackRate = clip.playbackRate,
                ) ?: break
                if (!res.matched || res.refusal != null) break
                html = res.html
                splitCount++
                curMediaStart += (beatSec - curStart) * clip.playbackRate
                curStart = beatSec
                curTarget = JSONObject().put("id", res.newId ?: newId)
            }
            if (splitCount > 0) {
                commitHtmlChange("Beat split ($splitCount)", html, listOf(clip.hfId))
                setNotice(tr("已按节拍切分 $splitCount 刀", "Split $splitCount cuts on beats"))
            }
        }
    }

    fun applyMotionBlur(
        enabled: Boolean,
        shutter: Double,
        samples: Int,
        workingSpace: String,
    ) {
        val root = StudioSourceCoreBridge.ROOT_TARGET
        dispatchSdk(
            label = "Update motion blur",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to root, "name" to "data-motion-blur", "value" to if (enabled) "on" else "off"),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to root, "name" to "data-motion-blur-shutter", "value" to String.format(Locale.US, "%.2f", shutter)),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to root, "name" to "data-motion-blur-samples", "value" to samples.coerceIn(2, 32).toString()),
            StudioSourceCoreBridge.sdkOp("setAttribute", "target" to root, "name" to "data-motion-blur-working-space", "value" to workingSpace),
        )
    }

    /** Per-element motion blur override (`"off"` to exempt, `"on"` to force, `null` to inherit). */
    fun applyMotionBlurForClip(clip: StudioTimelineClip, mode: String?) {
        patchElementAttributes(
            hfId = clip.hfId,
            domId = clip.domId,
            label = "Layer motion blur",
            attrs = mapOf("data-motion-blur" to mode),
        )
    }

    fun addGsapAnimationForSelected(method: String, props: JSONObject, durationSec: Double, ease: String) {
        val clip = _state.value.primarySelectedClip ?: return
        val tween = JSONObject()
            .put("method", method)
            .put("position", _state.value.playheadMs / 1000.0)
            .put("duration", durationSec)
            .put("ease", ease)
            .put("properties", props)
        dispatchSdk(
            label = "Add animation",
            targetHfIds = listOf(clip.hfId),
            StudioSourceCoreBridge.sdkOp("addGsapTween", "target" to StudioSourceCoreBridge.targetId(clip.hfId, clip.domId), "tween" to tween),
        )
    }

    fun updateGsapAnimationById(
        animationId: String,
        durationSec: Double? = null,
        positionSec: Double? = null,
        ease: String? = null,
    ) {
        val props = JSONObject().apply {
            if (durationSec != null && durationSec.isFinite() && durationSec > 0.0) put("duration", durationSec)
            if (positionSec != null && positionSec.isFinite() && positionSec >= 0.0) put("position", positionSec)
            if (!ease.isNullOrBlank()) put("ease", ease)
        }
        dispatchSdk(
            label = "Edit animation",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("setGsapTween", "animationId" to animationId, "properties" to props),
        )
    }

    fun addKeyframeAtPlayheadForAnimation(animation: StudioGsapAnimationItem, props: JSONObject, ease: String? = null) {
        val playSec = _state.value.playheadMs / 1000.0
        val pct = (((playSec - animation.positionSec) / animation.durationSec.coerceAtLeast(0.05)) * 100.0)
            .coerceIn(0.0, 100.0)
        dispatchSdk(
            label = "Add keyframe",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("addGsapKeyframe", "animationId" to animation.id, "position" to pct, "value" to props),
        )
    }

    fun convertAnimationToKeyframes(animationId: String) {
        dispatchSdk(
            label = "Convert to keyframes",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("convertToKeyframes", "animationId" to animationId),
        )
    }

    fun setAnimationArcPath(animationId: String, enabled: Boolean, autoRotate: Boolean = false) {
        val cfg = JSONObject()
            .put("enabled", enabled)
            .put("autoRotate", autoRotate)
            .put("segments", JSONArray().put(JSONObject().put("curviness", 1.25)))
        dispatchSdk(
            label = if (enabled) "Enable curved arc path" else "Disable arc path",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("setArcPath", "animationId" to animationId, "config" to cfg),
        )
    }

    fun removeGsapAnimationById(animationId: String) {
        dispatchSdk(
            label = "Remove animation",
            targetHfIds = emptyList(),
            StudioSourceCoreBridge.sdkOp("removeGsapTween", "animationId" to animationId),
        )
    }

    fun commitRecordedMotionPath(
        clip: StudioTimelineClip,
        startSec: Double,
        totalDurationSec: Double,
        samples: List<Pair<Double, Pair<Float, Float>>>,
    ) {
        if (samples.size < 2) return
        val selector = if (clip.hfId.isNotBlank() && !clip.hfId.startsWith("el-")) {
            "[data-hf-id=\"${clip.hfId}\"]"
        } else {
            "#${clip.domId}"
        }
        scope.launch {
            val arr = JSONArray()
            for ((t, pt) in samples) {
                arr.put(
                    JSONObject()
                        .put("time", t)
                        .put("properties", JSONObject().put("x", pt.first.toDouble()).put("y", pt.second.toDouble())),
                )
            }
            val safeDur = totalDurationSec.coerceAtLeast(0.2)
            val fitted = sourceBridge?.fitGestureMotionPath(arr, safeDur) ?: return@launch
            if (fitted.length() < 2) return@launch
            val kfs = JSONArray()
            for (i in 0 until fitted.length()) {
                val k = fitted.optJSONObject(i) ?: continue
                kfs.put(
                    JSONObject()
                        .put("percentage", k.optDouble("percentage", 0.0))
                        .put("properties", k.optJSONObject("properties") ?: JSONObject())
                        .apply { k.optString("ease", "").takeIf { it.isNotBlank() }?.let { put("ease", it) } },
                )
            }
            _state.update { it.copy(recordingMotionPath = false) }
            dispatchSdk(
                label = "Record motion path",
                targetHfIds = listOf(clip.hfId),
                StudioSourceCoreBridge.sdkOp(
                    "addWithKeyframes",
                    "targetSelector" to selector,
                    "position" to startSec,
                    "duration" to safeDur,
                    "keyframes" to kfs,
                ),
            )
        }
    }

    fun saveSlideshowSlides(slides: List<StudioSlideshowSlide>) {
        val comp = _state.value.composition ?: return
        val jsonText = StudioTimelineParser.serializeSlideshowJson(slides)
        val scriptTag = "<script type=\"application/hyperframes-slideshow+json\">\n$jsonText\n</script>"
        val regex = Regex("""<script\s+type=["']application/hyperframes-slideshow\+json["'][^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
        val nextHtml = if (regex.containsMatchIn(comp.rawHtml)) {
            regex.replace(comp.rawHtml) { scriptTag }
        } else {
            val bodyEnd = comp.rawHtml.lastIndexOf("</body>", ignoreCase = true)
            if (bodyEnd >= 0) comp.rawHtml.substring(0, bodyEnd) + "\n$scriptTag\n" + comp.rawHtml.substring(bodyEnd)
            else comp.rawHtml + "\n$scriptTag\n"
        }
        commitHtmlChange("Update slideshow", nextHtml, emptyList())
    }

    // ---- Real Lint Check, Hardware Render Export (projectDir + MediaJobManager), PDF & Portable Bundle ----

    fun runLintCheck() {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        scope.launch {
            _state.update { it.copy(lintChecking = true) }
            val issues = withContext(Dispatchers.IO) {
                runCatching {
                    val spec = JSONObject().put("projectDir", proj.projectDir.absolutePath)
                    val res = PiStudioEngine.check(ctx, spec)
                    val arr = res.optJSONArray("issues") ?: JSONArray()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            add(
                                StudioLintIssueItem(
                                    severity = o.optString("severity", "warning"),
                                    rule = o.optString("rule", "check"),
                                    message = o.optString("message", ""),
                                    fix = o.optString("fix", ""),
                                    timeMs = if (o.has("timeMs") && !o.isNull("timeMs")) o.optLong("timeMs") else null,
                                ),
                            )
                        }
                    }
                }.getOrElse { err ->
                    listOf(StudioLintIssueItem("error", "check_failed", err.message ?: "Check failed"))
                }
            }
            _state.update { it.copy(lintIssues = issues, lintChecking = false) }
        }
    }

    fun startHardwareExport(quality: String = "balanced", saveToGallery: Boolean = false) {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        if (_state.value.exportJob.isRunning) return

        val rendersDir = File(proj.projectDir, "renders").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val outMp4 = File(rendersDir, "render_$stamp.mp4")

        scope.launch {
            _state.update {
                it.copy(
                    exportJob = StudioExportJobState(
                        isRunning = true,
                        progress = 1,
                        stage = tr("准备硬件编码", "Preparing hardware encoder"),
                    ),
                )
            }
            val startResult = withContext(Dispatchers.IO) {
                runCatching {
                    val spec = JSONObject()
                        .put("projectDir", proj.projectDir.absolutePath)
                        .put("outputPath", outMp4.absolutePath)
                        .put("quality", quality)
                        .put("saveToGallery", saveToGallery)
                    PiStudioEngine.startRender(ctx, spec, previewMode = false)
                }
            }
            startResult.fold(
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            exportJob = StudioExportJobState(
                                isRunning = false,
                                error = err.message ?: tr("导出启动失败", "Failed to start export"),
                            ),
                        )
                    }
                },
                onSuccess = { json ->
                    val jobId = json.optString("jobId", "")
                    if (jobId.isBlank()) {
                        _state.update { it.copy(exportJob = StudioExportJobState(isRunning = false, error = "Missing jobId")) }
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            exportJob = StudioExportJobState(
                                jobId = jobId,
                                isRunning = true,
                                progress = 2,
                                stage = json.optString("stage", "rendering"),
                            ),
                        )
                    }
                    pollExportJob(proj.projectDir, jobId, outMp4, comp.width, comp.height, comp.durationMs, quality)
                },
            )
        }
    }

    fun cancelHardwareExport() {
        val jobId = _state.value.exportJob.jobId
        if (jobId.isBlank()) return
        runCatching { MediaJobManager.cancel(jobId) }
        exportPollJob?.cancel()
        exportPollJob = null
        _state.update {
            it.copy(
                exportJob = StudioExportJobState(
                    jobId = jobId,
                    isRunning = false,
                    stage = tr("已取消", "Cancelled"),
                ),
            )
        }
    }

    private fun pollExportJob(
        projectDir: File,
        jobId: String,
        outMp4: File,
        width: Int,
        height: Int,
        durationMs: Long,
        quality: String,
    ) {
        exportPollJob?.cancel()
        exportPollJob = scope.launch {
            while (isActive) {
                val handle = MediaJobManager.get(jobId)
                if (handle == null) {
                    _state.update { it.copy(exportJob = it.exportJob.copy(isRunning = false)) }
                    break
                }
                when (handle.status) {
                    MediaJobManager.Status.QUEUED, MediaJobManager.Status.RUNNING -> {
                        _state.update {
                            it.copy(
                                exportJob = StudioExportJobState(
                                    jobId = jobId,
                                    isRunning = true,
                                    progress = handle.progress.coerceIn(1, 99),
                                    stage = handle.stage,
                                ),
                            )
                        }
                    }
                    MediaJobManager.Status.COMPLETED -> {
                        val finalFile = handle.output?.optString("outputPath", "")
                            ?.takeIf { it.isNotBlank() }
                            ?.let { File(it) }
                            ?.takeIf { it.isFile } ?: outMp4
                        withContext(Dispatchers.IO) {
                            val metaFile = File(finalFile.parentFile, "${finalFile.nameWithoutExtension}.meta.json")
                            val meta = JSONObject()
                                .put("jobId", jobId)
                                .put("createdAtMs", System.currentTimeMillis())
                                .put("width", width)
                                .put("height", height)
                                .put("durationMs", durationMs)
                                .put("quality", quality)
                            StudioAtomicFileStore.writeTextAtomic(metaFile, meta.toString(2) + "\n")
                        }
                        val renders = withContext(Dispatchers.IO) { StudioProjectScanner.listRenders(projectDir) }
                        _state.update {
                            it.copy(
                                renders = renders,
                                exportJob = StudioExportJobState(
                                    jobId = jobId,
                                    isRunning = false,
                                    progress = 100,
                                    stage = tr("导出完成", "Export complete"),
                                    outputPath = finalFile.absolutePath,
                                ),
                                statusNotice = tr("成片已保存至 renders/", "Export saved to renders/"),
                            )
                        }
                        break
                    }
                    MediaJobManager.Status.FAILED -> {
                        _state.update {
                            it.copy(
                                exportJob = StudioExportJobState(
                                    jobId = jobId,
                                    isRunning = false,
                                    error = handle.error ?: tr("导出失败", "Export failed"),
                                ),
                            )
                        }
                        break
                    }
                    MediaJobManager.Status.CANCELLED -> {
                        _state.update {
                            it.copy(
                                exportJob = StudioExportJobState(
                                    jobId = jobId,
                                    isRunning = false,
                                    stage = tr("已取消", "Cancelled"),
                                ),
                            )
                        }
                        break
                    }
                }
                delay(250L)
            }
        }
    }

    fun exportSlideshowPdf() {
        val ctx = appContext ?: return
        val proj = _state.value.project ?: return
        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val outPdf = File(proj.projectDir, "renders/slides_${System.currentTimeMillis()}.pdf").apply {
                parentFile?.mkdirs()
            }
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val spec = JSONObject()
                        .put("projectDir", proj.projectDir.absolutePath)
                        .put("outputPath", outPdf.absolutePath)
                    PiStudioEngine.pdf(ctx, spec)
                }
            }
            _state.update {
                it.copy(
                    isBusy = false,
                    statusNotice = res.fold(
                        onSuccess = { tr("PDF 已导出至 renders/", "PDF exported to renders/") },
                        onFailure = { err -> err.message ?: tr("PDF 导出失败", "PDF export failed") },
                    ),
                )
            }
        }
    }

    fun saveRenderToGallery(mp4: File) {
        val ctx = appContext ?: return
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { MediaLibraryEngine.saveToGallery(ctx, mp4.absolutePath, mp4.name, "Studio") }
            }
            setNotice(
                res.fold(
                    onSuccess = { tr("已保存到系统相册", "Saved to device gallery") },
                    onFailure = { err -> err.message ?: tr("保存相册失败", "Failed to save to gallery") },
                ),
            )
        }
    }

    /** Exports a portable desktop-compatible zip (including standard `package.json` for `npx hyperframes`). */
    fun exportPortableDesktopBundle() {
        val proj = _state.value.project ?: return
        scope.launch {
            _state.update { it.copy(isBusy = true) }
            val outZip = File(proj.projectDir, "renders/${proj.slug}-portable.zip").apply {
                parentFile?.mkdirs()
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    ZipOutputStream(FileOutputStream(outZip)).use { zos ->
                        proj.projectDir.walkTopDown()
                            .onEnter { dir -> dir == proj.projectDir || !StudioProjectScanner.isIgnoredDirectoryName(dir.name) }
                            .filter { it.isFile && !it.name.endsWith(".tmp") }
                            .forEach { file ->
                                val rel = file.relativeTo(proj.projectDir).path.replace(File.separatorChar, '/')
                                zos.putNextEntry(ZipEntry(rel))
                                file.inputStream().use { it.copyTo(zos) }
                                zos.closeEntry()
                            }
                        if (!File(proj.projectDir, "package.json").isFile) {
                            val pkg = JSONObject()
                                .put("name", proj.slug)
                                .put("private", true)
                                .put(
                                    "scripts",
                                    JSONObject()
                                        .put("preview", "npx hyperframes preview")
                                        .put("render", "npx hyperframes render")
                                        .put("check", "npx hyperframes check"),
                                )
                                .toString(2) + "\n"
                            zos.putNextEntry(ZipEntry("package.json"))
                            zos.write(pkg.toByteArray(Charsets.UTF_8))
                            zos.closeEntry()
                        }
                    }
                    true
                }.getOrDefault(false)
            }
            _state.update {
                it.copy(
                    isBusy = false,
                    statusNotice = if (ok) {
                        tr("便携工程包已生成：${outZip.name}", "Portable bundle ready: ${outZip.name}")
                    } else {
                        tr("便携包导出失败", "Failed to export portable bundle")
                    },
                )
            }
        }
    }

    /**
     * Builds structured human-AI handoff prompt matching upstream `domEditingAgentPrompt.ts`
     * (`## HyperFrames element edit request v1`) and records a turn in `.hyperframes/app-history.jsonl`.
     */
    fun buildAiHandoffMessage(userInstruction: String, annotatedSnapshotPath: String? = null): String {
        val s = _state.value
        val proj = s.project ?: return userInstruction
        val comp = s.composition
        val recentEdits = projectHistory?.recentPersonSummary().orEmpty()
        StudioAtomicFileStore.appendAppHistory(
            proj.projectDir,
            StudioAppHistoryEntry(
                timestampMs = System.currentTimeMillis(),
                source = "studio",
                summary = userInstruction.ifBlank { "Studio AI edit" },
                playheadMs = s.playheadMs,
                selectedHfIds = s.selectedHfIds.toList(),
            ),
        )
        val playheadSec = String.format(Locale.US, "%.2fs", s.playheadMs / 1000.0)
        val compW = comp?.width ?: 1080
        val compH = comp?.height ?: 1920

        return buildString {
            appendLine("## HyperFrames element edit request v1")
            appendLine("Schema version: 1")
            appendLine()
            appendLine(userInstruction.trim().ifBlank { "Edit this HyperFrames composition according to the context below." })
            appendLine()
            appendLine("Project directory: ${proj.projectDir.absolutePath}")
            appendLine("Composition: ${s.activeRelativeHtml} (${compW}×${compH})")
            appendLine("Playback time: $playheadSec")
            if (!annotatedSnapshotPath.isNullOrBlank()) {
                appendLine("Annotated frame screenshot (read this image first to see numbered pins/boxes): $annotatedSnapshotPath")
            }

            // Selected element details (exact upstream `buildElementInfoLines` format)
            val ov = s.selectedOverlay
            val clip = s.primarySelectedClip
            if (ov != null || clip != null) {
                val hfId = ov?.hfId?.ifBlank { null } ?: clip?.hfId.orEmpty()
                val domId = ov?.domId?.ifBlank { null } ?: clip?.domId.orEmpty()
                val selector = when {
                    hfId.isNotBlank() && !hfId.startsWith("el-") -> "[data-hf-id=\"$hfId\"]"
                    domId.isNotBlank() -> "#$domId"
                    else -> "(none)"
                }
                appendLine("DOM id: ${domId.ifBlank { "(none)" }}")
                appendLine("Selector: $selector")
                appendLine("Tag: ${ov?.tag?.ifBlank { null } ?: clip?.tag ?: "element"}")
                if (ov != null) {
                    val bx = (ov.leftNorm * compW).roundToInt()
                    val by = (ov.topNorm * compH).roundToInt()
                    val bw = (ov.widthNorm * compW).roundToInt()
                    val bh = (ov.heightNorm * compH).roundToInt()
                    appendLine("Bounds: x=$bx, y=$by, width=$bw, height=$bh")
                }
                val textVal = ov?.textContent?.ifBlank { null } ?: clip?.textContent.orEmpty()
                if (textVal.isNotBlank()) appendLine("Text: $textVal")
                if (clip != null && clip.src.isNotBlank()) appendLine("Source (media): ${clip.src}")
                if (clip != null && clip.inlineStyle.isNotBlank()) {
                    appendLine("Inline styles: ${clip.inlineStyle}")
                }
            }

            // Visual canvas annotations (numbered pins ①②③ and region callout boxes)
            if (s.annotations.isNotEmpty()) {
                appendLine()
                appendLine("Visual canvas annotations (${s.annotations.size}):")
                for (a in s.annotations) {
                    val ts = String.format(Locale.US, "%.2fs", a.timeMs / 1000.0)
                    val ax = (a.leftNorm * compW).roundToInt()
                    val ay = (a.topNorm * compH).roundToInt()
                    val geom = if (a.isBox) {
                        val aw = (a.widthNorm * compW).roundToInt()
                        val ah = (a.heightNorm * compH).roundToInt()
                        "box(x=$ax, y=$ay, w=$aw, h=$ah)"
                    } else {
                        "pin(x=$ax, y=$ay)"
                    }
                    val target = when {
                        a.hitHfId.isNotBlank() && !a.hitHfId.startsWith("el-") -> " [data-hf-id=\"${a.hitHfId}\"]"
                        a.hitDomId.isNotBlank() -> " #${a.hitDomId}"
                        a.hitTag.isNotBlank() -> " <${a.hitTag}>"
                        else -> ""
                    }
                    val txt = if (a.hitText.isNotBlank()) " text=\"${a.hitText}\"" else ""
                    val note = a.note.trim().ifBlank { "(highlight area)" }
                    appendLine("  #${a.number} @ $ts $geom$target$txt -> $note")
                }
            }

            if (recentEdits.isNotBlank()) {
                appendLine()
                appendLine("Recent manual edits in Studio: $recentEdits")
            }

            appendLine()
            appendLine("Guardrails:")
            appendLine("- Make targeted changes to the specified element(s) or annotated region(s) only.")
            appendLine("- Preserve the rest of the composition and its timing unless requested.")
            appendLine("- Prefer existing inline styles or CSS rules; keep all HyperFrames data-* attributes valid.")
        }.trimEnd()
    }

    /**
     * Captures the live preview WebView frame, composites all numbered coral annotations (`① ② ③`
     * pins & dashed callout boxes) directly onto the image, saves to `.hyperframes/annotations/`,
     * and dispatches the structured multimodal edit prompt to AI chat.
     */
    fun captureAnnotatedFrameAndSendToAi(
        overallInstruction: String,
        onSend: (String) -> Unit,
    ) {
        val proj = _state.value.project
        val annotations = _state.value.annotations
        val wv = previewWebView
        if (proj == null || wv == null || annotations.isEmpty()) {
            val msg = buildAiHandoffMessage(overallInstruction)
            _state.update { it.copy(annotationMode = false, annotations = emptyList(), activeAnnotationId = null) }
            onSend(msg)
            return
        }

        scope.launch {
            val bmp = suspendCancellableCoroutine<Bitmap?> { cont ->
                mainHandler.post {
                    val drawn = runCatching {
                        val w = wv.width.coerceAtLeast(1)
                        val h = wv.height.coerceAtLeast(1)
                        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(out)
                        wv.draw(canvas)
                        drawAnnotationsOnCanvas(canvas, w.toFloat(), h.toFloat(), annotations)
                        out
                    }.getOrNull()
                    if (cont.isActive) cont.resume(drawn)
                }
            }

            val savedPath = if (bmp != null) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(proj.projectDir, ".hyperframes/annotations").apply { mkdirs() }
                        val outFile = File(dir, "markup-${System.currentTimeMillis()}.png")
                        FileOutputStream(outFile).use { fos ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 92, fos)
                        }
                        outFile.absolutePath
                    }.getOrNull().also { bmp.recycle() }
                }
            } else {
                null
            }

            val prompt = buildAiHandoffMessage(overallInstruction, annotatedSnapshotPath = savedPath)
            _state.update {
                it.copy(
                    annotationMode = false,
                    annotations = emptyList(),
                    activeAnnotationId = null,
                    activePanel = StudioPanel.None,
                    stageMode = StudioStageMode.Browse,
                )
            }
            onSend(prompt)
        }
    }

    private fun drawAnnotationsOnCanvas(
        canvas: Canvas,
        w: Float,
        h: Float,
        annotations: List<StudioCanvasAnnotation>,
    ) {
        val scale = (minOf(w, h) / 360f).coerceIn(0.8f, 3f)
        val coral = AndroidColor.rgb(255, 90, 95)
        val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = coral
            strokeWidth = 3f * scale
            pathEffect = DashPathEffect(floatArrayOf(10f * scale, 6f * scale), 0f)
        }
        val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = AndroidColor.argb(38, 255, 90, 95)
        }
        val pinFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = coral
        }
        val pinBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = AndroidColor.WHITE
            strokeWidth = 2.2f * scale
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            textSize = 13f * scale
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val r = 13f * scale
        for (a in annotations) {
            val x = a.leftNorm * w
            val y = a.topNorm * h
            val badgeX: Float
            val badgeY: Float
            if (a.isBox) {
                val rect = RectF(x, y, x + a.widthNorm * w, y + a.heightNorm * h)
                canvas.drawRoundRect(rect, 8f * scale, 8f * scale, boxFill)
                canvas.drawRoundRect(rect, 8f * scale, 8f * scale, boxStroke)
                badgeX = rect.left.coerceIn(r, w - r)
                badgeY = rect.top.coerceIn(r, h - r)
            } else {
                badgeX = x.coerceIn(r, w - r)
                badgeY = y.coerceIn(r, h - r)
            }
            canvas.drawCircle(badgeX, badgeY, r, pinFill)
            canvas.drawCircle(badgeX, badgeY, r, pinBorder)
            val fm = textPaint.fontMetrics
            val baseline = badgeY - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(a.number.toString(), badgeX, baseline, textPaint)
        }
    }

    // ---- Internal Helpers ----

    private fun ensureAudioAndBridge(ctx: Context) {
        if (audioEngine == null) {
            audioEngine = StudioPreviewAudioEngine(ctx)
        }
        if (sourceBridge == null) {
            sourceBridge = StudioSourceCoreBridge(ctx) { expr, isAsyncPromise ->
                evaluateOnPreviewWebView(expr, isAsyncPromise)
            }
        }
    }

    private suspend fun evaluateOnPreviewWebView(
        script: String,
        isAsyncPromise: Boolean = false,
    ): String? {
        val wv = previewWebView ?: return null
        if (!isAsyncPromise) {
            return suspendCancellableCoroutine { cont ->
                mainHandler.post {
                    wv.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
        }
        val reqId = "sdk_${fallbackAsyncSeq.incrementAndGet()}"
        val wrapped = "(function(){var id=${JSONObject.quote(reqId)};" +
            "try{Promise.resolve($script).then(" +
            "function(r){window.__piStudioHost&&window.__piStudioHost.onSdkAsync(id,r==null?'':String(r));}," +
            "function(){window.__piStudioHost&&window.__piStudioHost.onSdkAsync(id,'');});" +
            "}catch(_e){window.__piStudioHost&&window.__piStudioHost.onSdkAsync(id,'');}})();"
        return withTimeoutOrNull(12_000L) {
            suspendCancellableCoroutine { cont ->
                fallbackAsyncPending[reqId] = cont
                cont.invokeOnCancellation { fallbackAsyncPending.remove(reqId) }
                mainHandler.post {
                    val activeWv = previewWebView
                    if (activeWv == null) {
                        fallbackAsyncPending.remove(reqId)
                        if (cont.isActive) cont.resume(null)
                    } else {
                        activeWv.evaluateJavascript(wrapped, null)
                    }
                }
            }
        }.also {
            fallbackAsyncPending.remove(reqId)
        }
    }

    private fun commitHtmlChange(label: String, nextHtml: String, targetHfIds: List<String>) {
        val proj = _state.value.project ?: return
        val comp = _state.value.composition ?: return
        val rel = _state.value.activeRelativeHtml
        if (nextHtml == comp.rawHtml) return

        scope.launch {
            withContext(Dispatchers.IO) {
                val targetFile = File(proj.projectDir, rel)
                StudioAtomicFileStore.writeTextAtomic(targetFile, nextHtml)
                projectHistory?.recordPersonStep(label, rel, comp.rawHtml, nextHtml, targetHfIds)
            }
            reloadCurrentCompositionFromDisk(proj.projectDir, null)
        }
    }

    private suspend fun reloadCurrentCompositionFromDisk(projectDir: File, notice: String?) {
        val rel = _state.value.activeRelativeHtml
        val parsed = withContext(Dispatchers.IO) {
            StudioTimelineParser.parseCompositionFile(projectDir, rel)
        } ?: return
        val gsapAnims = sourceBridge?.parseGsapAnimations(parsed.scriptBody).orEmpty()
        val sdkQuery = sourceBridge?.querySession(parsed.rawHtml, parsed.fps)
        proxyTranscoder?.let { enqueueProxiesForComposition(projectDir, parsed, it) }

        _state.update {
            it.copy(
                composition = parsed,
                playheadMs = it.playheadMs.coerceIn(0L, parsed.durationMs),
                reloadVersion = it.reloadVersion + 1,
                canUndo = projectHistory?.canUndo() ?: false,
                canRedo = projectHistory?.canRedo() ?: false,
                historyEntries = projectHistory?.listEntries().orEmpty(),
                gsapAnimations = gsapAnims,
                syncOffsets = sdkQuery?.syncOffsets.orEmpty(),
                statusNotice = notice ?: it.statusNotice,
            )
        }
        delay(160L)
        remeasureSelectedElement()
    }

    private fun enqueueProxiesForComposition(
        projectDir: File,
        comp: StudioParsedComposition,
        transcoder: StudioPreviewProxyTranscoder,
    ) {
        for (clip in comp.clips) {
            if (clip.kind != StudioClipKind.VIDEO || clip.src.isBlank()) continue
            val file = File(projectDir, clip.src).takeIf { it.isFile }
                ?: appContext?.let { ctx -> runCatching { MediaPathResolver.resolveExistingFile(ctx, clip.src) }.getOrNull() }
            if (file != null && file.isFile) {
                transcoder.enqueueIfNeeded(file)
            }
        }
    }

    private fun loadPrimaryAudioAnalysisAsync(
        ctx: Context,
        projectDir: File,
        comp: StudioParsedComposition,
    ) {
        val primary = comp.clips.firstOrNull { (it.kind == StudioClipKind.AUDIO || it.kind == StudioClipKind.VIDEO) && it.src.isNotBlank() && !it.muted }
            ?: return
        scope.launch {
            val report = StudioThumbWaveformCache.loadAudioAnalysis(ctx, projectDir, primary.src)
            if (report != null) {
                _state.update { it.copy(audioReport = report) }
            }
        }
    }

    private fun probeMediaDurationSec(ctx: Context, uri: Uri, file: File?): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            if (file != null && file.isFile) mmr.setDataSource(file.absolutePath)
            else mmr.setDataSource(ctx, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 5_000L
            (ms / 1000.0).coerceAtLeast(0.5)
        } catch (_: Throwable) {
            5.0
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun parseOverlayRectJson(raw: String?): StudioOverlayRect? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val o = JSONObject(raw)
            val cornersArr = o.optJSONArray("cornersNorm")
            val corners = ArrayList<Pair<Float, Float>>(4)
            if (cornersArr != null) {
                for (i in 0 until cornersArr.length()) {
                    val pt = cornersArr.optJSONArray(i) ?: continue
                    corners.add(pt.optDouble(0, 0.0).toFloat() to pt.optDouble(1, 0.0).toFloat())
                }
            }
            StudioOverlayRect(
                hfId = o.optString("hfId", ""),
                domId = o.optString("domId", ""),
                tag = o.optString("tag", ""),
                sourceFile = o.optString("sourceFile", ""),
                leftNorm = o.optDouble("leftNorm", 0.0).toFloat(),
                topNorm = o.optDouble("topNorm", 0.0).toFloat(),
                widthNorm = o.optDouble("widthNorm", 0.0).toFloat(),
                heightNorm = o.optDouble("heightNorm", 0.0).toFloat(),
                angleDeg = o.optDouble("angleDeg", 0.0).toFloat(),
                cornersNorm = corners,
                gsapControlsMove = o.optBoolean("gsapControlsMove", false),
                gsapControlsResize = o.optBoolean("gsapControlsResize", false),
                gsapControlsRotate = o.optBoolean("gsapControlsRotate", false),
                textContent = o.optString("textContent", ""),
            )
        }.getOrNull()
    }

    private fun setNotice(msg: String) {
        _state.update { it.copy(statusNotice = msg) }
    }

    private fun formatSecAttr(sec: Double): String =
        String.format(Locale.US, "%.3f", sec).trimEnd('0').trimEnd('.')

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
