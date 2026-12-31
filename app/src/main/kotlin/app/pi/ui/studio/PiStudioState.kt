package app.pi.ui.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import app.pi.bridge.MediaLibraryEngine
import app.pi.bridge.studio.editor.StudioAtomicFileStore
import app.pi.bridge.studio.editor.StudioBridgeHandlers
import app.pi.bridge.studio.editor.StudioProjectScanner
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.bridge.studio.editor.StudioServerProcess
import app.pi.runtime.PiPaths
import app.pi.ui.i18n.tr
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
    val exportJob: StudioExportJobUi = StudioExportJobUi(),
)

/**
 * Thin Android native lifecycle controller for the official upstream HyperFrames Studio.
 *
 * Responsibilities (strictly native-only — zero reinvented timeline/parser/AST/inspector logic):
 *  - Workspace project discovery & blank upstream project creation (for the fast Project Picker).
 *  - Lazy on-demand boot & teardown of the bundled Node 22 `@hyperframes/studio-server`.
 *  - Live WebMCP bridge allowing Pi Agent to call all 12 official upstream Studio tools.
 *  - Native preview frame capture with numbered coral markup pins -> Pi Chat.
 *  - Native download-to-Gallery saving for exported MP4/GIF/PNG renders.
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

    internal fun bindAiCallback(cb: ((String) -> Unit)?) {
        onSendToAiCallback = cb
    }

    fun openWorkspace(context: Context, workspaceDir: File) {
        appContext = context.applicationContext
        val current = _state.value
        if (
            current.mode == StudioMode.Minimized &&
            current.project != null &&
            current.studioUrl != null &&
            current.workspaceDir?.canonicalPath == workspaceDir.canonicalPath
        ) {
            _state.update { it.copy(mode = StudioMode.Editor) }
            return
        }
        _state.update {
            it.copy(
                mode = StudioMode.ProjectPicker,
                workspaceDir = workspaceDir,
                bootError = null,
            )
        }
        refreshProjects(workspaceDir)
    }

    fun openProjectPicker() {
        val ws = _state.value.workspaceDir ?: return
        _state.update { it.copy(mode = StudioMode.ProjectPicker, bootError = null) }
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
        durationSec: Double = 8.0,
    ) {
        appContext = context.applicationContext
        scope.launch {
            val created = withContext(Dispatchers.IO) {
                StudioProjectScanner.createBlankProject(
                    workspaceDir = workspaceDir,
                    rawName = name,
                    title = name.ifBlank { "Untitled Video" },
                    width = width,
                    height = height,
                    fps = fps,
                    durationSec = durationSec,
                )
            }
            openProject(context, created.dir, "index.html")
        }
    }

    fun openProject(context: Context, projectDir: File, relativeHtml: String = "index.html") {
        val appCtx = context.applicationContext
        appContext = appCtx
        val workspaceDir = resolveWorkspaceForProject(projectDir)
        val summary = StudioProjectScanner.summarizeProject(projectDir) ?: StudioProjectSummary(
            dir = projectDir,
            name = projectDir.name,
            title = projectDir.name,
            width = 1080,
            height = 1920,
            fps = 30,
            durationMs = 5_000L,
            lastModifiedMs = projectDir.lastModified(),
            hasConfig = File(projectDir, "hyperframes.json").isFile,
            hasStoryboard = File(projectDir, "STORYBOARD.md").isFile,
            compositionCount = 1,
            renderCount = 0,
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
            openProject(context, proj.dir)
        } else {
            val ws = _state.value.workspaceDir ?: return
            openWorkspace(context, ws)
        }
    }

    fun minimize() {
        val cur = _state.value
        if (cur.project != null && cur.studioUrl != null) {
            _state.update { it.copy(mode = StudioMode.Minimized) }
        } else {
            close()
        }
    }

    fun restoreFromMinimized() {
        if (_state.value.mode == StudioMode.Minimized) {
            _state.update { it.copy(mode = StudioMode.Editor) }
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
        StudioBridgeHandlers.liveWebMcpExecutor = { action, toolName, argsJson ->
            executeWebMcpBlocking(action, toolName, argsJson)
        }
    }

    internal fun onWebViewDetached(wv: WebView) {
        if (activeWebView === wv) {
            activeWebView = null
            StudioBridgeHandlers.liveWebMcpExecutor = null
            cancelAllPendingWebMcp()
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
            minimize()
            onSendToAiCallback?.invoke(cleaned)
        }
    }

    internal fun captureAndSendAnnotatedFromJs(payloadJson: String) {
        val parsed = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
        val basePrompt = parsed.optString("prompt", "").trim()
        val frameRectObj = parsed.optJSONObject("frameRect")
        val pinsArr = parsed.optJSONArray("pins") ?: JSONArray()
        val projDir = _state.value.project?.dir
        val ctx = appContext

        mainHandler.post {
            val wv = activeWebView
            val capturedBitmap = if (wv != null && wv.width > 0 && wv.height > 0) {
                captureWebViewWithPins(wv, frameRectObj, pinsArr)
            } else {
                null
            }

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
                }

                val finalPrompt = buildString {
                    if (!savedRefPath.isNullOrBlank()) {
                        appendLine("Annotated preview frame (read this image first to see exact numbered coral markers):")
                        appendLine(savedRefPath)
                        appendLine()
                    }
                    append(basePrompt)
                }.trim()

                minimize()
                onSendToAiCallback?.invoke(finalPrompt)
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

        mainHandler.post {
            val js = "window.__piStudioInvokeMcpTool && window.__piStudioInvokeMcpTool(" +
                "${JSONObject.quote(reqId)}, ${JSONObject.quote(targetTool)}, ${JSONObject.quote(argsJson)});"
            wv.evaluateJavascript(js, null)
        }

        val completed = pending.latch.await(18, TimeUnit.SECONDS)
        pendingWebMcpCalls.remove(reqId)
        if (!completed) {
            return JSONObject().put("ok", false).put("error", "Studio tool '$targetTool' timed out")
        }
        val raw = pending.responseJson ?: return JSONObject().put("ok", false).put("error", "Empty response")
        return runCatching { JSONObject(raw) }.getOrElse {
            JSONObject().put("ok", true).put("raw", raw)
        }
    }

    private fun captureWebViewWithPins(
        wv: WebView,
        frameRectObj: JSONObject?,
        pinsArr: JSONArray,
    ): Bitmap? = runCatching {
        val fullBmp = Bitmap.createBitmap(wv.width, wv.height, Bitmap.Config.ARGB_8888)
        val fullCanvas = Canvas(fullBmp)
        wv.draw(fullCanvas)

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

        // Scale down to max 1080px on long edge for crisp, lightweight vision upload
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
