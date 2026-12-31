package app.pi.ui.studio

import android.graphics.Color as AndroidColor
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.components.piClickable
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piWindowHeightDp
import app.pi.ui.theme.piWindowWidthDp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
 * Supports three zero-reload live display modes via `movableContentOf`:
 *  - `StudioMode.Editor`: Full-screen mobile editor.
 *  - `StudioMode.Floating`: Draggable, freely resizable Picture-in-Picture window over Chat
 *    (surrounding Chat stays 100% touch-through; resizing/dragging never interrupts AI WebMCP).
 *  - `StudioMode.Minimized`: Ceramic edge-docked bubble while keeping the WebView alive at FULL
 *    layout dimensions off-screen (`graphicsLayer` translation + alpha 0 + non-interactive) —
 *    never collapsed to 1dp — so preview/timeline layout and AI `studio_look` / `studio_frame`
 *    keep working cleanly in the background.
 *  - `StudioMode.Closed`: Completely tears down WebView + Node server.
 */
@Composable
fun PiStudioHost(
    isChatForeground: Boolean,
    onSendToAi: (String) -> Unit,
) {
    val state by PiStudioController.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val density = LocalDensity.current

    DisposableEffect(onSendToAi) {
        PiStudioController.bindAiCallback(onSendToAi)
        onDispose { PiStudioController.bindAiCallback(null) }
    }

    var bubbleDockRight by remember { mutableStateOf(true) }
    var bubbleYFraction by remember { mutableFloatStateOf(0.50f) }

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

    // Auto-clear transient status notices after 3.2s
    LaunchedEffect(state.statusNotice) {
        if (!state.statusNotice.isNullOrBlank()) {
            delay(3_200L)
            PiStudioController.clearStatusNotice()
        }
    }

    // Hierarchical back press: close JS sheets/markup/menus first, then minimize.
    // Never hijack Chat back button while in Floating PiP or Minimized mode.
    PredictiveBackHandler(enabled = state.mode == StudioMode.Editor || state.mode == StudioMode.ProjectPicker) { progress ->
        try {
            progress.collect { /* track predictive back gesture */ }
            if (state.mode == StudioMode.Editor) {
                PiStudioController.handleEditorBackPress()
            } else if (state.project != null && state.studioUrl != null) {
                PiStudioController.restoreFromMinimized()
            } else {
                PiStudioController.close()
            }
        } catch (_: CancellationException) {
            // Gesture cancelled by user
        }
    }

    val studioUrl = state.studioUrl
    val keepWebViewAlive = studioUrl != null && state.mode != StudioMode.Closed
    val isReadyCanvas = studioUrl != null && !state.isBootingServer && state.bootError == null
    val showWebViewFull = state.mode == StudioMode.Editor && isReadyCanvas
    val showWebViewFloating = state.mode == StudioMode.Floating && isReadyCanvas && isChatForeground
    val showWebViewOffscreen = keepWebViewAlive && !showWebViewFull && !showWebViewFloating

    val windowModeStr = when {
        showWebViewFloating -> "floating"
        showWebViewFull -> "editor"
        else -> "minimized"
    }

    // Single movable WebView instance: handoff across Editor <-> Floating <-> Offscreen with zero reload
    val currentUrl by rememberUpdatedState(studioUrl)
    val currentInteractive by rememberUpdatedState(showWebViewFull || showWebViewFloating)
    val currentWindowMode by rememberUpdatedState(windowModeStr)
    val currentGeneration by rememberUpdatedState(state.webViewGeneration)

    val sharedWebView = remember {
        movableContentOf {
            val activeUrl = currentUrl
            if (activeUrl != null) {
                key(currentGeneration) {
                    OfficialStudioWebView(
                        url = activeUrl,
                        interactive = currentInteractive,
                        windowMode = currentWindowMode,
                        onRequestFileChooser = { callback, mimeTypes ->
                            pendingFileChooser?.onReceiveValue(null)
                            pendingFileChooser = callback
                            val accept = mimeTypes.ifEmpty { arrayOf("*/*") }
                            filePickerLauncher.launch(accept)
                        },
                    )
                }
            }
        }
    }

    val offscreenShiftPx = with(density) { (piWindowWidthDp().toFloat() + 160f).dp.toPx() }

    Box(modifier = Modifier.fillMaxSize()) {
        // 1. Full-screen Editor or full-size off-screen keepalive (NEVER 1.dp!)
        if (showWebViewFull) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(BgDeep)
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                sharedWebView()
            }
        } else if (showWebViewOffscreen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = 0f
                        translationX = offscreenShiftPx
                    },
            ) {
                sharedWebView()
            }
        }

        // 2. Draggable & resizable Floating Picture-in-Picture Window (touch-through outside window)
        if (showWebViewFloating) {
            StudioFloatingWindow(
                state = state,
                onInitGeometry = PiStudioController::initFloatingGeometry,
                onMove = PiStudioController::moveFloating,
                onResize = PiStudioController::resizeFloating,
                onExpandFullScreen = PiStudioController::expandToFullScreen,
                onMinimize = PiStudioController::minimize,
                onClose = PiStudioController::close,
                webViewSlot = { sharedWebView() },
            )
        }

        // 3. Project Picker & Boot Overlay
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
            StudioMode.Floating, StudioMode.Minimized, StudioMode.Closed -> Unit
        }

        // 4. Magnetic edge-docked bubble when Minimized
        AnimatedVisibility(
            visible = state.mode == StudioMode.Minimized && isChatForeground,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(PiMotion.tweenQuick()),
            exit = fadeOut(PiMotion.tweenFast()),
            label = "studio-edge-bubble",
        ) {
            StudioMiniDockBubble(
                state = state,
                dockRight = bubbleDockRight,
                onDockRightChange = { bubbleDockRight = it },
                yFraction = bubbleYFraction,
                onYFractionChange = { bubbleYFraction = it },
                onRestore = { PiStudioController.restoreFromMinimized() },
                onClose = { PiStudioController.close() },
            )
        }

        // 5. Transient native toast notice (e.g. "Saved to Gallery" / "Renderer recovered")
        val notice = state.statusNotice
        if (!notice.isNullOrBlank() && (state.mode == StudioMode.Editor || state.mode == StudioMode.Floating)) {
            Surface(
                color = BgCard.copy(alpha = 0.96f),
                shape = RoundedCornerShape(999.dp),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 72.dp)
                    .border(1.dp, BorderSubtle, RoundedCornerShape(999.dp))
                    .clickable { PiStudioController.clearStatusNotice() },
            ) {
                Text(
                    text = notice,
                    color = TextMain,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/**
 * Draggable, freely resizable Floating Video Studio Window (PiP), modeled directly on
 * `FloatingBrowserWindow`. Keeps surrounding Chat 100% touch-through, adapts to statusBar/navBar/IME
 * keyboard height, shows real-time AI WebMCP activity & export percentage, and hands off the live
 * WebView to full-screen or minimized bubble with zero reload.
 */
@Composable
private fun StudioFloatingWindow(
    state: PiStudioUiState,
    onInitGeometry: (w: Float, h: Float, x: Float, y: Float) -> Unit,
    onMove: (newXDp: Float, newYDp: Float) -> Unit,
    onResize: (newWDp: Float, newHDp: Float) -> Unit,
    onExpandFullScreen: () -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    webViewSlot: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark

    val mcpLabel = state.activeMcpToolLabel
    val exportJob = state.exportJob
    val isBusy = mcpLabel != null || exportJob.isRunning
    val projectName = state.project?.let { it.name.ifBlank { it.slug } } ?: "HyperFrames Studio"

    val pulseTransition = rememberInfiniteTransition(label = "studio-pip-pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (isBusy) 0.35f else 0.95f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 780),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "studio-pip-dot",
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenW = maxWidth.value
        val screenH = maxHeight.value
        val statusTop = with(density) { WindowInsets.statusBars.getTop(density).toDp().value }
        val navBottom = with(density) { WindowInsets.navigationBars.getBottom(density).toDp().value }
        val imeBottom = with(density) { WindowInsets.ime.getBottom(density).toDp().value }

        val marginH = 8f
        val safeTop = statusTop + 6f
        val safeBottom = maxOf(navBottom, imeBottom) + 8f

        val minW = 240f.coerceAtMost((screenW - marginH * 2f).coerceAtLeast(180f))
        val maxW = (screenW - marginH * 2f).coerceAtLeast(minW)
        val minH = 250f.coerceAtMost((screenH - safeTop - safeBottom).coerceAtLeast(180f))
        val maxH = (screenH - safeTop - safeBottom).coerceAtLeast(minH)

        LaunchedEffect(state.floatingInitialized, screenW, screenH, statusTop) {
            if (!state.floatingInitialized && screenW > 0f && screenH > 0f) {
                val initW = (maxW * 0.88f).coerceIn(minW, minOf(372f, maxW))
                val initH = (screenH * 0.50f).coerceIn(
                    minH,
                    minOf(460f, (screenH - safeTop - navBottom - 16f).coerceAtLeast(minH)),
                )
                val initX = ((screenW - initW) / 2f).coerceIn(marginH, (screenW - initW - marginH).coerceAtLeast(marginH))
                val initY = (statusTop + 52f).coerceIn(safeTop, (screenH - navBottom - initH - 12f).coerceAtLeast(safeTop))
                onInitGeometry(initW, initH, initX, initY)
            }
        }

        val effW = state.floatingWidthDp.coerceIn(minW, maxW)
        val effH = state.floatingHeightDp.coerceIn(minH, maxH)
        val maxX = (screenW - effW - marginH).coerceAtLeast(marginH)
        val maxY = (screenH - safeBottom - effH).coerceAtLeast(safeTop)
        val effX = state.floatingOffsetXDp.coerceIn(marginH, maxX)
        val effY = state.floatingOffsetYDp.coerceIn(safeTop, maxY)

        val currentEffX by rememberUpdatedState(effX)
        val currentEffY by rememberUpdatedState(effY)
        val currentMaxX by rememberUpdatedState(maxX)
        val currentMaxY by rememberUpdatedState(maxY)
        val currentSafeTop by rememberUpdatedState(safeTop)
        val currentEffW by rememberUpdatedState(effW)
        val currentEffH by rememberUpdatedState(effH)
        val currentMinW by rememberUpdatedState(minW)
        val currentMaxW by rememberUpdatedState(maxW)
        val currentMinH by rememberUpdatedState(minH)
        val currentMaxH by rememberUpdatedState(maxH)

        val shape = RoundedCornerShape(18.dp)
        val dotColor = if (isBusy) palette.accent else AccentMint

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { effX.dp.roundToPx() },
                        y = with(density) { effY.dp.roundToPx() },
                    )
                }
                .width(effW.dp)
                .height(effH.dp)
                .piFloatingCapsuleShadow(shape = shape, isDark = isDark, intensity = 0.88f)
                .clip(shape)
                .background(BgDeep)
                .border(
                    width = 0.9.dp,
                    color = if (isBusy) palette.accent.copy(alpha = 0.65f) else BorderSubtle,
                    shape = shape,
                ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Draggable Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(BgShell)
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val dxDp = dragAmount.x / density.density
                                val dyDp = dragAmount.y / density.density
                                onMove(
                                    (currentEffX + dxDp).coerceIn(marginH, currentMaxX),
                                    (currentEffY + dyDp).coerceIn(currentSafeTop, currentMaxY),
                                )
                            }
                        }
                        .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .alpha(pulseAlpha)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = projectName,
                            color = TextMain,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val statusText = when {
                            !mcpLabel.isNullOrBlank() -> mcpLabel
                            exportJob.isRunning -> tr("导出中 ${exportJob.progress}%", "Exporting ${exportJob.progress}%")
                            else -> null
                        }
                        if (statusText != null) {
                            Text(
                                text = statusText,
                                color = palette.accent,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    StudioFloatingIconBtn(
                        icon = PiIcons.Fullscreen,
                        contentDescription = tr("全屏展开", "Expand full screen"),
                        onClick = onExpandFullScreen,
                    )
                    StudioFloatingIconBtn(
                        icon = PiIcons.Remove,
                        contentDescription = tr("收起为悬浮球", "Collapse to edge bubble"),
                        onClick = onMinimize,
                    )
                    StudioFloatingIconBtn(
                        icon = PiIcons.Close,
                        contentDescription = tr("关闭视频工作室", "Close Video Studio"),
                        tint = Color(0xFFF87171),
                        onClick = onClose,
                    )
                }

                // Thin live export progress bar
                if (exportJob.isRunning) {
                    val animExport by animateFloatAsState(
                        targetValue = (exportJob.progress / 100f).coerceIn(0.04f, 1f),
                        animationSpec = PiMotion.tweenQuick(),
                        label = "studio-pip-export",
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(BorderSubtle),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animExport)
                                .height(2.dp)
                                .background(AccentMint),
                        )
                    }
                } else {
                    PiHairline()
                }

                // Live Studio WebView Viewport
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(BgDeep),
                ) {
                    webViewSlot()
                }
            }

            // Bottom-Right 28dp Diagonal Resize Grip
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(28.dp)
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val dxDp = dragAmount.x / density.density
                            val dyDp = dragAmount.y / density.density
                            val newW = (currentEffW + dxDp).coerceIn(currentMinW, currentMaxW)
                            val newH = (currentEffH + dyDp).coerceIn(currentMinH, currentMaxH)
                            onResize(newW, newH)
                        }
                    }
                    .padding(6.dp),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val gripColor = Color.White.copy(alpha = 0.42f)
                    val sw = 1.6.dp.toPx()
                    drawLine(
                        color = gripColor,
                        start = Offset(size.width * 0.28f, size.height),
                        end = Offset(size.width, size.height * 0.28f),
                        strokeWidth = sw,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = gripColor,
                        start = Offset(size.width * 0.62f, size.height),
                        end = Offset(size.width, size.height * 0.62f),
                        strokeWidth = sw,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioFloatingIconBtn(
    icon: ImageVector,
    contentDescription: String,
    tint: Color = TextSub,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun OfficialStudioWebView(
    url: String,
    interactive: Boolean,
    windowMode: String,
    onRequestFileChooser: (callback: ValueCallback<Array<Uri>>, mimeTypes: Array<String>) -> Unit,
) {
    var loadedUrl by remember { mutableStateOf<String?>(null) }
    var lastWindowMode by remember { mutableStateOf<String?>(null) }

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
                        val host = target.host.orEmpty()
                        return host != "127.0.0.1" && host != "localhost"
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        super.onPageFinished(view, pageUrl)
                        view?.evaluateJavascript(
                            "window.__piSetStudioWindowMode && window.__piSetStudioWindowMode(${org.json.JSONObject.quote(windowMode)});",
                            null,
                        )
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        super.onReceivedError(view, request, error)
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        if (view != null) {
                            PiStudioController.onWebViewRenderProcessGone(
                                wv = view,
                                didCrash = detail?.didCrash() == true,
                            )
                        }
                        return true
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
                isEnabled = interactive
                isFocusable = interactive
                isFocusableInTouchMode = interactive
                importantForAccessibility = if (interactive) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_YES
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
                webViewRef = this
                PiStudioController.onWebViewAttached(this)
                loadedUrl = url
                lastWindowMode = windowMode
                loadUrl(url)
            }
        },
        update = { wv ->
            if (wv.isEnabled != interactive) {
                wv.isEnabled = interactive
                wv.isFocusable = interactive
                wv.isFocusableInTouchMode = interactive
                wv.importantForAccessibility = if (interactive) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_YES
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
            }
            if (lastWindowMode != windowMode) {
                lastWindowMode = windowMode
                wv.evaluateJavascript(
                    "window.__piSetStudioWindowMode && window.__piSetStudioWindowMode(${org.json.JSONObject.quote(windowMode)});",
                    null,
                )
            }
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

/**
 * Ceramic edge-docked magnetic bubble shown while Video Studio is minimized on Chat.
 */
@Composable
private fun StudioMiniDockBubble(
    state: PiStudioUiState,
    dockRight: Boolean,
    onDockRightChange: (Boolean) -> Unit,
    yFraction: Float,
    onYFractionChange: (Float) -> Unit,
    onRestore: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark

    val mcpLabel = state.activeMcpToolLabel
    val isBusy = mcpLabel != null || state.exportJob.isRunning
    val projectName = state.project?.let { it.name.ifBlank { it.slug } } ?: "Studio"

    val pulseTransition = rememberInfiniteTransition(label = "studio-minidock-pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (isBusy) 0.35f else 0.9f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 820),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "studio-minidock-dot",
    )

    val screenW = piWindowWidthDp().toFloat().coerceAtLeast(240f)
    val screenH = piWindowHeightDp().toFloat().coerceAtLeast(320f)
    val statusTop = with(density) { WindowInsets.statusBars.getTop(density).toDp().value }
    val navBottom = with(density) { WindowInsets.navigationBars.getBottom(density).toDp().value }

    val bubbleSize = 52f
    val containerPad = 5f
    val totalSize = bubbleSize + containerPad * 2f
    val edgeMargin = 8f
    val minY = statusTop + 64f
    val maxY = (screenH - navBottom - totalSize - 92f).coerceAtLeast(minY)
    val rightX = (screenW - totalSize - edgeMargin).coerceAtLeast(edgeMargin)

    var dragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(if (dockRight) rightX else edgeMargin) }
    var dragY by remember { mutableFloatStateOf((screenH * yFraction).coerceIn(minY, maxY)) }

    val targetX = if (dragging) dragX else if (dockRight) rightX else edgeMargin
    val animX by animateFloatAsState(
        targetValue = targetX.coerceIn(edgeMargin, rightX),
        animationSpec = if (dragging) snap() else PiMotion.standard(),
        label = "studio-minidock-x",
    )
    val clampedY = (if (dragging) dragY else (screenH * yFraction)).coerceIn(minY, maxY)

    val currentDockRight by rememberUpdatedState(dockRight)
    val currentYFraction by rememberUpdatedState(yFraction)
    val currentOnDockRightChange by rememberUpdatedState(onDockRightChange)
    val currentOnYFractionChange by rememberUpdatedState(onYFractionChange)
    val currentRightX by rememberUpdatedState(rightX)
    val currentScreenW by rememberUpdatedState(screenW)
    val currentScreenH by rememberUpdatedState(screenH)
    val currentMinY by rememberUpdatedState(minY)
    val currentMaxY by rememberUpdatedState(maxY)

    val ringColor = if (isBusy) palette.accent else palette.success

    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { animX.dp.roundToPx() },
                        y = with(density) { clampedY.dp.roundToPx() },
                    )
                }
                .size(totalSize.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(bubbleSize.dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = {
                                dragging = true
                                dragX = if (currentDockRight) currentRightX else edgeMargin
                                dragY = (currentScreenH * currentYFraction).coerceIn(currentMinY, currentMaxY)
                            },
                            onDragEnd = {
                                dragging = false
                                currentOnDockRightChange((dragX + totalSize / 2f) >= (currentScreenW / 2f))
                                if (currentScreenH > 0f) {
                                    currentOnYFractionChange((dragY / currentScreenH).coerceIn(0.08f, 0.88f))
                                }
                            },
                            onDragCancel = {
                                dragging = false
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragX = (dragX + dragAmount.x / density.density).coerceIn(edgeMargin, currentRightX)
                                dragY = (dragY + dragAmount.y / density.density).coerceIn(currentMinY, currentMaxY)
                            },
                        )
                    }
                    .piFloatingCapsuleShadow(shape = CircleShape, isDark = isDark, intensity = 0.8f)
                    .piCeramicSurface(
                        shape = CircleShape,
                        borderColor = ringColor.copy(alpha = pulseAlpha * 0.85f),
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onRestore,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PiIcons.Clapperboard,
                    contentDescription = tr("展开视频工作室", "Expand Video Studio"),
                    modifier = Modifier.size(22.dp),
                    tint = ringColor,
                )
                Box(
                    modifier = Modifier
                        .align(if (dockRight) Alignment.TopEnd else Alignment.TopStart)
                        .padding(6.dp)
                        .size(9.dp)
                        .alpha(pulseAlpha)
                        .clip(CircleShape)
                        .background(ringColor)
                        .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
                )
            }

            Box(
                modifier = Modifier
                    .align(if (dockRight) Alignment.TopStart else Alignment.TopEnd)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .border(0.8.dp, palette.border.copy(alpha = 0.55f), CircleShape)
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onClose,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PiIcons.Close,
                    contentDescription = tr("关闭视频工作室", "Close Video Studio"),
                    modifier = Modifier.size(11.dp),
                    tint = palette.muted,
                )
            }
        }

        val ticker = when {
            !mcpLabel.isNullOrBlank() -> mcpLabel
            state.exportJob.isRunning -> tr("导出 ${state.exportJob.progress}%", "Export ${state.exportJob.progress}%")
            else -> projectName
        }
        if (ticker.isNotBlank() && !dragging) {
            Box(
                modifier = Modifier
                    .align(if (dockRight) Alignment.TopEnd else Alignment.TopStart)
                    .padding(horizontal = edgeMargin.dp)
                    .offset {
                        IntOffset(
                            x = 0,
                            y = with(density) { (clampedY + totalSize + 4f).dp.roundToPx() },
                        )
                    }
                    .widthIn(max = 148.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
                    .border(0.5.dp, ringColor.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = onRestore,
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = ticker,
                    style = PiType.label.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
    fun onMcpReady(ready: Boolean, toolCount: Int) {
        PiStudioController.onMcpReadyFromJs(ready, toolCount)
    }

    @JavascriptInterface
    fun openProjectPicker() {
        PiStudioController.openProjectPickerFromJs()
    }

    @JavascriptInterface
    fun enterFloating() {
        PiStudioController.enterFloatingFromJs()
    }

    @JavascriptInterface
    fun minimize() {
        PiStudioController.minimizeFromJs()
    }

    @JavascriptInterface
    fun close() {
        PiStudioController.closeFromJs()
    }

    @JavascriptInterface
    fun saveDownloadUrl(downloadUrl: String, suggestedFilename: String) {
        PiStudioController.saveDownloadUrlToGallery(downloadUrl, suggestedFilename)
    }
}
