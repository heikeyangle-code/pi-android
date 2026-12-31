package app.pi.ui.studio

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import app.pi.bridge.MediaLibraryEngine
import app.pi.bridge.studio.editor.StudioBridgeHandlers
import app.pi.bridge.studio.editor.StudioProjectScanner
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.bridge.studio.editor.StudioServerProcess
import app.pi.i18n.tr
import app.pi.runtime.PiPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class StudioMode {
    Closed,
    ProjectPicker,
    Editor,
    Floating,
    Minimized,
}

data class StudioExportJobUi(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val stage: String = "",
)

data class PiStudioUiState(
    val mode: StudioMode = StudioMode.Closed,
    val workspaceDir: File? = null,
    val projects: List<StudioProjectSummary> = emptyList(),
    val project: StudioProjectSummary? = null,
    val studioUrl: String? = null,
    val studioKey: String? = null,
    val isBootingServer: Boolean = false,
    val bootError: String? = null,
    val statusNotice: String? = null,
    val activeMcpToolLabel: String? = null,
    val exportJob: StudioExportJobUi = StudioExportJobUi(),
    val mcpReady: Boolean = false,
    val mcpToolCount: Int = 0,
    val webViewGeneration: Int = 0,
    val floatingInitialized: Boolean = false,
    val floatingWidthDp: Float = 320f,
    val floatingHeightDp: Float = 400f,
    val floatingOffsetXDp: Float = 16f,
    val floatingOffsetYDp: Float = 72f,
)

/**
 * Thin Android native lifecycle controller for the official upstream HyperFrames Studio.
 *
 * Responsibilities (strictly native-only — zero reinvented timeline/parser/AST/inspector logic):
 *  - Workspace project discovery & blank upstream project creation (for the fast Project Picker).
 *  - Lazy on-demand boot & teardown of the bundled Node 22 `@hyperframes/studio-server`.
 *  - Live WebMCP bridge allowing Pi Agent to call all 12 official upstream Studio tools
 *    (gated on verified JS readiness, works identically in Full-Screen, Floating PiP, & Minimized).
 *  - Hardware `PixelCopy` preview frame capture with numbered coral markup pins -> Pi Chat.
 *  - Real-time export progress synchronization from `studio-server` to native PiP / edge bubble / top bar.
 *  - Render-process crash recovery (`onRenderProcessGone`) & hierarchical back press handling.
 */
