package app.pi.ui.film

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.film.audio.FilmCaptions
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmOp
import app.pi.film.doc.FilmTrack
import app.pi.i18n.tr
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.theme.PiTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Native Jetpack Compose Director Console for collaborative OpenFilm `film.html` editing.
 *
 * Uses the app's native Lucide `PiIcons`, palette, haptics, and typography tokens with
 * zero extra dependencies.
 */
private data class FilmColorPreset(
    val zh: String,
    val en: String,
    val exp: Float,
    val con: Float,
    val sat: Float,
    val temp: Float,
    val fade: Float,
)

private val FILM_COLOR_PRESETS = listOf(
    FilmColorPreset("原片", "Neutral", 0f, 0f, 0f, 0f, 0f),
    FilmColorPreset("青橙电影", "Cine", 0.1f, 20f, 12f, -16f, 14f),
    FilmColorPreset("暖阳胶片", "Warm", 0.18f, 10f, 8f, 24f, 22f),
    FilmColorPreset("冷调夜色", "Cool", -0.15f, 24f, -12f, -28f, 10f),
    FilmColorPreset("黑白银盐", "Mono", 0.05f, 32f, -100f, 0f, 12f),
)

@Composable
internal fun FilmDirectorScreen(
    onCollapseToChat: () -> Unit,
    onQuoteRefToComposer: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by FilmEditorSessionHolder.state.collectAsStateWithLifecycle()
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current

    val surfaceBg = if (isDark) Color(0xFF0D0E10) else palette.pageBg
    val panelBg = if (isDark) Color(0xFF15171B) else palette.cardBg
    val hairline = palette.borderMuted.copy(alpha = if (isDark) 0.28f else 0.45f)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(surfaceBg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // --- Top bar ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = {
                PiTactile.tick(view)
                FilmEditorSessionHolder.collapseToComposer()
                onCollapseToChat()
            }) {
                PiIcon(
                    icon = PiIcons.ArrowBack,
                    size = PiIconSize.Control,
                    tint = palette.text,
                    contentDescription = tr("返回对话", "Back to chat"),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.projectName.ifBlank { tr("影片导演台", "Film Director") },
                    color = palette.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.rev.isNotBlank()) {
                    Text(
                        text = "film.html · #${state.rev.take(7)}",
                        color = palette.muted,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
            if (state.history.isNotEmpty()) {
                IconButton(
                    onClick = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.restoreHistory(state.history.first().id)
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    PiIcon(
                        icon = PiIcons.Replay,
                        size = PiIconSize.Inline,
                        tint = palette.text,
                        contentDescription = tr("撤销", "Undo"),
                    )
                }
            }
            // Collapse directly into the composer top-bar chip (zero lost state!)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accent.copy(alpha = 0.14f))
                    .border(0.75.dp, palette.accent.copy(alpha = 0.30f), RoundedCornerShape(10.dp))
                    .clickable(
                        indication = LocalIndication.current,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {
                        PiTactile.tick(view)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        FilmEditorSessionHolder.collapseToComposer()
                        onCollapseToChat()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PiIcon(
                    icon = PiIcons.Compress,
                    size = PiIconSize.Inline,
                    tint = palette.accent,
                    contentDescription = tr("收起为芯片", "Collapse to chip"),
                )
                Text(
                    text = tr("收起", "Collapse"),
                    color = palette.accent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // --- Screening Canvas (38% weight) ---
        ScreeningCanvas(
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.38f)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            onQuoteRef = {
                PiTactile.confirm(view)
                val refText = state.buildRef().format()
                FilmEditorSessionHolder.collapseToComposer()
                onQuoteRefToComposer(refText)
            },
        )

        // --- Transport & Quick Actions Bar ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(palette.accent)
                    .clickable {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.togglePlayback()
                    },
                contentAlignment = Alignment.Center,
            ) {
                PiIcon(
                    icon = if (state.isPlaying) PiIcons.Pause else PiIcons.Play,
                    size = PiIconSize.Control,
                    tint = Color.White,
                    contentDescription = if (state.isPlaying) tr("暂停", "Pause") else tr("播放", "Play"),
                )
            }
            Text(
                text = "${FilmCaptions.formatTimecode(state.playheadSec)} / ${FilmCaptions.formatTimecode(state.durationSec)}",
                color = palette.text,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallActionIcon(
                    icon = PiIcons.Locate,
                    active = state.annotateMode,
                    label = tr("框选", "Box"),
                    onClick = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.setAnnotateMode(!state.annotateMode)
                    },
                )
                SmallActionIcon(
                    icon = PiIcons.Bookmark,
                    active = false,
                    label = tr("图钉", "Pin"),
                    onClick = {
                        PiTactile.confirm(view)
                        FilmEditorSessionHolder.addMarkerAtPlayhead()
                    },
                )
                SmallActionIcon(
                    icon = PiIcons.Cut,
                    active = false,
                    label = tr("分割", "Split"),
                    onClick = {
                        PiTactile.confirm(view)
                        FilmEditorSessionHolder.splitSelectedAtPlayhead()
                    },
                )
                SmallActionIcon(
                    icon = PiIcons.Refresh,
                    active = state.abLoopEnabled,
                    label = if (state.rangeStartSec != null && state.rangeEndSec != null) tr("AB循环", "A/B") else tr("入点", "In"),
                    onClick = {
                        PiTactile.tick(view)
                        when {
                            state.rangeStartSec == null -> FilmEditorSessionHolder.setRangeInAtPlayhead()
                            state.rangeEndSec == null -> FilmEditorSessionHolder.setRangeOutAtPlayhead()
                            !state.abLoopEnabled -> FilmEditorSessionHolder.toggleAbLoop()
                            else -> FilmEditorSessionHolder.clearRange()
                        }
                    },
                )
            }
        }

        // --- Semantic Timeline Ruler (13% weight) ---
        SemanticTimelineRuler(
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.13f)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )

        // --- Status Banner ---
        val bannerText = state.errorMessage ?: state.statusMessage
        if (!bannerText.isNullOrBlank()) {
            val isErr = state.errorMessage != null
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isErr) Color(0x26EF4444) else palette.accent.copy(alpha = 0.12f))
                    .clickable { FilmEditorSessionHolder.clearStatus() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = bannerText,
                    color = if (isErr) Color(0xFFF87171) else palette.text,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // --- Tab Bar ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(panelBg)
                .border(0.75.dp, hairline, RoundedCornerShape(12.dp))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val tabs: List<Triple<FilmEditorTab, ImageVector, String>> = listOf(
                Triple(FilmEditorTab.CUT, PiIcons.Cut, tr("剪辑", "Cut")),
                Triple(FilmEditorTab.COLOR, PiIcons.Tune, tr("调色", "Color")),
                Triple(FilmEditorTab.CAPTIONS, PiIcons.Captions, tr("字幕", "Subs")),
                Triple(FilmEditorTab.HISTORY, PiIcons.History, tr("版本", "History")),
                Triple(FilmEditorTab.EXPORT, PiIcons.Share, tr("导出", "Export")),
            )
            for ((tab, icon, label) in tabs) {
                val selected = state.activeTab == tab
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) palette.accent.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable {
                            PiTactile.tick(view)
                            FilmEditorSessionHolder.setTab(tab)
                        }
                        .padding(vertical = 7.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PiIcon(
                        icon = icon,
                        size = PiIconSize.Inline,
                        tint = if (selected) palette.accent else palette.muted,
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = label,
                        color = if (selected) palette.accent else palette.muted,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }

        // --- Tab Content (49% weight) ---
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.49f)
                .background(panelBg),
        ) {
            AnimatedContent(
                targetState = state.activeTab,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "FilmTabContent",
            ) { tab ->
                when (tab) {
                    FilmEditorTab.CUT -> CutPanel(state)
                    FilmEditorTab.COLOR -> ColorPanel(state)
                    FilmEditorTab.CAPTIONS -> CaptionsPanel(state)
                    FilmEditorTab.HISTORY -> HistoryPanel(state)
                    FilmEditorTab.EXPORT -> ExportPanel(
                        state = state,
                        onRenderMp4 = { quality -> FilmEditorSessionHolder.startHardwareRender(context, quality) },
                        onExport = { fmt -> FilmEditorSessionHolder.exportNle(fmt) },
                        onMix = { FilmEditorSessionHolder.runQuickMix(context) },
                        onCloseProject = {
                            FilmEditorSessionHolder.closeProject()
                            onClose()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreeningCanvas(
    state: FilmEditorUiState,
    onQuoteRef: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragCurrent by remember { mutableStateOf<Offset?>(null) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF07080A))
            .border(0.75.dp, Color(0x28FFFFFF), RoundedCornerShape(14.dp))
            .pointerInput(state.annotateMode) {
                detectTapGestures {
                    if (!state.annotateMode && state.selectedBox != null) {
                        FilmEditorSessionHolder.setSelectionBox(null)
                    }
                }
            }
            .pointerInput(state.annotateMode) {
                if (state.annotateMode) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            dragStart = pos
                            dragCurrent = pos
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            dragCurrent = change.position
                        },
                        onDragEnd = {
                            val a = dragStart
                            val b = dragCurrent
                            if (a != null && b != null && size.width > 0 && size.height > 0) {
                                val x0 = min(a.x, b.x) / size.width
                                val y0 = min(a.y, b.y) / size.height
                                val x1 = max(a.x, b.x) / size.width
                                val y1 = max(a.y, b.y) / size.height
                                if (x1 - x0 > 0.04f && y1 - y0 > 0.04f) {
                                    FilmEditorSessionHolder.setSelectionBox(
                                        FilmNormalizedBox(
                                            x = x0.coerceIn(0f, 1f),
                                            y = y0.coerceIn(0f, 1f),
                                            w = (x1 - x0).coerceIn(0.04f, 1f),
                                            h = (y1 - y0).coerceIn(0.04f, 1f),
                                        ),
                                    )
                                }
                            }
                            dragStart = null
                            dragCurrent = null
                        },
                        onDragCancel = {
                            dragStart = null
                            dragCurrent = null
                        },
                    )
                }
            },
    ) {
        val bmp = state.scrubPreviewBitmap
        if (bmp != null) {
            val activeGrade = remember(state.selectedClip?.style) {
                FilmColorGrade.fromCssStyle(state.selectedClip?.style)
            }
            val liveColorFilter = remember(activeGrade) {
                if (activeGrade.isIdentity()) null
                else {
                    val exp = Math.pow(2.0, (activeGrade.exposure + activeGrade.brilliance * 0.008f + (activeGrade.shadows + activeGrade.highlights) * 0.003f).toDouble()).toFloat()
                    val c = (1f + activeGrade.contrast / 100f * 0.6f).coerceIn(0.3f, 2.5f)
                    val s = (1f + activeGrade.saturation / 100f).coerceIn(0f, 3f)
                    val tempR = activeGrade.temperature * 0.45f
                    val tempB = -activeGrade.temperature * 0.45f
                    val tintG = -activeGrade.tint * 0.35f
                    val fadeLift = (activeGrade.fade / 100f).coerceIn(0f, 1f) * 48f
                    val t = (1f - c) * 127.5f + fadeLift
                    val sr = (1f - s) * 0.2126f
                    val sg = (1f - s) * 0.7152f
                    val sb = (1f - s) * 0.0722f
                    val ec = exp * c
                    val m = androidx.compose.ui.graphics.ColorMatrix(
                        floatArrayOf(
                            ec * (sr + s), ec * sg, ec * sb, 0f, t + tempR,
                            ec * sr, ec * (sg + s), ec * sb, 0f, t + tintG,
                            ec * sr, ec * sg, ec * (sb + s), 0f, t + tempB,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    )
                    androidx.compose.ui.graphics.ColorFilter.colorMatrix(m)
                }
            }
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                colorFilter = liveColorFilter,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PiIcon(
                    icon = PiIcons.Movie,
                    size = PiIconSize.Hero,
                    tint = Color(0x55FFFFFF),
                    contentDescription = null,
                )
                Text(
                    text = if (state.doc?.allClips().isNullOrEmpty()) {
                        tr("让 Pi 创建镜头，或在下方导入媒体", "Ask Pi to build shots, or import media below")
                    } else {
                        "${state.doc?.stage?.width ?: 1920} × ${state.doc?.stage?.height ?: 1080}"
                    },
                    color = Color(0x88FFFFFF),
                    fontSize = 12.sp,
                )
            }
        }

        val liveBox = if (dragStart != null && dragCurrent != null) {
            dragStart!! to dragCurrent!!
        } else null
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (liveBox != null) {
                val (a, b) = liveBox
                val tl = Offset(min(a.x, b.x), min(a.y, b.y))
                val sz = Size(abs(b.x - a.x), abs(b.y - a.y))
                drawRoundRect(color = palette.accent.copy(alpha = 0.16f), topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f))
                drawRoundRect(color = palette.accent, topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f), style = Stroke(width = 3f))
            } else {
                state.selectedBox?.let { box ->
                    val tl = Offset(box.x * size.width, box.y * size.height)
                    val sz = Size(box.w * size.width, box.h * size.height)
                    drawRoundRect(color = palette.accent.copy(alpha = 0.16f), topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f))
                    drawRoundRect(color = palette.accent, topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f), style = Stroke(width = 3f))
                }
            }
        }

        val activeCue = state.cues.firstOrNull { state.playheadSec in it.startSec..it.endSec }
        if (activeCue != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 44.dp, start = 16.dp, end = 16.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xB8000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = activeCue.text,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (state.annotateMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.accent.copy(alpha = 0.85f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = tr("拖框圈选画面 → 发给 Pi", "Drag to circle region → Send to Pi"),
                    color = Color.White,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xCC111318))
                .border(0.75.dp, palette.accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                .clickable(onClick = onQuoteRef)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            PiIcon(
                icon = PiIcons.Send,
                size = PiIconSize.Inline,
                tint = palette.accent,
                contentDescription = null,
            )
            Text(
                text = if (state.selectedBox != null) tr("引用框选发给 Pi", "Send box to Pi") else tr("引用此时刻给 Pi", "Send moment to Pi"),
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun SemanticTimelineRuler(
    state: FilmEditorUiState,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val tracks = state.doc?.tracks.orEmpty()
    val dur = state.durationSec.coerceAtLeast(1.0)
    val accent = palette.accent

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF101216))
            .border(0.75.dp, Color(0x1FFFFFFF), RoundedCornerShape(10.dp))
            .pointerInput(dur) {
                detectTapGestures { pos ->
                    if (size.width > 0) {
                        FilmEditorSessionHolder.seekTo((pos.x / size.width) * dur, dragging = false)
                    }
                }
            }
            .pointerInput(dur) {
                detectDragGestures(
                    onDragStart = { pos ->
                        if (size.width > 0) FilmEditorSessionHolder.seekTo((pos.x / size.width) * dur, dragging = true)
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        if (size.width > 0) FilmEditorSessionHolder.seekTo((change.position.x / size.width) * dur, dragging = true)
                    },
                    onDragEnd = { FilmEditorSessionHolder.seekTo(state.playheadSec, dragging = false) },
                    onDragCancel = { FilmEditorSessionHolder.seekTo(state.playheadSec, dragging = false) },
                )
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(vertical = 8.dp)) {
            val w = size.width
            val h = size.height
            val trackCount = max(tracks.size, 1)
            val laneH = (h / trackCount).coerceIn(10f, 34f)
            val gap = 4f

            tracks.forEachIndexed { ti, track ->
                val top = ti * laneH
                val laneColor = if (track.locked) Color(0x28F59E0B) else Color(0x14FFFFFF)
                drawRoundRect(
                    color = laneColor,
                    topLeft = Offset(0f, top + 1f),
                    size = Size(w, (laneH - gap).coerceAtLeast(6f)),
                    cornerRadius = CornerRadius(4f, 4f),
                )
                for (clip in track.clips) {
                    val srcDur = ((clip.fragment.endSec ?: (clip.fragment.startSec ?: 0.0) + 3.0) - (clip.fragment.startSec ?: 0.0)).coerceAtLeast(0.1)
                    val filmDur = srcDur / clip.speed.coerceAtLeast(0.1)
                    val x0 = ((clip.atSec / dur) * w).toFloat().coerceIn(0f, w)
                    val x1 = (((clip.atSec + filmDur) / dur) * w).toFloat().coerceIn(x0 + 6f, w)
                    val baseColor = when (clip.kind) {
                        FilmClipKind.VIDEO -> Color(0xFF3B82F6)
                        FilmClipKind.PAGE -> Color(0xFF8B5CF6)
                        FilmClipKind.STILL -> Color(0xFF10B981)
                        FilmClipKind.SOUND -> Color(0xFFF59E0B)
                    }
                    val alpha = if (clip.disabled || track.hidden) 0.25f else if (clip.id == state.selectedClipId) 0.92f else 0.58f
                    val clipW = (x1 - x0).coerceAtLeast(6f)
                    val clipH = (laneH - gap - 2f).coerceAtLeast(4f)
                    drawRoundRect(
                        color = baseColor.copy(alpha = alpha),
                        topLeft = Offset(x0, top + 2f),
                        size = Size(clipW, clipH),
                        cornerRadius = CornerRadius(4f, 4f),
                    )
                    // Draw compact audio waveform peaks when extracted for this clip.
                    val peaks = state.waveforms[clip.id]
                    if (peaks != null && peaks.isNotEmpty() && clipW > 18f) {
                        val barCount = (clipW / 4f).toInt().coerceIn(4, peaks.size)
                        val barStep = clipW / barCount
                        val midY = top + 2f + clipH * 0.5f
                        for (bi in 0 until barCount) {
                            val srcIdx = ((bi.toFloat() / barCount) * peaks.size).toInt().coerceIn(0, peaks.lastIndex)
                            val amp = peaks[srcIdx] * (clipH * 0.42f)
                            val bx = x0 + bi * barStep + barStep * 0.5f
                            drawLine(
                                color = Color.White.copy(alpha = 0.45f),
                                start = Offset(bx, midY - amp),
                                end = Offset(bx, midY + amp),
                                strokeWidth = 1.5f,
                            )
                        }
                    }
                    if (clip.id == state.selectedClipId) {
                        drawRoundRect(
                            color = Color.White,
                            topLeft = Offset(x0, top + 2f),
                            size = Size(clipW, clipH),
                            cornerRadius = CornerRadius(4f, 4f),
                            style = Stroke(width = 2f),
                        )
                    }
                }
            }

            // A/B loop range highlight band.
            val rStart = state.rangeStartSec
            val rEnd = state.rangeEndSec
            if (rStart != null && rEnd != null && rEnd > rStart) {
                val rx0 = ((rStart / dur) * w).toFloat().coerceIn(0f, w)
                val rx1 = ((rEnd / dur) * w).toFloat().coerceIn(rx0 + 2f, w)
                drawRect(
                    color = accent.copy(alpha = if (state.abLoopEnabled) 0.22f else 0.12f),
                    topLeft = Offset(rx0, 0f),
                    size = Size(rx1 - rx0, h),
                )
                drawLine(color = accent, start = Offset(rx0, 0f), end = Offset(rx0, h), strokeWidth = 2f)
                drawLine(color = accent, start = Offset(rx1, 0f), end = Offset(rx1, h), strokeWidth = 2f)
            }

            for (m in state.markers) {
                val mx = ((m.t / dur) * w).toFloat().coerceIn(2f, w - 2f)
                drawCircle(color = Color(0xFFF59E0B), radius = 5f, center = Offset(mx, 4f))
                drawLine(color = Color(0x88F59E0B), start = Offset(mx, 4f), end = Offset(mx, h), strokeWidth = 1.5f)
            }

            val px = ((state.playheadSec / dur) * w).toFloat().coerceIn(0f, w)
            drawLine(color = accent, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 2.5f)
            drawCircle(color = accent, radius = 5.5f, center = Offset(px, 0f))
        }
    }
}

