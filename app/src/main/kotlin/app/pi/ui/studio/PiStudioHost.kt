package app.pi.ui.studio

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.studio.editor.StudioCanvasAnnotation
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiPredictiveBackHandler
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.piWindowWidthDp
import app.pi.ui.theme.rememberPiPredictiveBackState
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Top-level host for the native HyperFrames Studio workspace, mounted once inside `PiRoot`.
 *
 * Strictly zero-cost when closed (`mode == StudioMode.Closed`). When open, wraps its subtree in
 * upstream-identical dark graphite [StudioPalette.AsPiPalette] so the preview well, timeline,
 * transport bar, and all 14 inspector panels form one cohesive pro video editing suite regardless
 * of the chat screen's light/dark theme.
 */
@Composable
fun PiStudioHost(
    isChatForeground: Boolean,
    onSendToAi: (prompt: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by PiStudioController.state.collectAsStateWithLifecycle()
    if (state.mode == StudioMode.Closed) return

    val context = LocalContext.current
    val outerPalette = PiTheme.palette
    val haptic = LocalHapticFeedback.current
    val isWideLayout = piWindowWidthDp() >= 600

    // Auto-dismiss transient status notices cleanly after 2.8s
    LaunchedEffect(state.statusNotice) {
        if (state.statusNotice != null) {
            delay(2_800L)
            PiStudioController.clearStatusNotice()
        }
    }

    // Multi-media system picker (video + image + audio, API 26+)
    val mediaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            for (u in uris) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            PiStudioController.importLocalMediaUris(uris)
        }
    }

    // Minimized floating context chip when user returned to chat
    if (state.mode == StudioMode.Minimized) {
        if (!isChatForeground) return
        Box(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(bottom = 86.dp, end = 14.dp),
            contentAlignment = Alignment.BottomEnd,
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = outerPalette.cardBg,
                tonalElevation = 0.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .border(0.75.dp, outerPalette.accent.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                    .clickable { PiStudioController.restoreFromMinimized() },
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(PiIcons.Clapperboard, contentDescription = null, tint = outerPalette.accent, modifier = Modifier.size(16.dp))
                    Text(
                        text = state.project?.name ?: tr("视频工作室", "Studio"),
                        color = outerPalette.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.exportJob.isRunning) {
                        Text(
                            text = "${state.exportJob.progress}%",
                            color = outerPalette.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    IconButton(
                        onClick = { PiStudioController.close() },
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(PiIcons.Close, contentDescription = tr("关闭 Studio", "Close Studio"), tint = outerPalette.muted, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
        return
    }

    // Predictive back gesture hierarchy: Fullscreen -> AnnotationMode -> Panel -> Minimize
    val backState = rememberPiPredictiveBackState()
    PiPredictiveBackHandler(enabled = state.mode == StudioMode.Open, state = backState) {
        when {
            state.stageMode == StudioStageMode.Fullscreen -> PiStudioController.toggleFullscreen()
            state.annotationMode -> PiStudioController.toggleAnnotationMode()
            state.activePanel != StudioPanel.None -> PiStudioController.closePanel()
            else -> PiStudioController.minimize()
        }
    }

    // Scoped upstream dark graphite theme for the entire Studio surface & every inspector sheet
    PiTheme(
        dark = true,
        palette = StudioPalette.AsPiPalette,
        typographyProfile = PiTheme.typography,
    ) {
        val palette = PiTheme.palette
        var moreMenuOpen by remember { mutableStateOf(false) }

        Surface(
            modifier = modifier
                .fillMaxSize()
                .piPredictiveBackTransform(backState),
            color = StudioPalette.ShellBg,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                // ---- Top Bar (46dp, dark graphite, zero clutter) ----
                if (state.stageMode != StudioStageMode.Fullscreen) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .background(StudioPalette.Surface)
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { PiStudioController.minimize() }, modifier = Modifier.size(34.dp)) {
                            Icon(PiIcons.ExpandMore, contentDescription = tr("最小化", "Minimize"), tint = StudioPalette.TextPrimary, modifier = Modifier.size(18.dp))
                        }

                        // Project switcher + resolution badge + sub-composition breadcrumb trail
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { PiStudioController.openPanel(StudioPanel.Projects) }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = state.project?.name ?: tr("选择工程", "Select Project"),
                                    color = StudioPalette.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Icon(PiIcons.ExpandMore, contentDescription = null, tint = StudioPalette.TextMuted, modifier = Modifier.size(14.dp))
                            }
                            state.composition?.let { c ->
                                Text(
                                    text = "${c.width}×${c.height}",
                                    color = StudioPalette.TextMuted,
                                    fontSize = 10.sp,
                                    style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(StudioPalette.SurfaceRaised)
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                            if (state.breadcrumbs.size > 1) {
                                state.breadcrumbs.forEachIndexed { idx, crumb ->
                                    Text("›", color = StudioPalette.TextMuted, fontSize = 12.sp)
                                    val label = crumb.substringAfterLast('/').removeSuffix(".html")
                                    Text(
                                        text = label,
                                        color = if (idx == state.breadcrumbs.lastIndex) StudioPalette.Accent else StudioPalette.TextMuted,
                                        fontSize = 11.sp,
                                        fontWeight = if (idx == state.breadcrumbs.lastIndex) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable { PiStudioController.navigateBreadcrumb(idx) }
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }

                        // Lint status trigger
                        IconButton(onClick = { PiStudioController.openPanel(StudioPanel.Lint) }, modifier = Modifier.size(32.dp)) {
                            val hasErr = state.lintIssues.any { it.severity.equals("error", ignoreCase = true) }
                            Icon(
                                imageVector = if (hasErr) PiIcons.Error else PiIcons.CheckCircle,
                                contentDescription = tr("工程检查", "Check"),
                                tint = if (hasErr) StudioPalette.Danger else StudioPalette.TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }

                        // Overflow menu (Grid, Safe Area, Split All, Group, Storyboard, Slideshow, Renders, Source, History, Close)
                        Box {
                            IconButton(onClick = { moreMenuOpen = true }, modifier = Modifier.size(32.dp)) {
                                Icon(PiIcons.More, contentDescription = tr("更多", "More"), tint = StudioPalette.TextSecondary, modifier = Modifier.size(17.dp))
                            }
                            DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(if (state.showGrid) tr("隐藏三分网格 ✓", "Hide Grid ✓") else tr("显示三分网格", "Show Grid")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.toggleGrid() },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (state.showSafeArea) tr("隐藏安全区 ✓", "Hide Safe Area ✓") else tr("显示安全区", "Show Safe Area")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.toggleSafeArea() },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("全轨一刀切", "Split All Tracks")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.splitAllTracksAtPlayhead() },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("编组已选图层", "Group Selected")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.groupSelectedClips() },
                                )
                                if (state.primarySelectedClip?.groupId?.isNotBlank() == true) {
                                    DropdownMenuItem(
                                        text = { Text(tr("解散当前编组", "Ungroup")) },
                                        onClick = { moreMenuOpen = false; PiStudioController.ungroupSelectedClip() },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(tr("运动模糊设置", "Motion Blur")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.MotionBlur) },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("分镜板视图", "Storyboard")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.Storyboard) },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("幻灯片 / PDF 导出", "Slideshow / PDF")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.Slideshow) },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("成片库 (renders/)", "Renders Library")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.Renders) },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (state.multiSelectMode) tr("退出多选模式 ✓", "Exit Multi-Select ✓")
                                            else tr("多选图层模式", "Multi-Select Mode"),
                                        )
                                    },
                                    onClick = { moreMenuOpen = false; PiStudioController.toggleMultiSelectMode() },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (state.linkedSelection) tr("音画联动选择 ✓", "Linked Selection ✓")
                                            else tr("音画独立选择", "Unlinked Selection"),
                                        )
                                    },
                                    onClick = { moreMenuOpen = false; PiStudioController.toggleLinkedSelection() },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("查看当前源码", "View Source")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.SourceViewer) },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("历史记录", "History")) },
                                    onClick = { moreMenuOpen = false; PiStudioController.openPanel(StudioPanel.History) },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("关闭 Studio 并释放内存", "Close Studio & Free RAM"), color = StudioPalette.Danger) },
                                    onClick = { moreMenuOpen = false; PiStudioController.close() },
                                )
                            }
                        }

                        // Upstream emerald Export CTA button
                        Box(
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(StudioPalette.Accent)
                                .clickable { PiStudioController.openPanel(StudioPanel.Export) }
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = if (state.exportJob.isRunning) "${state.exportJob.progress}%" else tr("导出", "Export"),
                                color = StudioPalette.OnAccent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    PiHairline()
                }

                if (state.isBusy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp), color = StudioPalette.Accent)
                }

                // Crash recovery draft notice if present
                if (state.recoveryDraft != null && state.stageMode != StudioStageMode.Fullscreen) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(StudioPalette.SurfaceRaised)
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(tr("发现上次未保存的恢复草稿", "Unsaved recovery draft found"), color = StudioPalette.TextPrimary, fontSize = 11.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { PiStudioController.dismissRecoveryDraft() }) {
                            Text(tr("忽略", "Dismiss"), color = StudioPalette.TextMuted, fontSize = 11.sp)
                        }
                        TextButton(onClick = { PiStudioController.restoreRecoveryDraft() }) {
                            Text(tr("恢复", "Restore"), color = StudioPalette.Accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                val proj = state.project
                val comp = state.composition

                if (proj == null || comp == null) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        StudioProjectListPanel(
                            projects = state.projects,
                            currentProjectDir = null,
                            onOpenProject = { PiStudioController.openProject(context, it) },
                            onCreateProject = { slug, title, w, h, fps, dur ->
                                PiStudioController.createAndOpenProject(context, slug, title, w, h, fps, dur)
                            },
                            onClose = { PiStudioController.minimize() },
                        )
                    }
                    return@Column
                }

                // ---- Preview Stage (100% Unobstructed Video Canvas — ZERO floating HUD clutter!) ----
                val stageComposable: @Composable (Modifier) -> Unit = { stageMod ->
                    Box(modifier = stageMod) {
                        StudioPreviewStage(
                            projectDir = proj.projectDir,
                            composition = comp,
                            playheadMs = state.playheadMs,
                            isPlaying = state.isPlaying,
                            playbackRate = state.playbackRate,
                            previewMuted = state.previewMuted,
                            reloadVersion = state.reloadVersion,
                            showSafeArea = state.showSafeArea,
                            showGrid = state.showGrid,
                            proxyTranscoder = PiStudioController.activeProxyTranscoder(),
                            conflict = state.externalConflict,
                            onKeepLocalEdits = { PiStudioController.resolveConflictKeepMine() },
                            onAcceptAiEdits = { PiStudioController.resolveConflictAcceptAi() },
                            onPlayheadFromWebView = { PiStudioController.onPlayheadFromWebView(it) },
                            onRuntimeTimelineFromWebView = { PiStudioController.onRuntimeTimelineFromWebView(it) },
                            onStageSizeFromWebView = { w, h, d -> PiStudioController.onStageSizeFromWebView(w, h, d) },
                            onWebViewReady = { PiStudioController.onWebViewReady(it) },
                            onWebViewDisposed = { PiStudioController.onWebViewDisposed() },
                            overlayContent = {
                                StudioCanvasOverlay(
                                    composition = comp,
                                    selectedClip = state.primarySelectedClip,
                                    overlay = state.selectedOverlay,
                                    playheadMs = state.playheadMs,
                                    cropMaskMode = state.cropMaskMode,
                                    recordingMotionPath = state.recordingMotionPath,
                                    annotationMode = state.annotationMode,
                                    annotations = state.annotations,
                                    activeAnnotationId = state.activeAnnotationId,
                                    onTapHitTest = { nx, ny -> PiStudioController.hitTestAtNormalizedPoint(nx, ny) },
                                    onAddAnnotation = { l, t, w, h, box ->
                                        PiStudioController.addCanvasAnnotation(l, t, w, h, box)
                                    },
                                    onSelectAnnotation = { PiStudioController.selectAnnotation(it) },
                                    onAskAiForSelected = { PiStudioController.openPanel(StudioPanel.AskAi) },
                                    onOpenStyleForSelected = { PiStudioController.openPanel(StudioPanel.StyleAndMask) },
                                    onDeleteSelected = { PiStudioController.deleteSelectedClips() },
                                    onPreviewOffset = { hf, dom, dx, dy, sx, sy, rot, clr ->
                                        PiStudioController.previewCanvasOffset(hf, dom, dx, dy, sx, sy, rot, clr)
                                    },
                                    onCommitTransform = { ov, dx, dy, nw, nh, ang ->
                                        PiStudioController.commitCanvasTransform(ov, dx, dy, nw, nh, ang)
                                    },
                                    onCommitTextEdit = { hf, dom, txt -> PiStudioController.updateElementText(hf, dom, txt) },
                                    onCommitCropInset = { hf, dom, t, r, b, l ->
                                        PiStudioController.patchElementStyles(
                                            hf,
                                            dom,
                                            "Crop mask",
                                            mapOf("clip-path" to "inset(${t}% ${r}% ${b}% ${l}%)"),
                                        )
                                    },
                                    onCommitMotionPath = { clip, startSec, durSec, samples ->
                                        PiStudioController.commitRecordedMotionPath(clip, startSec, durSec, samples)
                                    },
                                    onDraggingChanged = { PiStudioController.setDraggingOnCanvas(it) },
                                )
                            },
                            modifier = Modifier.fillMaxSize(),
                        )

                        // Only show Exit pill in Fullscreen mode (never over normal stage)
                        if (state.stageMode == StudioStageMode.Fullscreen) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(10.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0xB8111215))
                                    .border(0.75.dp, StudioPalette.BorderStrong, RoundedCornerShape(999.dp))
                                    .clickable { PiStudioController.toggleFullscreen() }
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                            ) {
                                Text(tr("退出全屏", "Exit Fullscreen"), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            }
                        }

                        // Transient status toast
                        state.statusNotice?.let { msg ->
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 8.dp),
                                shape = RoundedCornerShape(999.dp),
                                color = StudioPalette.SurfaceRaised.copy(alpha = 0.94f),
                                tonalElevation = 0.dp,
                            ) {
                                Text(
                                    text = msg,
                                    color = StudioPalette.TextPrimary,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                // Active Inspector Panel Router (all rendered inside dark graphite PiTheme!)
                val inspectorComposable: @Composable (Modifier) -> Unit = { panelMod ->
                    Box(modifier = panelMod.background(StudioPalette.ShellBg)) {
                        when (state.activePanel) {
                            StudioPanel.Projects -> StudioProjectListPanel(
                                projects = state.projects,
                                currentProjectDir = proj.projectDir,
                                currentComposition = comp,
                                onOpenProject = { PiStudioController.openProject(context, it) },
                                onCreateProject = { slug, title, w, h, fps, dur ->
                                    PiStudioController.createAndOpenProject(context, slug, title, w, h, fps, dur)
                                },
                                onUpdateMetadata = { w, h, dur -> PiStudioController.updateCompositionMetadata(w, h, dur) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.StyleAndMask -> StudioStyleAndMaskPanel(
                                clip = state.primarySelectedClip,
                                computedStyle = state.selectedStyle,
                                cropMaskMode = state.cropMaskMode,
                                onToggleCropMask = { PiStudioController.toggleCropMaskMode() },
                                onUpdateText = { hf, dom, txt -> PiStudioController.updateElementText(hf, dom, txt) },
                                onPatchStyles = { hf, dom, lbl, map -> PiStudioController.patchElementStyles(hf, dom, lbl, map) },
                                onReorderLayer = { PiStudioController.reorderSelectedLayer(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Variables -> StudioVariablesPanel(
                                composition = comp,
                                onSaveVariables = { PiStudioController.saveVariables(it) },
                                onDeclareVariable = { id, label, type, def -> PiStudioController.declareNewVariable(id, label, type, def) },
                                onRemoveVariable = { PiStudioController.removeVariableDeclaration(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Lint -> StudioLintPanel(
                                issues = state.lintIssues,
                                checking = state.lintChecking,
                                onRunCheck = { PiStudioController.runLintCheck() },
                                onJumpToTimeMs = { PiStudioController.seekTo(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Export, StudioPanel.Renders -> StudioExportAndRendersPanel(
                                exportJob = state.exportJob,
                                renders = state.renders,
                                initialShowRenders = state.activePanel == StudioPanel.Renders,
                                onStartExport = { q, gal -> PiStudioController.startHardwareExport(q, gal) },
                                onCancelExport = { PiStudioController.cancelHardwareExport() },
                                onSaveToGallery = { PiStudioController.saveRenderToGallery(it) },
                                onExportPortableBundle = { PiStudioController.exportPortableDesktopBundle() },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.History -> StudioHistoryPanel(
                                entries = state.historyEntries,
                                canUndo = state.canUndo,
                                canRedo = state.canRedo,
                                onUndo = { PiStudioController.undo() },
                                onRedo = { PiStudioController.redo() },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.SourceViewer -> StudioSourceViewerPanel(
                                relativePath = comp.relativeHtmlPath,
                                rawHtml = comp.rawHtml,
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.AskAi -> StudioAskAiPanel(
                                selectedCount = state.selectedHfIds.size,
                                playheadMs = state.playheadMs,
                                onSubmitToAi = { instruction, minimizeAfter ->
                                    val msg = PiStudioController.buildAiHandoffMessage(instruction)
                                    if (minimizeAfter) PiStudioController.minimize() else PiStudioController.closePanel()
                                    onSendToAi(msg)
                                },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.GsapAndPath -> StudioGsapAndMotionPathPanel(
                                selectedClip = state.primarySelectedClip,
                                animations = state.gsapAnimations,
                                recordingMotionPath = state.recordingMotionPath,
                                onAddPresetAnimation = { m, p, d, e -> PiStudioController.addGsapAnimationForSelected(m, p, d, e) },
                                onUpdateAnimation = { id, dur, pos, ez -> PiStudioController.updateGsapAnimationById(id, dur, pos, ez) },
                                onAddKeyframeAtPlayhead = { anim, props, ez -> PiStudioController.addKeyframeAtPlayheadForAnimation(anim, props, ez) },
                                onConvertToKeyframes = { PiStudioController.convertAnimationToKeyframes(it) },
                                onToggleArcPath = { id, en -> PiStudioController.setAnimationArcPath(id, en) },
                                onRemoveAnimation = { PiStudioController.removeGsapAnimationById(it) },
                                onToggleRecordMotionPath = { PiStudioController.setRecordingMotionPath(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.CatalogAndSfx -> StudioCatalogAndSfxPanel(
                                catalogItems = state.catalogItems,
                                sfxItems = state.sfxItems,
                                onInstallCatalogItem = { PiStudioController.installCatalogItem(it) },
                                onAuditionSfx = { PiStudioController.auditionBundledSfx(it) },
                                onInsertSfx = { PiStudioController.insertBundledSfx(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Captions -> StudioCaptionsPanel(
                                existingWords = state.captionWords,
                                durationMs = comp.durationMs,
                                onApplyCaptions = { words, sz, col, act, pre, wpg, vPos, pill, weight ->
                                    PiStudioController.applyCaptions(words, sz, col, act, pre, wpg, vPos, pill, weight)
                                },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.ColorAndVfx -> StudioColorAndVfxPanel(
                                selectedClip = state.primarySelectedClip,
                                composition = comp,
                                registries = state.officialRegistries,
                                scopeHistogram = state.scopeHistogram,
                                projectLutFiles = state.projectLutFiles,
                                onRefreshScope = { PiStudioController.sampleScopeHistogram() },
                                onApplyColorGrading = { clip, json -> PiStudioController.applyColorGrading(clip, json) },
                                onApplyVfxChain = { clip, json -> PiStudioController.applyVfxChain(clip, json) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.AudioAndBeat -> StudioAudioAndBeatPanel(
                                selectedClip = state.primarySelectedClip,
                                registries = state.officialRegistries,
                                audioReport = state.audioReport,
                                useWebAudioFx = true,
                                syncOffsetFrames = state.primarySelectedClip?.let { state.syncOffsets[it.hfId] } ?: 0,
                                onMoveIntoSync = { state.primarySelectedClip?.let { PiStudioController.moveClipIntoSync(it) } },
                                onSlipIntoSync = { state.primarySelectedClip?.let { PiStudioController.slipClipIntoSync(it) } },
                                onApplyAudio = { clip, vol, rate, fadeIn, fadeOut, duck, fx ->
                                    PiStudioController.applyAudioSettings(clip, vol, rate, fadeIn, fadeOut, duck, fx)
                                },
                                onSnapToBeat = { PiStudioController.snapSelectedClipToNearestBeat() },
                                onSplitOnBeats = { PiStudioController.splitSelectedClipOnBeats() },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.MotionBlur -> StudioMotionBlurPanel(
                                composition = comp,
                                selectedClip = state.primarySelectedClip,
                                onApplyMotionBlur = { en, sh, smp, sp -> PiStudioController.applyMotionBlur(en, sh, smp, sp) },
                                onApplyClipMotionBlur = { clip, mode -> PiStudioController.applyMotionBlurForClip(clip, mode) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Storyboard -> StudioStoryboardPanel(
                                composition = comp,
                                onJumpToClip = { c ->
                                    PiStudioController.selectClip(c.hfId)
                                    PiStudioController.seekTo(c.startMs)
                                },
                                onDrillSubComposition = { PiStudioController.drillIntoSubComposition(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.Slideshow -> StudioSlideshowPanel(
                                composition = comp,
                                playheadMs = state.playheadMs,
                                onSaveSlides = { PiStudioController.saveSlideshowSlides(it) },
                                onExportPdf = { PiStudioController.exportSlideshowPdf() },
                                onJumpMs = { PiStudioController.seekTo(it) },
                                onClose = { PiStudioController.closePanel() },
                            )
                            StudioPanel.None -> Unit
                        }
                    }
                }

                // Visual Canvas Annotation Composer Pane (replaces timeline smoothly in Annotation Mode)
                val annotationPaneComposable: @Composable (Modifier) -> Unit = { paneMod ->
                    StudioAnnotationComposerPane(
                        composition = comp,
                        annotations = state.annotations,
                        activeAnnotationId = state.activeAnnotationId,
                        onSelectAnnotation = { PiStudioController.selectAnnotation(it) },
                        onUpdateNote = { id, note -> PiStudioController.updateAnnotationNote(id, note) },
                        onRemoveAnnotation = { PiStudioController.removeAnnotation(it) },
                        onClearAll = { PiStudioController.clearAnnotations() },
                        onSendToAi = { overall ->
                            PiStudioController.captureAnnotatedFrameAndSendToAi(overall) { prompt ->
                                PiStudioController.minimize()
                                onSendToAi(prompt)
                            }
                        },
                        onExit = { PiStudioController.toggleAnnotationMode() },
                        modifier = paneMod,
                    )
                }

                val transportBarComposable: @Composable (Boolean) -> Unit = { compact ->
                    ThumbTransportBar(
                        playheadMs = state.playheadMs,
                        durationMs = comp.durationMs,
                        isPlaying = state.isPlaying,
                        previewMuted = state.previewMuted,
                        annotationMode = state.annotationMode,
                        annotationCount = state.annotations.size,
                        canUndo = state.canUndo,
                        canRedo = state.canRedo,
                        compact = compact,
                        onTogglePlay = { PiStudioController.togglePlayback() },
                        onStepFrame = { PiStudioController.stepFrame(it) },
                        onToggleMute = { PiStudioController.togglePreviewMuted() },
                        onToggleAnnotate = { PiStudioController.toggleAnnotationMode() },
                        onUndo = { PiStudioController.undo() },
                        onRedo = { PiStudioController.redo() },
                        onSplit = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            PiStudioController.splitSelectedClipAtPlayhead()
                        },
                        onFreeze = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            PiStudioController.insertFreezeFrameAtPlayhead()
                        },
                        onToggleFullscreen = { PiStudioController.toggleFullscreen() },
                    )
                }

                // ---- Main Body: Fullscreen vs Wide Landscape Split vs Portrait ----
                if (state.stageMode == StudioStageMode.Fullscreen) {
                    stageComposable(Modifier.weight(1f).fillMaxWidth())
                    transportBarComposable(true)
                } else if (isWideLayout) {
                    Row(modifier = Modifier.weight(0.62f).fillMaxWidth()) {
                        stageComposable(Modifier.weight(1f).fillMaxHeight())
                        when {
                            state.annotationMode -> annotationPaneComposable(Modifier.width(340.dp).fillMaxHeight())
                            state.activePanel != StudioPanel.None -> inspectorComposable(Modifier.width(340.dp).fillMaxHeight())
                        }
                    }
                    transportBarComposable(false)
                    StudioTimelinePane(
                        projectDir = proj.projectDir,
                        composition = comp,
                        playheadMs = state.playheadMs,
                        selectedHfIds = state.selectedHfIds,
                        audioReport = state.audioReport,
                        onSeekMs = { PiStudioController.seekTo(it) },
                        onSelectClip = { PiStudioController.selectClip(it.hfId) },
                        onDrillSubComposition = { PiStudioController.drillIntoSubComposition(it) },
                        onMoveClip = { c, s, t -> PiStudioController.moveClip(c, s, t) },
                        onTrimClip = { c, s, d -> PiStudioController.trimClip(c, s, d) },
                        modifier = Modifier.weight(0.38f).fillMaxWidth(),
                    )
                } else {
                    val stageWeight by animateFloatAsState(
                        targetValue = when {
                            state.annotationMode -> 0.50f
                            state.stageMode == StudioStageMode.Inspect -> 0.36f
                            else -> 0.48f
                        },
                        animationSpec = tween(200),
                        label = "studioStageWeight",
                    )
                    val lowerWeight = (1f - stageWeight).coerceAtLeast(0.40f)

                    stageComposable(Modifier.weight(stageWeight).fillMaxWidth())
                    transportBarComposable(state.stageMode == StudioStageMode.Inspect)

                    when {
                        state.annotationMode -> annotationPaneComposable(Modifier.weight(lowerWeight).fillMaxWidth())
                        state.activePanel != StudioPanel.None -> inspectorComposable(Modifier.weight(lowerWeight).fillMaxWidth())
                        else -> StudioTimelinePane(
                            projectDir = proj.projectDir,
                            composition = comp,
                            playheadMs = state.playheadMs,
                            selectedHfIds = state.selectedHfIds,
                            audioReport = state.audioReport,
                            onSeekMs = { PiStudioController.seekTo(it) },
                            onSelectClip = { PiStudioController.selectClip(it.hfId) },
                            onDrillSubComposition = { PiStudioController.drillIntoSubComposition(it) },
                            onMoveClip = { c, s, t -> PiStudioController.moveClip(c, s, t) },
                            onTrimClip = { c, s, d -> PiStudioController.trimClip(c, s, d) },
                            modifier = Modifier.weight(lowerWeight).fillMaxWidth(),
                        )
                    }
                }

                // ---- Context-Aware Dark Graphite Bottom Dock (58dp) ----
                if (state.stageMode != StudioStageMode.Fullscreen && !state.annotationMode) {
                    PiHairline()
                    val selected = state.primarySelectedClip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .background(StudioPalette.Surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (selected == null) {
                            BottomToolItem(
                                icon = PiIcons.Draw,
                                label = tr("标注改图", "Annotate"),
                                active = state.annotationMode,
                                accentTint = StudioPalette.Annotation,
                                onClick = { PiStudioController.toggleAnnotationMode() },
                            )
                            BottomToolItem(
                                icon = PiIcons.Sparkles,
                                label = tr("问 AI", "Ask AI"),
                                active = state.activePanel == StudioPanel.AskAi,
                                onClick = { PiStudioController.openPanel(StudioPanel.AskAi) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Add,
                                label = tr("素材", "Media"),
                                onClick = { mediaPicker.launch(arrayOf("video/*", "image/*", "audio/*")) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Edit,
                                label = tr("加文字", "Text"),
                                onClick = { PiStudioController.insertTextLayer() },
                            )
                            BottomToolItem(
                                icon = PiIcons.Captions,
                                label = tr("字幕", "Captions"),
                                active = state.activePanel == StudioPanel.Captions,
                                onClick = { PiStudioController.openPanel(StudioPanel.Captions) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Package,
                                label = tr("组件/音效", "Catalog"),
                                active = state.activePanel == StudioPanel.CatalogAndSfx,
                                onClick = { PiStudioController.openPanel(StudioPanel.CatalogAndSfx) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Palette,
                                label = tr("调色/VFX", "Color"),
                                active = state.activePanel == StudioPanel.ColorAndVfx,
                                onClick = { PiStudioController.openPanel(StudioPanel.ColorAndVfx) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Audio,
                                label = tr("音频/FX", "Audio"),
                                active = state.activePanel == StudioPanel.AudioAndBeat,
                                onClick = { PiStudioController.openPanel(StudioPanel.AudioAndBeat) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Tune,
                                label = tr("变量", "Vars"),
                                active = state.activePanel == StudioPanel.Variables,
                                onClick = { PiStudioController.openPanel(StudioPanel.Variables) },
                            )
                        } else {
                            BottomToolItem(
                                icon = PiIcons.Sparkles,
                                label = tr("问 AI", "Ask AI"),
                                active = state.activePanel == StudioPanel.AskAi,
                                onClick = { PiStudioController.openPanel(StudioPanel.AskAi) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Cut,
                                label = tr("切分", "Split"),
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    PiStudioController.splitSelectedClipAtPlayhead()
                                },
                            )
                            BottomToolItem(
                                icon = PiIcons.Tune,
                                label = tr("样式/蒙版", "Style"),
                                active = state.activePanel == StudioPanel.StyleAndMask,
                                onClick = { PiStudioController.openPanel(StudioPanel.StyleAndMask) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Timeline,
                                label = tr("动画/路径", "Anim"),
                                active = state.activePanel == StudioPanel.GsapAndPath,
                                onClick = { PiStudioController.openPanel(StudioPanel.GsapAndPath) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Palette,
                                label = tr("调色/VFX", "Color"),
                                active = state.activePanel == StudioPanel.ColorAndVfx,
                                onClick = { PiStudioController.openPanel(StudioPanel.ColorAndVfx) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Audio,
                                label = tr("音频/FX", "Audio"),
                                active = state.activePanel == StudioPanel.AudioAndBeat,
                                onClick = { PiStudioController.openPanel(StudioPanel.AudioAndBeat) },
                            )
                            BottomToolItem(
                                icon = PiIcons.Copy,
                                label = tr("复制", "Dup"),
                                onClick = { PiStudioController.duplicateSelectedClip() },
                            )
                            BottomToolItem(
                                icon = if (selected.hidden) PiIcons.VisibilityOff else PiIcons.Visibility,
                                label = if (selected.hidden) tr("显示", "Show") else tr("隐藏", "Hide"),
                                onClick = { PiStudioController.toggleSelectedClipHidden() },
                            )
                            BottomToolItem(
                                icon = if (selected.muted) PiIcons.VolumeOff else PiIcons.VolumeUp,
                                label = if (selected.muted) tr("取消静音", "Unmute") else tr("静音", "Mute"),
                                onClick = { PiStudioController.toggleSelectedClipMuted() },
                            )
                            BottomToolItem(
                                icon = PiIcons.Link,
                                label = if (selected.linkId.isNotBlank()) tr("解绑", "Unlink") else tr("关联", "Link"),
                                onClick = { PiStudioController.toggleSelectedClipLink() },
                            )
                            BottomToolItem(
                                icon = PiIcons.Delete,
                                label = tr("波纹删", "Ripple"),
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    PiStudioController.rippleDeleteSelectedClip()
                                },
                            )
                            BottomToolItem(
                                icon = PiIcons.Close,
                                label = tr("删除", "Delete"),
                                onClick = { PiStudioController.deleteSelectedClips() },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioAnnotationComposerPane(
    composition: StudioParsedComposition,
    annotations: List<StudioCanvasAnnotation>,
    activeAnnotationId: String?,
    onSelectAnnotation: (String?) -> Unit,
    onUpdateNote: (id: String, note: String) -> Unit,
    onRemoveAnnotation: (id: String) -> Unit,
    onClearAll: () -> Unit,
    onSendToAi: (overallInstruction: String) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var overallDraft by remember { mutableStateOf("") }
    val active = annotations.firstOrNull { it.id == activeAnnotationId } ?: annotations.lastOrNull()

    Column(
        modifier = modifier
            .background(StudioPalette.ShellBg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(StudioPalette.Annotation),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = tr("画布标注 (${annotations.size})", "Canvas Markup (${annotations.size})"),
                color = StudioPalette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (annotations.isNotEmpty()) {
                TextButton(onClick = onClearAll) {
                    Text(tr("清空", "Clear"), color = StudioPalette.TextMuted, fontSize = 11.sp)
                }
            }
            TextButton(onClick = onExit) {
                Text(tr("返回时间轴", "Timeline"), color = StudioPalette.TextSecondary, fontSize = 11.sp)
            }
        }

        // Numbered pin selector strip
        if (annotations.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(StudioPalette.Surface)
                    .padding(14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tr(
                        "直接在上方视频画面点击落标点 ① ② ③，或拖动框选要修改的区域，写完需求后一键带标注截图发给 AI。",
                        "Tap the preview frame to drop pins ① ② ③ or drag a box around any region, then send the annotated frame straight to AI.",
                    ),
                    color = StudioPalette.TextMuted,
                    fontSize = 12.sp,
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (ann in annotations) {
                    val isSel = ann.id == active?.id
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isSel) StudioPalette.Annotation.copy(alpha = 0.22f) else StudioPalette.SurfaceRaised)
                            .border(
                                0.75.dp,
                                if (isSel) StudioPalette.Annotation else StudioPalette.Hairline,
                                RoundedCornerShape(999.dp),
                            )
                            .clickable { onSelectAnnotation(ann.id) }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(StudioPalette.Annotation),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ann.number.toString(), color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = formatTimecode(ann.timeMs),
                            color = StudioPalette.TextPrimary,
                            fontSize = 10.sp,
                            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        )
                    }
                }
            }

            if (active != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .clip(RoundedCornerShape(10.dp))
                        .background(StudioPalette.Surface)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val px = (active.leftNorm * composition.width).roundToInt()
                        val py = (active.topNorm * composition.height).roundToInt()
                        val hitDesc = when {
                            active.hitText.isNotBlank() -> "<${active.hitTag}> ${active.hitText.take(22)}"
                            active.hitDomId.isNotBlank() -> "#${active.hitDomId}"
                            active.hitTag.isNotBlank() -> "<${active.hitTag}> ($px,$py)"
                            else -> "($px, $py)"
                        }
                        Text(
                            text = "#${active.number} · $hitDesc",
                            color = StudioPalette.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onRemoveAnnotation(active.id) }, modifier = Modifier.size(26.dp)) {
                            Icon(PiIcons.Delete, contentDescription = tr("删除标点", "Remove pin"), tint = StudioPalette.TextMuted, modifier = Modifier.size(14.dp))
                        }
                    }

                    // One-tap quick mobile edit chips
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            tr("放大一点", "Make larger"),
                            tr("改配色", "Change color"),
                            tr("移到居中", "Center it"),
                            tr("加动效", "Add animation"),
                            tr("去掉这里", "Remove this"),
                        ).forEach { chip ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(StudioPalette.SurfaceRaised)
                                    .clickable {
                                        val next = if (active.note.isBlank()) chip else "${active.note}，$chip"
                                        onUpdateNote(active.id, next)
                                    }
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(chip, color = StudioPalette.TextSecondary, fontSize = 11.sp)
                            }
                        }
                    }

                    OutlinedTextField(
                        value = active.note,
                        onValueChange = { onUpdateNote(active.id, it) },
                        label = { Text(tr("标点 #${active.number} 的修改说明", "Note for pin #${active.number}")) },
                        placeholder = { Text(tr("例：把这行字放大加金色描边", "e.g. Make headline larger with gold glow")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // Bottom send bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = overallDraft,
                onValueChange = { overallDraft = it },
                placeholder = { Text(tr("补充整体要求（可选）", "Overall note (optional)"), fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { onSendToAi(overallDraft.trim()) },
                enabled = annotations.isNotEmpty() || overallDraft.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = StudioPalette.Accent,
                    contentColor = StudioPalette.OnAccent,
                ),
            ) {
                Text(
                    text = if (annotations.isNotEmpty()) tr("带图发给 AI (${annotations.size})", "Send (${annotations.size})")
                    else tr("发给 AI", "Send"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ThumbTransportBar(
    playheadMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    previewMuted: Boolean,
    annotationMode: Boolean,
    annotationCount: Int,
    canUndo: Boolean,
    canRedo: Boolean,
    compact: Boolean,
    onTogglePlay: () -> Unit,
    onStepFrame: (Int) -> Unit,
    onToggleMute: () -> Unit,
    onToggleAnnotate: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onSplit: () -> Unit,
    onFreeze: () -> Unit,
    onToggleFullscreen: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (compact) 38.dp else 44.dp)
            .background(StudioPalette.Surface)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onTogglePlay, modifier = Modifier.size(34.dp)) {
            Icon(
                imageVector = if (isPlaying) PiIcons.Pause else PiIcons.Play,
                contentDescription = if (isPlaying) tr("暂停", "Pause") else tr("播放", "Play"),
                tint = if (isPlaying) StudioPalette.Accent else StudioPalette.TextPrimary,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = "${formatTimecode(playheadMs)} / ${formatTimecode(durationMs)}",
            color = StudioPalette.TextPrimary,
            fontSize = 11.sp,
            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
        )
        IconButton(onClick = { onStepFrame(-1) }, modifier = Modifier.size(26.dp)) {
            Icon(PiIcons.ChevronLeft, contentDescription = tr("上一帧", "Prev frame"), tint = StudioPalette.TextMuted, modifier = Modifier.size(14.dp))
        }
        IconButton(onClick = { onStepFrame(1) }, modifier = Modifier.size(26.dp)) {
            Icon(PiIcons.ChevronRight, contentDescription = tr("下一帧", "Next frame"), tint = StudioPalette.TextMuted, modifier = Modifier.size(14.dp))
        }
        IconButton(onClick = onToggleMute, modifier = Modifier.size(28.dp)) {
            Icon(
                imageVector = if (previewMuted) PiIcons.VolumeOff else PiIcons.VolumeUp,
                contentDescription = if (previewMuted) tr("取消静音", "Unmute") else tr("静音", "Mute"),
                tint = if (previewMuted) StudioPalette.Danger else StudioPalette.TextSecondary,
                modifier = Modifier.size(15.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        if (!compact) {
            // Compact Visual Canvas Annotation toggle pill
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (annotationMode) StudioPalette.Annotation.copy(alpha = 0.22f) else StudioPalette.SurfaceRaised)
                    .border(
                        0.75.dp,
                        if (annotationMode) StudioPalette.Annotation else StudioPalette.Hairline,
                        RoundedCornerShape(999.dp),
                    )
                    .clickable(onClick = onToggleAnnotate)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    PiIcons.Draw,
                    contentDescription = tr("标注", "Annotate"),
                    tint = if (annotationMode) StudioPalette.Annotation else StudioPalette.TextSecondary,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = if (annotationCount > 0) "${tr("标注", "Pin")} $annotationCount" else tr("标注", "Pin"),
                    color = if (annotationMode) StudioPalette.Annotation else StudioPalette.TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.width(2.dp))
        }
        IconButton(onClick = onUndo, enabled = canUndo, modifier = Modifier.size(28.dp)) {
            Icon(
                PiIcons.Replay,
                contentDescription = tr("撤销", "Undo"),
                tint = if (canUndo) StudioPalette.TextPrimary else StudioPalette.TextOff,
                modifier = Modifier.size(14.dp),
            )
        }
        IconButton(onClick = onRedo, enabled = canRedo, modifier = Modifier.size(28.dp)) {
            Icon(
                PiIcons.Refresh,
                contentDescription = tr("重做", "Redo"),
                tint = if (canRedo) StudioPalette.TextPrimary else StudioPalette.TextOff,
                modifier = Modifier.size(14.dp),
            )
        }
        if (!compact) {
            IconButton(onClick = onSplit, modifier = Modifier.size(28.dp)) {
                Icon(PiIcons.Cut, contentDescription = tr("切分", "Split"), tint = StudioPalette.TextSecondary, modifier = Modifier.size(14.dp))
            }
            IconButton(onClick = onFreeze, modifier = Modifier.size(28.dp)) {
                Icon(PiIcons.Image, contentDescription = tr("定格帧", "Freeze"), tint = StudioPalette.TextSecondary, modifier = Modifier.size(14.dp))
            }
            IconButton(onClick = onToggleFullscreen, modifier = Modifier.size(28.dp)) {
                Icon(PiIcons.Fullscreen, contentDescription = tr("全屏", "Fullscreen"), tint = StudioPalette.TextSecondary, modifier = Modifier.size(14.dp))
            }
        }
    }
    PiHairline()
}

@Composable
private fun BottomToolItem(
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    accentTint: Color = StudioPalette.Accent,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) accentTint.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) accentTint else StudioPalette.TextPrimary,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = label,
            color = if (active) accentTint else StudioPalette.TextSecondary,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

private fun formatTimecode(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    val totalSec = safe / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val cs = (safe % 1000L) / 10L
    return String.format(Locale.US, "%02d:%02d.%02d", mins, secs, cs)
}
