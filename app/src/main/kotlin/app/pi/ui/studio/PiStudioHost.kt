package app.pi.ui.studio

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiIcons
import app.pi.i18n.tr
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.CancellationException
import java.io.File

private val BgDeep = Color(0xFF0E0E0F)
private val BgShell = Color(0xFF151517)
private val BgCard = Color(0xFF1D1D21)
private val BorderSubtle = Color(0x22FFFFFF)
private val TextMain = Color(0xFFF4F4F6)
private val TextSub = Color(0xFFA0A0AC)
private val AccentMint = Color(0xFF34D399)
private val OnMint = Color(0xFF062319)

/**
 * Ultra-thin native Android host for the official upstream `@hyperframes/studio` editor.
 *
 * Keeps the Studio WebView alive (0x0 collapsed off-interaction) while `StudioMode.Minimized`
 * so switching back from Pi Chat is instantaneous and Pi Agent's 12 live WebMCP tools continue
 * operating in real time; completely destroys WebView + Node server on `StudioMode.Closed`.
 */
@Composable
fun PiStudioHost(
    isChatForeground: Boolean,
    onSendToAi: (String) -> Unit,
) {
    val state by PiStudioController.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    DisposableEffect(onSendToAi) {
        PiStudioController.bindAiCallback(onSendToAi)
        onDispose { PiStudioController.bindAiCallback(null) }
    }

    if (state.mode == StudioMode.Closed) return

    // Native Android multi-file picker wired to WebChromeClient.onShowFileChooser
    var pendingFileChooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val cb = pendingFileChooser
        pendingFileChooser = null
        if (uris.isNullOrEmpty()) {
            cb?.onReceiveValue(null)
        } else {
            cb?.onReceiveValue(uris.toTypedArray())
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileChooser?.onReceiveValue(null)
            pendingFileChooser = null
        }
    }

    PredictiveBackHandler(enabled = state.mode == StudioMode.Editor || state.mode == StudioMode.ProjectPicker) { progress ->
        try {
            progress.collect { /* track predictive back gesture */ }
            if (state.mode == StudioMode.Editor) {
                PiStudioController.minimize()
            } else if (state.project != null && state.studioUrl != null) {
                PiStudioController.restoreFromMinimized()
            } else {
                PiStudioController.close()
            }
        } catch (_: CancellationException) {
            // Gesture cancelled by user
        }
    }

    // Keep official Studio WebView mounted while studioUrl is active (Editor or Minimized)
    val studioUrl = state.studioUrl
    val keepWebViewAlive = studioUrl != null && state.mode != StudioMode.Closed
    val showWebViewFull = state.mode == StudioMode.Editor && studioUrl != null && !state.isBootingServer && state.bootError == null

    Box(modifier = Modifier.fillMaxSize()) {
        if (keepWebViewAlive && studioUrl != null) {
            Box(
                modifier = if (showWebViewFull) {
                    Modifier
                        .fillMaxSize()
                        .background(BgDeep)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                } else {
                    // Minimized or behind ProjectPicker: keep WebView engine alive for 0ms resume & live WebMCP
                    Modifier
                        .size(1.dp)
                        .alpha(0f)
                },
            ) {
                OfficialStudioWebView(
                    url = studioUrl,
                    onRequestFileChooser = { callback, mimeTypes ->
                        pendingFileChooser?.onReceiveValue(null)
                        pendingFileChooser = callback
                        val accept = mimeTypes.ifEmpty { arrayOf("*/*") }
                        filePickerLauncher.launch(accept)
                    },
                )
            }
        }

        when (state.mode) {
            StudioMode.ProjectPicker -> {
                StudioProjectPickerOverlay(
                    workspaceDir = state.workspaceDir,
                    projects = state.projects,
                    hasActiveProject = state.project != null && state.studioUrl != null,
                    onSelectProject = { proj -> PiStudioController.openProject(context, proj.projectDir) },
                    onCreateProject = { name, w, h ->
                        val ws = state.workspaceDir ?: return@StudioProjectPickerOverlay
                        PiStudioController.createAndOpenProject(context, ws, name, w, h)
                    },
                    onBackToEditor = { PiStudioController.restoreFromMinimized() },
                    onClose = { PiStudioController.close() },
                )
            }

            StudioMode.Editor -> {
                if (state.isBootingServer || state.bootError != null) {
                    StudioBootOverlay(
                        projectName = state.project?.name ?: "HyperFrames Studio",
                        isLoading = state.isBootingServer,
                        error = state.bootError,
                        onRetry = { PiStudioController.retryBoot(context) },
                        onClose = { PiStudioController.close() },
                    )
                }
            }

            StudioMode.Minimized -> {
                if (isChatForeground) {
                    StudioMinimizedPill(
                        projectName = state.project?.name ?: state.project?.slug ?: "Studio",
                        onRestore = { PiStudioController.restoreFromMinimized() },
                        onClose = { PiStudioController.close() },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(top = 56.dp, end = 12.dp),
                    )
                }
            }

            StudioMode.Closed -> Unit
        }

        // Transient native toast notice (e.g. "Saved to Gallery")
        val notice = state.statusNotice
        if (!notice.isNullOrBlank() && state.mode == StudioMode.Editor) {
            LaunchedEffect(notice) {
                kotlinx.coroutines.delay(2800)
                PiStudioController.clearStatusNotice()
            }
            Surface(
                color = Color(0xEE1F1F24),
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 52.dp)
                    .border(1.dp, BorderSubtle, RoundedCornerShape(999.dp)),
            ) {
                Text(
                    text = notice,
                    color = TextMain,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun OfficialStudioWebView(
    url: String,
    onRequestFileChooser: (ValueCallback<Array<Uri>>, Array<String>) -> Unit,
) {
    val context = LocalContext.current
    var loadedUrl by remember { mutableStateOf<String?>(null) }

    // Lazy cold-start compliant Chromium bootstrap (AGENTS.md §3.1 & §5.1)
    remember {
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        true
    }

    val jsBridge = remember { PiStudioJsBridge() }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                PiStudioController.onWebViewDetached(wv)
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("__piAndroidStudio")
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(AndroidColor.parseColor("#0E0E0F"))
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = false
                    allowContentAccess = true
                    useWideViewPort = true
                    loadWithOverviewMode = false
                    builtInZoomControls = false
                    displayZoomControls = false
                    textZoom = 100
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                addJavascriptInterface(jsBridge, "__piAndroidStudio")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val target = request?.url ?: return false
                        // Allow only local loopback Studio server navigations inside WebView
                        val host = target.host.orEmpty()
                        return host != "127.0.0.1" && host != "localhost"
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        super.onReceivedError(view, request, error)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?,
                    ): Boolean {
                        if (filePathCallback == null) return false
                        val accept = fileChooserParams?.acceptTypes
                            ?.filter { it.isNotBlank() }
                            ?.toTypedArray()
                            ?: emptyArray()
                        onRequestFileChooser(filePathCallback, accept)
                        return true
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
                }
                webViewRef = this
                PiStudioController.onWebViewAttached(this)
                loadedUrl = url
                loadUrl(url)
            }
        },
        update = { wv ->
            if (loadedUrl != url) {
                loadedUrl = url
                val baseChanged = wv.url?.substringBefore('#') != url.substringBefore('#')
                if (baseChanged) {
                    wv.loadUrl(url)
                } else {
                    val hash = url.substringAfter('#', "")
                    if (hash.isNotEmpty()) {
                        wv.evaluateJavascript("window.location.hash = ${org.json.JSONObject.quote("#$hash")};", null)
                    }
                }
            }
        },
    )
}