@Composable
private fun CutPanel(state: FilmEditorUiState) {
    val palette = PiTheme.palette
    val tracks = state.doc?.tracks.orEmpty()
    val view = LocalView.current
    val context = LocalContext.current
    val mediaPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            FilmEditorSessionHolder.importMediaUris(context, uris)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = tr("${tracks.size} 条轨道", "${tracks.size} tracks"),
                color = palette.muted,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.accent.copy(alpha = 0.14f))
                    .clickable {
                        PiTactile.tick(view)
                        mediaPicker.launch("*/*")
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PiIcon(PiIcons.Add, size = PiIconSize.Inline, tint = palette.accent, contentDescription = null)
                Text(tr("导入媒体", "Import"), color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (tracks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = tr("暂无轨道，点击「导入媒体」或让 Pi 创建镜头", "No tracks yet — tap Import or ask Pi to build shots"),
                    color = palette.muted,
                    fontSize = 12.5.sp,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tracks, key = { "track_${it.index}" }) { track ->
                TrackCard(
                    track = track,
                    selectedClipId = state.selectedClipId,
                    onToggleLock = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.applyUserOp(
                            FilmOp.SetTrackFlags(track.index, locked = !track.locked),
                            if (track.locked) "Unlock track" else "Lock track",
                        )
                    },
                    onToggleMute = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.applyUserOp(
                            FilmOp.SetTrackFlags(track.index, muted = !track.muted),
                            if (track.muted) "Unmute track" else "Mute track",
                        )
                    },
                    onToggleHidden = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.applyUserOp(
                            FilmOp.SetTrackFlags(track.index, hidden = !track.hidden),
                            if (track.hidden) "Show track" else "Hide track",
                        )
                    },
                    onSelectClip = { clip ->
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.selectClip(clip.id, track.index)
                        FilmEditorSessionHolder.seekTo(clip.atSec, dragging = false)
                    },
                    onToggleClipDisabled = { clip ->
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.applyUserOp(
                            FilmOp.UpdateClipAttrs(clip.id, disabled = !clip.disabled),
                            if (clip.disabled) "Enable clip" else "Disable clip",
                        )
                    },
                    onSetSpeed = { clip, spd ->
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.applyUserOp(
                            FilmOp.UpdateClipAttrs(clip.id, speed = spd),
                            "Speed ${spd}x",
                        )
                    },
                    onRemoveClip = { clip ->
                        PiTactile.confirm(view)
                        FilmEditorSessionHolder.applyUserOp(FilmOp.RemoveClip(clip.id), "Delete clip")
                    },
                )
            }
        }
    }
}