object PiStudioController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serverProcess = StudioServerProcess()

    private val _state = MutableStateFlow(PiStudioUiState())
    val state: StateFlow<PiStudioUiState> = _state.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var activeWebView: WebView? = null
    @Volatile private var onSendToAiCallback: ((String) -> Unit)? = null

    private val pendingWebMcpCalls = ConcurrentHashMap<String, PendingMcpCall>()

    private class PendingMcpCall {
        val latch = CountDownLatch(1)
        @Volatile var responseJson: String? = null
    }

    init {
        StudioBridgeHandlers.onExportProgress = { isRunning, progress, stage ->
            _state.update { st ->
                st.copy(
                    exportJob = StudioExportJobUi(
                        isRunning = isRunning,
                        progress = progress.coerceIn(0, 100),
                        stage = stage,
                    ),
                )
            }
        }
    }

    internal fun bindAiCallback(cb: ((String) -> Unit)?) {
        onSendToAiCallback = cb
    }

    fun openWorkspace(context: Context, workspaceDir: File) {
        appContext = context.applicationContext
        val current = _state.value
        if (
            (current.mode == StudioMode.Minimized || current.mode == StudioMode.Floating) &&
            current.project != null &&
            current.studioUrl != null &&
            current.workspaceDir?.canonicalPath == workspaceDir.canonicalPath
        ) {
            _state.update { it.copy(mode = StudioMode.Editor) }
            syncWebMcpExecutor()
            notifyWebViewWindowMode("editor")
            return
        }
        _state.update {
            it.copy(
                mode = StudioMode.ProjectPicker,
                workspaceDir = workspaceDir,
                bootError = null,
            )
        }
        syncWebMcpExecutor()
        refreshProjects(workspaceDir)
    }

    fun openProjectPicker() {
        val ws = _state.value.workspaceDir ?: return
        _state.update { it.copy(mode = StudioMode.ProjectPicker, bootError = null) }
        syncWebMcpExecutor()
        refreshProjects(ws)
    }

    fun refreshProjects(workspaceDir: File? = _state.value.workspaceDir) {
        val ws = workspaceDir ?: return
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                StudioProjectScanner.scanWorkspaceProjects(ws)
            }
            _state.update { it.copy(projects = found) }
        }
    }

    fun createAndOpenProject(
        context: Context,
        workspaceDir: File,
        name: String,
        width: Int,
        height: Int,
        fps: Int = 30,
        durationSec: Int = 8,
    ) {
        appContext = context.applicationContext
        scope.launch {
            val created = withContext(Dispatchers.IO) {
                StudioProjectScanner.createBlankProject(
                    workspaceDir = workspaceDir,
                    rawSlug = name,
                    width = width,
                    height = height,
                    fps = fps,
                    durationSec = durationSec,
                    title = name.ifBlank { "Untitled Video" },
                )
            }
            openProject(context, created.projectDir, "index.html")
        }
    }

    fun openProject(context: Context, projectDir: File, relativeHtml: String = "index.html") {
        val appCtx = context.applicationContext
        appContext = appCtx
        val workspaceDir = resolveWorkspaceForProject(projectDir)
        val summary = StudioProjectScanner.summarizeProject(projectDir) ?: StudioProjectSummary(
            projectDir = projectDir,
            slug = projectDir.name,
            name = projectDir.name,
            entryHtml = File(projectDir, "index.html"),
            width = 1080,
            height = 1920,
            fps = 30,
            durationMs = 5_000L,
            hasStandardConfig = File(projectDir, "hyperframes.json").isFile,
            lastModifiedMs = projectDir.lastModified(),
        )
        _state.update {
            it.copy(
                mode = StudioMode.Editor,
                workspaceDir = workspaceDir,
                project = summary,
                isBootingServer = true,
                bootError = null,
                statusNotice = null,
            )
        }
        syncWebMcpExecutor()

        scope.launch {
            try {
                val running = serverProcess.ensureStarted(
                    context = appCtx,
                    workspaceDir = workspaceDir,
                    initialProjectDir = projectDir,
                )
                val projId = running.initialProjectId
                    ?: serverProcess.registerProject(projectDir)
                    ?: projectDir.name
                val encodedId = URLEncoder.encode(projId, "UTF-8").replace("+", "%20")
                val compParam = relativeHtml
                    .trim()
                    .takeIf { it.isNotEmpty() && it != "index.html" }
                    ?.let { "?comp=${URLEncoder.encode(it, "UTF-8")}" }
                    .orEmpty()
                val url = "${running.baseUrl}/#project/$encodedId$compParam"
                _state.update {
                    it.copy(
                        studioUrl = url,
                        studioKey = running.studioKey,
                        isBootingServer = false,
                        bootError = null,
                    )
                }
                syncWebMcpExecutor()
                notifyWebViewWindowMode("editor")
            } catch (err: Throwable) {
                _state.update {
                    it.copy(
                        isBootingServer = false,
                        bootError = err.message ?: err::class.java.simpleName,
                    )
                }
            }
        }
    }

    fun retryBoot(context: Context) {
        val proj = _state.value.project
        if (proj != null) {
            openProject(context, proj.projectDir)
        } else {
            val ws = _state.value.workspaceDir ?: return
            openWorkspace(context, ws)
        }
    }

    fun enterFloating() {
        val cur = _state.value
        if (cur.project != null && cur.studioUrl != null) {
            _state.update { it.copy(mode = StudioMode.Floating) }
            syncWebMcpExecutor()
            notifyWebViewWindowMode("floating")
        }
    }

    fun expandToFullScreen() {
        val cur = _state.value
        if (cur.project != null && cur.studioUrl != null) {
            _state.update { it.copy(mode = StudioMode.Editor) }
            syncWebMcpExecutor()
            notifyWebViewWindowMode("editor")
        }
    }

    fun initFloatingGeometry(w: Float, h: Float, x: Float, y: Float) {
        _state.update {
            it.copy(
                floatingInitialized = true,
                floatingWidthDp = w,
                floatingHeightDp = h,
                floatingOffsetXDp = x,
                floatingOffsetYDp = y,
            )
        }
    }

    fun moveFloating(x: Float, y: Float) {
        _state.update { it.copy(floatingOffsetXDp = x, floatingOffsetYDp = y) }
    }

    fun resizeFloating(w: Float, h: Float) {
        _state.update { it.copy(floatingWidthDp = w, floatingHeightDp = h) }
    }

    fun minimize() {
        val cur = _state.value
        if (cur.project != null && cur.studioUrl != null) {
            _state.update { it.copy(mode = StudioMode.Minimized) }
            syncWebMcpExecutor()
            notifyWebViewWindowMode("minimized")
        } else {
            close()
        }
    }

    fun restoreFromMinimized() {
        val cur = _state.value
        if (
            (cur.mode == StudioMode.Minimized || cur.mode == StudioMode.Floating || cur.mode == StudioMode.ProjectPicker) &&
            cur.project != null &&
            cur.studioUrl != null
        ) {
            _state.update { it.copy(mode = StudioMode.Editor) }
            syncWebMcpExecutor()
            notifyWebViewWindowMode("editor")
        }
    }

    fun handleEditorBackPress() {
        val wv = activeWebView
        if (wv == null) {
            minimize()
            return
        }
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(
                    "(function(){try{return window.__piStudioHandleBack?Boolean(window.__piStudioHandleBack()):false;}catch(e){return false;}})()",
                ) { raw ->
                    val handled = raw?.trim()?.equals("true", ignoreCase = true) == true
                    if (!handled) {
                        minimize()
                    }
                }
            }.onFailure {
                minimize()
            }
        }
    }

    fun close() {
        StudioBridgeHandlers.liveWebMcpExecutor = null
        activeWebView = null
        cancelAllPendingWebMcp()
        scope.launch(Dispatchers.IO) {
            serverProcess.stop()
        }
        _state.update {
            PiStudioUiState(
                mode = StudioMode.Closed,
                workspaceDir = it.workspaceDir,
                floatingInitialized = it.floatingInitialized,
                floatingWidthDp = it.floatingWidthDp,
                floatingHeightDp = it.floatingHeightDp,
                floatingOffsetXDp = it.floatingOffsetXDp,
                floatingOffsetYDp = it.floatingOffsetYDp,
            )
        }
    }

    fun trimMemory(aggressive: Boolean) {
        val cur = _state.value
        if (cur.mode == StudioMode.Closed) {
            scope.launch(Dispatchers.IO) { serverProcess.stop() }
            return
        }
        if (aggressive) {
            mainHandler.post {
                runCatching { activeWebView?.clearCache(false) }
            }
        }
    }

    fun clearStatusNotice() {
        _state.update { it.copy(statusNotice = null) }
    }

    internal fun onWebViewAttached(wv: WebView) {
        activeWebView = wv
        _state.update { it.copy(mcpReady = false, mcpToolCount = 0) }
        syncWebMcpExecutor()
    }

    internal fun onWebViewDetached(wv: WebView) {
        if (activeWebView === wv) {
            activeWebView = null
            _state.update { it.copy(mcpReady = false, mcpToolCount = 0) }
            syncWebMcpExecutor()
            cancelAllPendingWebMcp()
        }
    }

    internal fun onWebViewRenderProcessGone(wv: WebView, didCrash: Boolean) {
        mainHandler.post {
            if (activeWebView === wv) {
                activeWebView = null
                cancelAllPendingWebMcp()
            }
            _state.update { st ->
                st.copy(
                    mcpReady = false,
                    mcpToolCount = 0,
                    webViewGeneration = st.webViewGeneration + 1,
                    statusNotice = if (didCrash) {
                        tr("渲染进程异常，已自动重建画布", "Renderer crashed; canvas recovered")
                    } else {
                        tr("系统内存回收，已自动恢复画布", "Renderer reclaimed; canvas restored")
                    },
                )
            }
            syncWebMcpExecutor()
        }
    }

    internal fun onMcpReadyFromJs(ready: Boolean, toolCount: Int) {
        _state.update { it.copy(mcpReady = ready, mcpToolCount = toolCount.coerceAtLeast(0)) }
        syncWebMcpExecutor()
    }

    private fun syncWebMcpExecutor() {
        val st = _state.value
        val ready = activeWebView != null &&
            st.mcpReady &&
            st.mode != StudioMode.Closed &&
            st.mode != StudioMode.ProjectPicker
        StudioBridgeHandlers.liveWebMcpExecutor = if (ready) {
            { action, toolName, argsJson ->
                executeWebMcpBlocking(action, toolName, argsJson)
            }
        } else {
            null
        }
    }

    internal fun notifyWebViewWindowMode(modeStr: String) {
        mainHandler.post {
            val wv = activeWebView ?: return@post
            runCatching {
                wv.evaluateJavascript(
                    "window.__piSetStudioWindowMode && window.__piSetStudioWindowMode(${JSONObject.quote(modeStr)});",
                    null,
                )
            }
        }
    }

    internal fun deliverWebMcpResult(requestId: String, resultJson: String) {
        val pending = pendingWebMcpCalls.remove(requestId) ?: return
        pending.responseJson = resultJson
        pending.latch.countDown()
    }

    internal fun sendPromptToAi(prompt: String) {
        val cleaned = prompt.trim()
        if (cleaned.isEmpty()) return
        mainHandler.post {
            if (_state.value.mode == StudioMode.Editor) {
                minimize()
            }
            onSendToAiCallback?.invoke(cleaned)
        }
    }

    internal fun captureAndSendAnnotatedFromJs(payloadJson: String) {
        val parsed = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
        val basePrompt = parsed.optString("prompt", "").trim()
        val frameRectObj = parsed.optJSONObject("frameRect")
        val pinsArr = parsed.optJSONArray("pins") ?: JSONArray()
        val projDir = _state.value.project?.projectDir
        val ctx = appContext

        mainHandler.post {
            val wv = activeWebView
            val finish: (Bitmap?) -> Unit = { capturedBitmap ->
                scope.launch {
                    var savedRefPath: String? = null
                    if (capturedBitmap != null && projDir != null) {
                        savedRefPath = withContext(Dispatchers.IO) {
                            runCatching {
                                val dir = File(projDir, ".hyperframes/annotations").apply { mkdirs() }
                                val outFile = File(dir, "markup-${System.currentTimeMillis()}.png")
                                FileOutputStream(outFile).use { fos ->
                                    capturedBitmap.compress(Bitmap.CompressFormat.PNG, 92, fos)
                                }
                                if (ctx != null) {
                                    PiPaths(ctx.filesDir, File(ctx.applicationInfo.nativeLibraryDir))
                                        .layout()
                                        .hostToGuest(outFile)
                                } else {
                                    outFile.absolutePath
                                }
                            }.getOrNull()
                        }
                        capturedBitmap.recycle()
                    } else {
                        capturedBitmap?.recycle()
                    }
                    val finalPrompt = buildString {
                        if (!savedRefPath.isNullOrBlank()) {
                            appendLine("Annotated preview frame (read this image first to see exact numbered coral markers):")
                            appendLine(savedRefPath)
                            appendLine()
                        }
                        append(basePrompt)
                    }.trim()
                    if (_state.value.mode == StudioMode.Editor) {
                        minimize()
                    }
                    onSendToAiCallback?.invoke(finalPrompt)
                }
            }

            if (wv != null && wv.width > 0 && wv.height > 0) {
                captureWebViewWithPinsAsync(wv, frameRectObj, pinsArr, finish)
            } else {
                finish(null)
            }
        }
    }

    internal fun saveDownloadUrlToGallery(url: String, suggestedFilename: String) {
        val ctx = appContext ?: return
        val key = _state.value.studioKey.orEmpty()
        setNotice(tr("正在保存到相册…", "Saving to Gallery…"))
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val safeName = suggestedFilename.trim().ifEmpty {
                        url.substringAfterLast('/').substringBefore('?').ifBlank {
                            "hyperframes-${System.currentTimeMillis()}.mp4"
                        }
                    }
                    val tmpFile = File(ctx.cacheDir, "hf-save-${System.nanoTime()}-$safeName")
                    try {
                        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 10_000
                            readTimeout = 60_000
                            if (key.isNotBlank()) setRequestProperty("x-hyperframes-studio-key", key)
                        }
                        try {
                            if (conn.responseCode !in 200..299) {
                                error("HTTP ${conn.responseCode}")
                            }
                            conn.inputStream.use { input ->
                                FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
                            }
                        } finally {
                            conn.disconnect()
                        }
                        MediaLibraryEngine.saveToGallery(
                            context = ctx,
                            sourcePath = tmpFile.absolutePath,
                            displayName = safeName,
                            album = "HyperFrames",
                            overwrite = false,
                        )
                        safeName
                    } finally {
                        runCatching { tmpFile.delete() }
                    }
                }
            }
            outcome.onSuccess { name ->
                setNotice(tr("已保存到相册：$name", "Saved to Gallery: $name"))
            }.onFailure { err ->
                setNotice(tr("保存失败：${err.message}", "Save failed: ${err.message}"))
            }
        }
    }

    internal fun openProjectPickerFromJs() {
        mainHandler.post { openProjectPicker() }
    }

    internal fun enterFloatingFromJs() {
        mainHandler.post { enterFloating() }
    }

    internal fun minimizeFromJs() {
        mainHandler.post { minimize() }
    }

    internal fun closeFromJs() {
        mainHandler.post { close() }
    }

    private fun executeWebMcpBlocking(action: String, toolName: String?, argsJson: String): JSONObject {
        val wv = activeWebView ?: return JSONObject()
            .put("ok", false)
            .put("error", "Studio WebView is not attached")

        if (action == "list") {
            val latch = CountDownLatch(1)
            var rawResult: String? = null
            mainHandler.post {
                wv.evaluateJavascript(
                    "(function(){try{return JSON.stringify(window.__piStudioListMcpTools ? window.__piStudioListMcpTools() : []);}catch(e){return '[]';}})()",
                ) { value ->
                    rawResult = decodeJsEvalString(value)
                    latch.countDown()
                }
            }
            latch.await(5, TimeUnit.SECONDS)
            val arr = runCatching { JSONArray(rawResult ?: "[]") }.getOrDefault(JSONArray())
            return JSONObject().put("ok", true).put("tools", arr).put("count", arr.length())
        }

        val targetTool = toolName?.takeIf { it.isNotBlank() }
            ?: return JSONObject().put("ok", false).put("error", "Missing tool name")

        val reqId = UUID.randomUUID().toString()
        val pending = PendingMcpCall()
        pendingWebMcpCalls[reqId] = pending

        val label = formatMcpToolLabel(targetTool)
        _state.update { it.copy(activeMcpToolLabel = label) }

        try {
            mainHandler.post {
                val js = "window.__piStudioInvokeMcpTool && window.__piStudioInvokeMcpTool(" +
                    "${JSONObject.quote(reqId)}, ${JSONObject.quote(targetTool)}, ${JSONObject.quote(argsJson)});"
                wv.evaluateJavascript(js, null)
            }
            val timeoutSec = if (targetTool == "studio_frame") 26L else 18L
            val completed = pending.latch.await(timeoutSec, TimeUnit.SECONDS)
            pendingWebMcpCalls.remove(reqId)
            if (!completed) {
                return JSONObject().put("ok", false).put("error", "Studio tool '$targetTool' timed out")
            }
            val raw = pending.responseJson ?: return JSONObject().put("ok", false).put("error", "Empty response")
            val parsed = runCatching { JSONObject(raw) }.getOrElse {
                JSONObject().put("ok", true).put("raw", raw)
            }
            if (targetTool == "studio_frame") {
                attachStudioFrameInlineImage(parsed)
            }
            return parsed
        } finally {
            _state.update { st ->
                if (st.activeMcpToolLabel == label) st.copy(activeMcpToolLabel = null) else st
            }
        }
    }

    /**
     * When `studio_frame` succeeds and returns a loopback PNG capture URL, fetch the PNG bytes
     * directly on Android so Pi Agent receives a native multimodal `ImageContent` block alongside
     * the verbatim upstream JSON payload.
     */
    private fun attachStudioFrameInlineImage(wrapper: JSONObject) {
        if (!wrapper.optBoolean("ok", false)) return
        val inner = wrapper.optJSONObject("result") ?: return
        if (!inner.optBoolean("ok", false)) return
        val rawUrl = inner.optString("url", "").trim()
        if (rawUrl.isEmpty()) return
        val fullUrl = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            rawUrl
        } else {
            val base = _state.value.studioUrl?.substringBefore("/#")?.trimEnd('/') ?: return
            "$base/${rawUrl.trimStart('/')}"
        }
        val parsedUrl = runCatching { URL(fullUrl) }.getOrNull() ?: return
        val host = parsedUrl.host.lowercase()
        if (host != "127.0.0.1" && host != "localhost") return
        val key = _state.value.studioKey.orEmpty()
        runCatching {
            val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 15_000
                if (key.isNotBlank()) setRequestProperty("x-hyperframes-studio-key", key)
            }
            try {
                if (conn.responseCode !in 200..299) return
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return
                val mime = conn.contentType?.substringBefore(';')?.trim()
                    ?.takeIf { it.startsWith("image/") }
                    ?: "image/png"
                wrapper.put(
                    "inlineImage",
                    JSONObject()
                        .put("mimeType", mime)
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)),
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun formatMcpToolLabel(toolName: String): String = when (toolName) {
        "studio_look" -> tr("AI 读取画布…", "AI reading scene…")
        "studio_select" -> tr("AI 选中元素…", "AI selecting…")
        "studio_seek" -> tr("AI 定位时间轴…", "AI seeking…")
        "studio_frame" -> tr("AI 查看成帧…", "AI viewing frame…")
        "studio_inspect" -> tr("AI 检查属性…", "AI inspecting…")
        "studio_set_text" -> tr("AI 修改文案…", "AI editing text…")
        "studio_set_style" -> tr("AI 调整样式…", "AI styling…")
        "studio_transform" -> tr("AI 调整位置…", "AI transforming…")
        "studio_add_animation" -> tr("AI 添加动效…", "AI animating…")
        "studio_update_animation" -> tr("AI 微调动效…", "AI tuning motion…")
        "studio_add_keyframe" -> tr("AI 添加关键帧…", "AI keyframing…")
        "studio_delete_animation" -> tr("AI 移除动效…", "AI editing motion…")
        else -> tr("AI 正在协作…", "AI editing…")
    }

    /**
     * Hardware-accelerated `PixelCopy` capture so GPU-composited `<video>` and WebGL `<canvas>`
     * layers appear cleanly in annotated frames sent to AI (instead of solid black from `wv.draw`).
     * Automatically falls back to software `wv.draw` if the window is unavailable or copy fails.
     */
    private fun captureWebViewWithPinsAsync(
        wv: WebView,
        frameRectObj: JSONObject?,
        pinsArr: JSONArray,
        onComplete: (Bitmap?) -> Unit,
    ) {
        val window = findActivityWindow(wv.context)
        if (window != null && wv.isAttachedToWindow && wv.width > 0 && wv.height > 0) {
            val loc = IntArray(2)
            wv.getLocationInWindow(loc)
            val decorW = window.decorView.width
            val decorH = window.decorView.height
            val left = loc[0].coerceIn(0, (decorW - 1).coerceAtLeast(0))
            val top = loc[1].coerceIn(0, (decorH - 1).coerceAtLeast(0))
            val right = (loc[0] + wv.width).coerceIn(left + 1, decorW.coerceAtLeast(left + 1))
            val bottom = (loc[1] + wv.height).coerceIn(top + 1, decorH.coerceAtLeast(top + 1))
            if (decorW > 0 && decorH > 0 && right > left && bottom > top) {
                val srcRect = Rect(left, top, right, bottom)
                val destBmp = runCatching {
                    Bitmap.createBitmap(srcRect.width(), srcRect.height(), Bitmap.Config.ARGB_8888)
                }.getOrNull()
                if (destBmp != null) {
                    val requested = runCatching {
                        PixelCopy.request(
                            window,
                            srcRect,
                            destBmp,
                            { result ->
                                if (result == PixelCopy.SUCCESS) {
                                    onComplete(finalizeCapturedBitmap(destBmp, wv, frameRectObj, pinsArr))
                                } else {
                                    destBmp.recycle()
                                    onComplete(captureWebViewSoftware(wv, frameRectObj, pinsArr))
                                }
                            },
                            mainHandler,
                        )
                        true
                    }.getOrDefault(false)
                    if (requested) return
                    destBmp.recycle()
                }
            }
        }
        onComplete(captureWebViewSoftware(wv, frameRectObj, pinsArr))
    }

    private fun findActivityWindow(ctx: Context?): Window? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur.window
            cur = cur.baseContext
        }
        return (cur as? Activity)?.window
    }

    private fun captureWebViewSoftware(
        wv: WebView,
        frameRectObj: JSONObject?,
        pinsArr: JSONArray,
    ): Bitmap? = runCatching {
        val fullBmp = Bitmap.createBitmap(wv.width, wv.height, Bitmap.Config.ARGB_8888)
        val fullCanvas = Canvas(fullBmp)
        wv.draw(fullCanvas)
        finalizeCapturedBitmap(fullBmp, wv, frameRectObj, pinsArr)
    }.getOrNull()

    private fun finalizeCapturedBitmap(
        fullBmp: Bitmap,
        wv: WebView,
        frameRectObj: JSONObject?,
        pinsArr: JSONArray,
    ): Bitmap? = runCatching {
        val dpr = frameRectObj?.optDouble("dpr", 1.0)?.toFloat()?.coerceAtLeast(0.5f)
            ?: wv.resources.displayMetrics.density
        val cropRect = if (frameRectObj != null && frameRectObj.optDouble("width", 0.0) > 16.0) {
            val left = (frameRectObj.optDouble("left", 0.0) * dpr).roundToInt().coerceIn(0, fullBmp.width - 1)
            val top = (frameRectObj.optDouble("top", 0.0) * dpr).roundToInt().coerceIn(0, fullBmp.height - 1)
            val right = ((frameRectObj.optDouble("left", 0.0) + frameRectObj.optDouble("width", 0.0)) * dpr)
                .roundToInt().coerceIn(left + 1, fullBmp.width)
            val bottom = ((frameRectObj.optDouble("top", 0.0) + frameRectObj.optDouble("height", 0.0)) * dpr)
                .roundToInt().coerceIn(top + 1, fullBmp.height)
            Rect(left, top, right, bottom)
        } else {
            Rect(0, 0, fullBmp.width, fullBmp.height)
        }
        val cropped = Bitmap.createBitmap(
            fullBmp,
            cropRect.left,
            cropRect.top,
            cropRect.width().coerceAtLeast(1),
            cropRect.height().coerceAtLeast(1),
        )
        if (cropped !== fullBmp) fullBmp.recycle()

        val maxEdge = 1080
        val outBmp = if (max(cropped.width, cropped.height) > maxEdge) {
            val scale = maxEdge.toFloat() / max(cropped.width, cropped.height).toFloat()
            val scaled = Bitmap.createScaledBitmap(
                cropped,
                (cropped.width * scale).roundToInt().coerceAtLeast(1),
                (cropped.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
        if (pinsArr.length() > 0) {
            burnPinsOntoBitmap(outBmp, pinsArr)
        }
        outBmp
    }.getOrNull()

    private fun burnPinsOntoBitmap(bmp: Bitmap, pinsArr: JSONArray) {
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val unit = (min(w, h) / 360f).coerceIn(0.8f, 2.5f)
        val coral = AndroidColor.parseColor("#FF5A5F")
        val coralFill = AndroidColor.argb(46, 255, 90, 95)

        val pinFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = coral; style = Paint.Style.FILL }
        val pinStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * unit
        }
        val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = coralFill; style = Paint.Style.FILL }
        val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = coral
            style = Paint.Style.STROKE
            strokeWidth = 2.8f * unit
            pathEffect = DashPathEffect(floatArrayOf(9f * unit, 6f * unit), 0f)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            textSize = 13f * unit
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val radius = 13f * unit

        for (i in 0 until pinsArr.length()) {
            val p = pinsArr.optJSONObject(i) ?: continue
            val num = p.optInt("number", i + 1).toString()
            val kind = p.optString("kind", "pin")
            val x = p.optDouble("x", 0.5).toFloat().coerceIn(0.01f, 0.99f) * w
            val y = p.optDouble("y", 0.5).toFloat().coerceIn(0.01f, 0.99f) * h
            if (kind == "box" && !p.isNull("x2") && !p.isNull("y2")) {
                val x2 = p.optDouble("x2", 0.5).toFloat().coerceIn(0.01f, 0.99f) * w
                val y2 = p.optDouble("y2", 0.5).toFloat().coerceIn(0.01f, 0.99f) * h
                val r = RectF(min(x, x2), min(y, y2), max(x, x2), max(y, y2))
                canvas.drawRoundRect(r, 8f * unit, 8f * unit, boxFill)
                canvas.drawRoundRect(r, 8f * unit, 8f * unit, boxStroke)
                val bx = r.left.coerceIn(radius, w - radius)
                val by = r.top.coerceIn(radius, h - radius)
                canvas.drawCircle(bx, by, radius, pinFill)
                canvas.drawCircle(bx, by, radius, pinStroke)
                canvas.drawText(num, bx, by - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
            } else {
                val cx = x.coerceIn(radius, w - radius)
                val cy = y.coerceIn(radius, h - radius)
                canvas.drawCircle(cx, cy, radius, pinFill)
                canvas.drawCircle(cx, cy, radius, pinStroke)
                canvas.drawText(num, cx, cy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
            }
        }
    }

    private fun resolveWorkspaceForProject(projectDir: File): File {
        val currentWs = _state.value.workspaceDir
        if (currentWs != null && projectDir.canonicalPath.startsWith(currentWs.canonicalPath)) {
            return currentWs
        }
        val parent = projectDir.parentFile
        return if (parent != null && parent.name == "videos" && parent.parentFile != null) {
            parent.parentFile!!
        } else {
            parent ?: projectDir
        }
    }

    private fun decodeJsEvalString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(raw)
    }

    private fun cancelAllPendingWebMcp() {
        for ((_, p) in pendingWebMcpCalls) {
            p.latch.countDown()
        }
        pendingWebMcpCalls.clear()
    }

    private fun setNotice(msg: String) {
        _state.update { it.copy(statusNotice = msg) }
    }
}