@Composable
private fun StudioBootOverlay(
    projectName: String,
    isLoading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDeep)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(horizontal = 28.dp),
        ) {
            if (isLoading) {
                CircularProgressIndicator(color = AccentMint, strokeWidth = 3.dp, modifier = Modifier.size(34.dp))
                Text(
                    text = tr("正在启动 HyperFrames Studio…", "Starting HyperFrames Studio…"),
                    color = TextMain,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = projectName,
                    color = TextSub,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Icon(PiIcons.Error, contentDescription = null, tint = Color(0xFFEF5350), modifier = Modifier.size(36.dp))
                Text(
                    text = tr("Studio 启动失败", "Failed to start Studio"),
                    color = TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = error.orEmpty(),
                    color = TextSub,
                    fontSize = 12.sp,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = onClose) {
                        Text(tr("关闭", "Close"), color = TextSub)
                    }
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = OnMint),
                    ) {
                        Text(tr("重试", "Retry"), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioProjectPickerOverlay(
    workspaceDir: File?,
    projects: List<StudioProjectSummary>,
    hasActiveProject: Boolean,
    onSelectProject: (StudioProjectSummary) -> Unit,
    onCreateProject: (name: String, width: Int, height: Int) -> Unit,
    onBackToEditor: () -> Unit,
    onClose: () -> Unit,
) {
    var showCreate by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var selectedPreset by remember { mutableStateOf(0) }
    val presets = remember {
        listOf(
            Triple("9:16 竖屏", 1080, 1920),
            Triple("16:9 横屏", 1920, 1080),
            Triple("1:1 方形", 1080, 1080),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDeep)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgShell)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(PiIcons.Clapperboard, contentDescription = null, tint = AccentMint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tr("视频工作室 (HyperFrames Studio)", "HyperFrames Studio"),
                    color = TextMain,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (workspaceDir != null) {
                    Text(
                        text = workspaceDir.name,
                        color = TextSub,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasActiveProject) {
                TextButton(onClick = onBackToEditor) {
                    Text(tr("返回画布", "Resume"), color = AccentMint, fontSize = 12.sp)
                }
            }
            IconButton(onClick = onClose) {
                Icon(PiIcons.Close, contentDescription = tr("关闭", "Close"), tint = TextSub, modifier = Modifier.size(18.dp))
            }
        }
        PiHairline()

        // Create New Project Section
        if (showCreate) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(BgCard)
                    .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = tr("新建官方规范工程（videos/<slug>）", "New HyperFrames Project (videos/<slug>)"),
                    color = TextMain,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    placeholder = { Text(tr("例如 promo-reel", "e.g. promo-reel"), color = TextSub, fontSize = 13.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextMain,
                        unfocusedTextColor = TextMain,
                        focusedBorderColor = AccentMint,
                        unfocusedBorderColor = BorderSubtle,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.forEachIndexed { idx, (label, _, _) ->
                        val active = selectedPreset == idx
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) AccentMint.copy(alpha = 0.2f) else BgShell)
                                .border(1.dp, if (active) AccentMint else BorderSubtle, RoundedCornerShape(8.dp))
                                .clickable { selectedPreset = idx }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(label, color = if (active) AccentMint else TextSub, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { showCreate = false }) {
                        Text(tr("取消", "Cancel"), color = TextSub)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val (_, w, h) = presets[selectedPreset]
                            val safe = newName.trim().ifEmpty { "video-${System.currentTimeMillis() % 10000}" }
                            showCreate = false
                            newName = ""
                            onCreateProject(safe, w, h)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = OnMint),
                    ) {
                        Text(tr("创建并打开", "Create & Open"), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("工作区视频工程 (${projects.size})", "Workspace Projects (${projects.size})"),
                    color = TextSub,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Button(
                    onClick = { showCreate = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = OnMint),
                ) {
                    Icon(PiIcons.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("新建工程", "New Project"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (projects.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp),
                ) {
                    Text(
                        text = tr("当前工作区暂无 HyperFrames 工程", "No HyperFrames projects in this workspace"),
                        color = TextMain,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = tr("点击上方「新建工程」开始，或让 AI 在对话里创建视频项目", "Tap New Project above or ask AI to create a video project"),
                        color = TextSub,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(projects, key = { it.projectDir.absolutePath }) { proj ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(BgCard)
                            .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                            .clickable { onSelectProject(proj) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(AccentMint.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(PiIcons.Clapperboard, contentDescription = null, tint = AccentMint, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = proj.name.ifBlank { proj.slug },
                                color = TextMain,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${proj.width}×${proj.height} · ${proj.fps}fps · ${"%.1f".format(proj.durationMs / 1000.0)}s",
                                color = TextSub,
                                fontSize = 11.sp,
                            )
                        }
                        Icon(PiIcons.ChevronRight, contentDescription = null, tint = TextSub, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioMinimizedPill(
    projectName: String,
    onRestore: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val outerPalette = PiTheme.palette
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(BgCard)
            .border(1.dp, AccentMint.copy(alpha = 0.55f), CircleShape)
            .clickable(onClick = onRestore)
            .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(PiIcons.Clapperboard, contentDescription = null, tint = AccentMint, modifier = Modifier.size(15.dp))
        Text(
            text = projectName,
            color = TextMain,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(PiIcons.Close, contentDescription = tr("关闭 Studio", "Close Studio"), tint = outerPalette.muted, modifier = Modifier.size(14.dp))
        }
    }
}

@androidx.annotation.Keep
private class PiStudioJsBridge {
    @JavascriptInterface
    fun sendPromptToAi(prompt: String) {
        PiStudioController.sendPromptToAi(prompt)
    }

    @JavascriptInterface
    fun captureAndSendAnnotated(payloadJson: String) {
        PiStudioController.captureAndSendAnnotatedFromJs(payloadJson)
    }

    @JavascriptInterface
    fun onWebMcpResult(requestId: String, resultJson: String) {
        PiStudioController.deliverWebMcpResult(requestId, resultJson)
    }

    @JavascriptInterface
    fun openProjectPicker() {
        PiStudioController.openProjectPicker()
    }

    @JavascriptInterface
    fun minimize() {
        PiStudioController.minimize()
    }

    @JavascriptInterface
    fun saveDownloadUrl(downloadUrl: String, suggestedFilename: String) {
        PiStudioController.saveDownloadUrlToGallery(downloadUrl, suggestedFilename)
    }
}