@Composable
private fun TrackCard(
    track: FilmTrack,
    selectedClipId: String?,
    onToggleLock: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleHidden: () -> Unit,
    onSelectClip: (FilmClip) -> Unit,
    onToggleClipDisabled: (FilmClip) -> Unit,
    onSetSpeed: (FilmClip, Double) -> Unit,
    onRemoveClip: (FilmClip) -> Unit,
) {
    val palette = PiTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.text.copy(alpha = 0.04f))
            .border(0.75.dp, if (track.locked) Color(0x66F59E0B) else palette.borderMuted.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = track.id ?: tr("轨道 ${track.index + 1}", "Track ${track.index + 1}"),
                color = palette.text,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (track.locked) {
                Text(
                    text = tr("已锁定（AI 禁改）", "Locked"),
                    color = Color(0xFFF59E0B),
                    fontSize = 10.sp,
                )
            }
            Spacer(Modifier.weight(1f))
            MiniIconToggle(if (track.locked) PiIcons.Verified else PiIcons.Key, track.locked, Color(0xFFF59E0B), onToggleLock)
            MiniIconToggle(if (track.muted) PiIcons.VolumeOff else PiIcons.VolumeUp, track.muted, palette.accent, onToggleMute)
            MiniIconToggle(if (track.hidden) PiIcons.VisibilityOff else PiIcons.Visibility, track.hidden, palette.muted, onToggleHidden)
        }
        for (clip in track.clips) {
            val selected = clip.id == selectedClipId
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) palette.accent.copy(alpha = 0.14f) else palette.text.copy(alpha = 0.03f))
                    .border(0.75.dp, if (selected) palette.accent.copy(alpha = 0.45f) else Color.Transparent, RoundedCornerShape(8.dp))
                    .clickable { onSelectClip(clip) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = clip.id,
                        color = if (clip.disabled) palette.muted else palette.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "@${FilmCaptions.formatTimecode(clip.atSec)} · ${clip.speed}x",
                        color = palette.muted,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (selected) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (spd in listOf(0.5, 1.0, 1.5, 2.0)) {
                            SpeedChip(label = "${spd}x", active = abs(clip.speed - spd) < 0.05) { onSetSpeed(clip, spd) }
                        }
                        SpeedChip(label = if (clip.disabled) tr("启用", "Enable") else tr("禁用", "Disable"), active = clip.disabled) {
                            onToggleClipDisabled(clip)
                        }
                        PiIcon(
                            icon = PiIcons.Delete,
                            size = PiIconSize.Inline,
                            tint = Color(0xFFEF4444),
                            contentDescription = tr("删除", "Delete"),
                            modifier = Modifier.clickable { onRemoveClip(clip) },
                        )
                    }
                    if (clip.kind == FilmClipKind.VIDEO || clip.kind == FilmClipKind.SOUND) {
                        val audioOv = clip.overrides.firstOrNull { it.isClipLevel }?.audio
                        val enhanceOn = (audioOv?.enhance ?: 0.0) > 0.1
                        val denoiseOn = (audioOv?.denoise ?: 0.0) > 0.1
                        val dereverbOn = (audioOv?.dereverb ?: 0.0) > 0.1
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SpeedChip(tr("人声增强", "Voice"), enhanceOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(enhance = if (enhanceOn) 0.0 else 0.7)
                            }
                            SpeedChip(tr("降噪", "Denoise"), denoiseOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(denoise = if (denoiseOn) 0.0 else 0.6)
                            }
                            SpeedChip(tr("去混响", "Dereverb"), dereverbOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(dereverb = if (dereverbOn) 0.0 else 0.5)
                            }
                            for ((id, zh, en) in listOf(
                                Triple("phone", "电话", "Phone"),
                                Triple("radio", "电台", "Radio"),
                                Triple("hall", "大厅", "Hall"),
                                Triple("room", "房间", "Room"),
                            )) {
                                val active = audioOv?.place == id
                                SpeedChip(tr(zh, en), active) {
                                    if (active) FilmEditorSessionHolder.updateSelectedAudioDsp(clearPlace = true)
                                    else FilmEditorSessionHolder.updateSelectedAudioDsp(place = id, wet = 0.65)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorPanel(state: FilmEditorUiState) {
    val palette = PiTheme.palette
    val clip = state.selectedClip
    if (clip == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(tr("请先在剪辑中选中一个片段", "Select a clip in Cut tab first"), color = palette.muted, fontSize = 12.5.sp)
        }
        return
    }
    val initial = remember(clip.id, clip.style) { FilmColorGrade.fromCssStyle(clip.style) }
    var exposure by remember(clip.id, clip.style) { mutableFloatStateOf(initial.exposure) }
    var contrast by remember(clip.id, clip.style) { mutableFloatStateOf(initial.contrast) }
    var highlights by remember(clip.id, clip.style) { mutableFloatStateOf(initial.highlights) }
    var shadows by remember(clip.id, clip.style) { mutableFloatStateOf(initial.shadows) }
    var whites by remember(clip.id, clip.style) { mutableFloatStateOf(initial.whites) }
    var blacks by remember(clip.id, clip.style) { mutableFloatStateOf(initial.blacks) }
    var brilliance by remember(clip.id, clip.style) { mutableFloatStateOf(initial.brilliance) }
    var saturation by remember(clip.id, clip.style) { mutableFloatStateOf(initial.saturation) }
    var vibrance by remember(clip.id, clip.style) { mutableFloatStateOf(initial.vibrance) }
    var temperature by remember(clip.id, clip.style) { mutableFloatStateOf(initial.temperature) }
    var tint by remember(clip.id, clip.style) { mutableFloatStateOf(initial.tint) }
    var fade by remember(clip.id, clip.style) { mutableFloatStateOf(initial.fade) }

    fun commit() {
        FilmEditorSessionHolder.applyColorGradeToSelected(
            FilmColorGrade(
                exposure = exposure,
                contrast = contrast,
                highlights = highlights,
                shadows = shadows,
                whites = whites,
                blacks = blacks,
                brilliance = brilliance,
                saturation = saturation,
                vibrance = vibrance,
                temperature = temperature,
                tint = tint,
                fade = fade,
                lutPath = initial.lutPath,
                lutStrength = initial.lutStrength,
            ),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.scopeData?.let { scope ->
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0B0D10))
                        .border(0.75.dp, Color(0x22FFFFFF), RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // RGB Histogram
                    Canvas(modifier = Modifier.weight(1f).fillMaxSize()) {
                        val bins = scope.histR.size
                        val stepX = size.width / bins
                        val maxH = scope.maxHist.toFloat().coerceAtLeast(1f)
                        for (i in 0 until bins) {
                            val x = i * stepX + stepX * 0.5f
                            val rH = (scope.histR[i] / maxH) * size.height
                            val gH = (scope.histG[i] / maxH) * size.height
                            val bH = (scope.histB[i] / maxH) * size.height
                            drawLine(Color(0x99EF4444), Offset(x, size.height), Offset(x, size.height - rH), stepX)
                            drawLine(Color(0x8822C55E), Offset(x, size.height), Offset(x, size.height - gH), stepX)
                            drawLine(Color(0x883B82F6), Offset(x, size.height), Offset(x, size.height - bH), stepX)
                        }
                    }
                    // Luma Waveform
                    Canvas(modifier = Modifier.weight(1f).fillMaxSize()) {
                        val cw = size.width / scope.waveformCols
                        val ch = size.height / scope.waveformRows
                        val maxW = scope.maxWave.toFloat().coerceAtLeast(1f)
                        for (r in 0 until scope.waveformRows) {
                            for (c in 0 until scope.waveformCols) {
                                val v = scope.waveform[r * scope.waveformCols + c] / maxW
                                if (v > 0.04f) {
                                    drawRect(
                                        color = Color.White.copy(alpha = (0.18f + v * 0.78f).coerceAtMost(0.95f)),
                                        topLeft = Offset(c * cw, r * ch),
                                        size = Size(cw.coerceAtLeast(1f), ch.coerceAtLeast(1f)),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("ACEScct 调色 · ${clip.id}", "ACEScct Color · ${clip.id}"), color = palette.text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(
                    text = tr("重置", "Reset"),
                    color = palette.accent,
                    fontSize = 11.5.sp,
                    modifier = Modifier.clickable {
                        exposure = 0f; contrast = 0f; highlights = 0f; shadows = 0f; whites = 0f; blacks = 0f
                        brilliance = 0f; saturation = 0f; vibrance = 0f; temperature = 0f; tint = 0f; fade = 0f
                        commit()
                    },
                )
            }
        }
        item {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (p in FILM_COLOR_PRESETS) {
                    val active = abs(exposure - p.exp) < 0.05f && abs(contrast - p.con) < 1f && abs(saturation - p.sat) < 1f && abs(temperature - p.temp) < 1f
                    SpeedChip(label = tr(p.zh, p.en), active = active) {
                        exposure = p.exp; contrast = p.con; saturation = p.sat; temperature = p.temp; fade = p.fade
                        commit()
                    }
                }
            }
        }
        item { GradeSlider(tr("曝光", "Exposure"), exposure, -2f..2f, { exposure = it }, { commit() }) }
        item { GradeSlider(tr("对比度", "Contrast"), contrast, -100f..100f, { contrast = it }, { commit() }) }
        item { GradeSlider(tr("高光", "Highlights"), highlights, -100f..100f, { highlights = it }, { commit() }) }
        item { GradeSlider(tr("阴影", "Shadows"), shadows, -100f..100f, { shadows = it }, { commit() }) }
        item { GradeSlider(tr("白色色阶", "Whites"), whites, -100f..100f, { whites = it }, { commit() }) }
        item { GradeSlider(tr("黑色色阶", "Blacks"), blacks, -100f..100f, { blacks = it }, { commit() }) }
        item { GradeSlider(tr("中间调", "Brilliance"), brilliance, -100f..100f, { brilliance = it }, { commit() }) }
        item { GradeSlider(tr("饱和度", "Saturation"), saturation, -100f..100f, { saturation = it }, { commit() }) }
        item { GradeSlider(tr("自然饱和度", "Vibrance"), vibrance, -100f..100f, { vibrance = it }, { commit() }) }
        item { GradeSlider(tr("色温", "Temperature"), temperature, -100f..100f, { temperature = it }, { commit() }) }
        item { GradeSlider(tr("色调", "Tint"), tint, -100f..100f, { tint = it }, { commit() }) }
        item { GradeSlider(tr("胶片褪色", "Fade"), fade, 0f..100f, { fade = it }, { commit() }) }
    }
}

@Composable
private fun GradeSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
) {
    val palette = PiTheme.palette
    Column {
        Row {
            Text(label, color = palette.text, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
            Text("%.2f".format(value), color = palette.muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            colors = SliderDefaults.colors(thumbColor = palette.accent, activeTrackColor = palette.accent),
        )
    }
}

@Composable
private fun CaptionsPanel(state: FilmEditorUiState) {
    val palette = PiTheme.palette
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var draftText by remember { mutableStateOf("") }

    if (state.cues.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(tr("暂无 WebVTT 字幕轨", "No WebVTT caption cues yet"), color = palette.muted, fontSize = 12.5.sp)
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(state.cues.size) { index ->
            val cue = state.cues[index]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.text.copy(alpha = 0.04f))
                    .clickable { FilmEditorSessionHolder.seekTo(cue.startSec, dragging = false) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = FilmCaptions.formatTimecode(cue.startSec),
                    color = palette.accent,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = cue.text,
                    color = palette.text,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        editingIndex = index
                        draftText = cue.text
                    },
                    modifier = Modifier.size(26.dp),
                ) {
                    PiIcon(PiIcons.Edit, size = PiIconSize.Inline, tint = palette.muted, contentDescription = tr("编辑字幕", "Edit cue"))
                }
            }
        }
    }

    val editIdx = editingIndex
    if (editIdx != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editingIndex = null },
            title = { Text(tr("编辑字幕", "Edit Caption"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        FilmEditorSessionHolder.updateCueText(editIdx, draftText.trim())
                        editingIndex = null
                    },
                ) { Text(tr("保存", "Save")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { editingIndex = null }) {
                    Text(tr("取消", "Cancel"))
                }
            },
        )
    }
}

@Composable
private fun HistoryPanel(state: FilmEditorUiState) {
    val palette = PiTheme.palette
    if (state.history.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(tr("尚无版本快照", "No snapshots yet"), color = palette.muted, fontSize = 12.5.sp)
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(state.history, key = { it.id }) { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(palette.text.copy(alpha = 0.04f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(entry.label, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${entry.actor} · #${entry.rev.take(7)}${if (entry.summary.isNotBlank()) " · ${entry.summary}" else ""}", color = palette.muted, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { FilmEditorSessionHolder.restoreHistory(entry.id) }, modifier = Modifier.size(32.dp)) {
                    PiIcon(PiIcons.Refresh, size = PiIconSize.Inline, tint = palette.accent, contentDescription = tr("恢复", "Restore"))
                }
            }
        }
    }
}

@Composable
private fun ExportPanel(
    state: FilmEditorUiState,
    onRenderMp4: (String) -> Unit,
    onExport: (String) -> Unit,
    onMix: () -> Unit,
    onCloseProject: () -> Unit,
) {
    val palette = PiTheme.palette
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.text.copy(alpha = 0.04f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${state.executionTierLabel} · ${state.requiredWebViewLayers} WebView",
                    color = palette.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = if (state.planWarnings.isEmpty()) tr("硬件合成就绪", "HW compositor ready") else tr("${state.planWarnings.size} 条提示", "${state.planWarnings.size} warnings"),
                    color = if (state.planWarnings.isEmpty()) palette.muted else Color(0xFFF59E0B),
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            Button(
                onClick = { onRenderMp4("balanced") },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(tr("硬件渲染导出 MP4", "Render Hardware MP4"), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExportChip(tr("剪映草稿", "Jianying"), Modifier.weight(1f)) { onExport("jianying") }
                ExportChip("FCPXML", Modifier.weight(1f)) { onExport("fcpxml") }
                ExportChip("OTIO", Modifier.weight(1f)) { onExport("otio") }
                ExportChip("SRT", Modifier.weight(1f)) { onExport("srt") }
            }
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.text.copy(alpha = 0.05f))
                    .clickable(onClick = onMix)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiIcon(PiIcons.Timeline, size = PiIconSize.Inline, tint = palette.accent, contentDescription = null)
                Text(tr("一键全片混音（-16 LUFS + 人声闪避）", "Auto-mix (-16 LUFS + Ducking)"), color = palette.text, fontSize = 12.sp)
            }
        }
        if (state.lastExportPaths.isNotEmpty()) {
            item {
                Text(
                    text = state.lastExportPaths.joinToString("\n"),
                    color = palette.muted,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        item {
            Text(
                text = tr("关闭当前影片工程", "Close Film Project"),
                color = Color(0xFFEF4444),
                fontSize = 12.sp,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable(onClick = onCloseProject),
            )
        }
    }
}

@Composable
private fun SmallActionIcon(
    icon: ImageVector,
    active: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) palette.accent.copy(alpha = 0.18f) else palette.text.copy(alpha = 0.06f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        PiIcon(icon = icon, size = PiIconSize.Inline, tint = if (active) palette.accent else palette.text, contentDescription = label)
        Text(label, color = if (active) palette.accent else palette.text, fontSize = 10.5.sp)
    }
}

@Composable
private fun MiniIconToggle(
    icon: ImageVector,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    PiIcon(
        icon = icon,
        size = PiIconSize.Inline,
        tint = if (active) activeColor else palette.muted.copy(alpha = 0.7f),
        contentDescription = null,
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun SpeedChip(label: String, active: Boolean, onClick: () -> Unit) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) palette.accent.copy(alpha = 0.22f) else palette.text.copy(alpha = 0.07f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(label, color = if (active) palette.accent else palette.text, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ExportChip(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = PiTheme.palette
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(palette.text.copy(alpha = 0.06f))
            .border(0.75.dp, palette.borderMuted.copy(alpha = 0.35f), RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = palette.text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
