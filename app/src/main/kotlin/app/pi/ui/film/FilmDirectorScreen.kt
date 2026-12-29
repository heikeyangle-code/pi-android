package app.pi.ui.film

import android.annotation.SuppressLint
import android.graphics.ColorMatrixColorFilter as AndroidColorMatrixColorFilter
import android.graphics.RenderEffect
import android.net.Uri
import android.os.Build
import android.view.TextureView
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import app.pi.film.audio.FilmCaptions
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmOp
import app.pi.film.doc.FilmTrack
import app.pi.film.render.FilmOverridesRuntime
import app.pi.i18n.tr
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Unified pro mobile studio palette (calm dark chrome, zero glaring white+black clash).
private object StudioColors {
    val Bg = Color(0xFF0A0B0E)
    val Dock = Color(0xFF12141A)
    val Card = Color(0xFF191C24)
    val CardElevated = Color(0xFF222630)
    val Hairline = Color(0x1EFFFFFF)
    val HairlineStrong = Color(0x36FFFFFF)
    val Text = Color(0xFFF3F4F6)
    val Muted = Color(0xFF8E95A5)
    val Accent = Color(0xFFE5E7EB) // Crisp monochrome white-silver for transport & active tabs
    val Highlight = Color(0xFF60A5FA) // Calm studio blue for selection/focus
    val Warn = Color(0xFFF59E0B)
    val Danger = Color(0xFFEF4444)
    val VideoTrack = Color(0xFF3B6FD4)
    val PageTrack = Color(0xFF7C5CD6)
    val StillTrack = Color(0xFF1D9A72)
    val SoundTrack = Color(0xFFD18A2A)
}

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

private fun buildColorMatrixValues(grade: FilmColorGrade): FloatArray {
    val exp = Math.pow(
        2.0,
        (grade.exposure + grade.brilliance * 0.008f + (grade.shadows + grade.highlights) * 0.003f).toDouble(),
    ).toFloat()
    val c = (1f + grade.contrast / 100f * 0.6f).coerceIn(0.3f, 2.5f)
    val s = (1f + grade.saturation / 100f).coerceIn(0f, 3f)
    val tempR = grade.temperature * 0.45f
    val tempB = -grade.temperature * 0.45f
    val tintG = -grade.tint * 0.35f
    val fadeLift = (grade.fade / 100f).coerceIn(0f, 1f) * 48f
    val t = (1f - c) * 127.5f + fadeLift
    val sr = (1f - s) * 0.2126f
    val sg = (1f - s) * 0.7152f
    val sb = (1f - s) * 0.0722f
    val ec = exp * c
    return floatArrayOf(
        ec * (sr + s), ec * sg, ec * sb, 0f, t + tempR,
        ec * sr, ec * (sg + s), ec * sb, 0f, t + tintG,
        ec * sr, ec * sg, ec * (sb + s), 0f, t + tempB,
        0f, 0f, 0f, 1f, 0f,
    )
}

/**
 * Native Jetpack Compose Director Console for OpenFilm `film.html` Protocol 0.1 projects.
 *
 * Uses a real Media3 `ExoPlayer` + `TextureView` hardware video/audio clock, a live transparent
 * `WebView` overlay for `<iframe>` HTML layers, real filmstrip thumbnails & audio waveforms on
 * the timeline, and instant GPU color preview (`RenderEffect` on API 31+).
 */
@Composable
internal fun FilmDirectorScreen(
    onCollapseToChat: () -> Unit,
    onQuoteRefToComposer: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by FilmEditorSessionHolder.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(StudioColors.Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // --- Compact Top Header ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = {
                    PiTactile.tick(view)
                    FilmEditorSessionHolder.collapseToComposer()
                    onCollapseToChat()
                },
                modifier = Modifier.size(36.dp),
            ) {
                PiIcon(
                    icon = PiIcons.ArrowBack,
                    size = PiIconSize.Control,
                    tint = StudioColors.Text,
                    contentDescription = tr("返回对话", "Back to chat"),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.projectName.ifBlank { tr("影片导演台", "Film Director") },
                    color = StudioColors.Text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaText = buildString {
                    append(state.doc?.let { "${it.stage.width}×${it.stage.height}" } ?: "film.html")
                    if (state.rev.isNotBlank()) append(" · #${state.rev.take(7)}")
                }
                Text(
                    text = metaText,
                    color = StudioColors.Muted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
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
                        tint = StudioColors.Text.copy(alpha = 0.85f),
                        contentDescription = tr("撤销", "Undo"),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(StudioColors.CardElevated)
                    .border(0.75.dp, StudioColors.HairlineStrong, RoundedCornerShape(10.dp))
                    .clickable(
                        indication = LocalIndication.current,
                        interactionSource = remember { MutableInteractionSource() },
                    ) {
                        PiTactile.tick(view)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        FilmEditorSessionHolder.collapseToComposer()
                        onCollapseToChat()
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PiIcon(
                    icon = PiIcons.Compress,
                    size = PiIconSize.Inline,
                    tint = StudioColors.Text,
                    contentDescription = tr("收起为芯片", "Collapse to chip"),
                )
                Text(
                    text = tr("收起", "Collapse"),
                    color = StudioColors.Text,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // --- Live Hardware Preview Stage (Real ExoPlayer + HTML Overlay + Captions) ---
        ScreeningCanvas(
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.42f)
                .padding(horizontal = 10.dp, vertical = 4.dp),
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
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(StudioColors.Accent)
                    .clickable {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.togglePlayback()
                    },
                contentAlignment = Alignment.Center,
            ) {
                PiIcon(
                    icon = if (state.isPlaying) PiIcons.Pause else PiIcons.Play,
                    size = PiIconSize.Control,
                    tint = Color(0xFF0A0B0E),
                    contentDescription = if (state.isPlaying) tr("暂停", "Pause") else tr("播放", "Play"),
                )
            }
            Column {
                Text(
                    text = FilmCaptions.formatTimecode(state.playheadSec),
                    color = StudioColors.Text,
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "/ ${FilmCaptions.formatTimecode(state.durationSec)}",
                    color = StudioColors.Muted,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActionPill(
                    icon = PiIcons.Locate,
                    active = state.annotateMode,
                    label = tr("框选", "Box"),
                ) {
                    PiTactile.tick(view)
                    FilmEditorSessionHolder.setAnnotateMode(!state.annotateMode)
                }
                ActionPill(
                    icon = PiIcons.Bookmark,
                    active = false,
                    label = tr("图钉", "Pin"),
                ) {
                    PiTactile.confirm(view)
                    FilmEditorSessionHolder.addMarkerAtPlayhead()
                }
                ActionPill(
                    icon = PiIcons.Cut,
                    active = false,
                    label = tr("分割", "Split"),
                ) {
                    PiTactile.confirm(view)
                    FilmEditorSessionHolder.splitSelectedAtPlayhead()
                }
                ActionPill(
                    icon = PiIcons.Refresh,
                    active = state.abLoopEnabled,
                    label = if (state.rangeStartSec != null && state.rangeEndSec != null) tr("AB", "A/B") else tr("入点", "In"),
                ) {
                    PiTactile.tick(view)
                    when {
                        state.rangeStartSec == null -> FilmEditorSessionHolder.setRangeInAtPlayhead()
                        state.rangeEndSec == null -> FilmEditorSessionHolder.setRangeOutAtPlayhead()
                        !state.abLoopEnabled -> FilmEditorSessionHolder.toggleAbLoop()
                        else -> FilmEditorSessionHolder.clearRange()
                    }
                }
            }
        }

        // --- Compact Real Filmstrip & Waveform Timeline ---
        val trackCount = max(state.doc?.tracks?.size ?: 1, 1)
        val timelineHeight = (trackCount * 38 + 26).coerceIn(72, 148).dp
        SemanticTimelineRuler(
            state = state,
            modifier = Modifier
                .fillMaxWidth()
                .height(timelineHeight)
                .padding(horizontal = 10.dp),
        )

        // --- Status / Error Banner ---
        val bannerText = state.errorMessage ?: state.statusMessage
        if (!bannerText.isNullOrBlank()) {
            val isErr = state.errorMessage != null
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isErr) Color(0x2EEF4444) else StudioColors.CardElevated)
                    .border(0.5.dp, if (isErr) StudioColors.Danger.copy(alpha = 0.5f) else StudioColors.Hairline, RoundedCornerShape(8.dp))
                    .clickable { FilmEditorSessionHolder.clearStatus() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = bannerText,
                    color = if (isErr) Color(0xFFFCA5A5) else StudioColors.Text,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        // --- Dock Sheet: Segmented Tabs + Contextual Editor ---
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.58f)
                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                .background(StudioColors.Dock)
                .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(StudioColors.Bg)
                    .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(11.dp))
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
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) StudioColors.CardElevated else Color.Transparent)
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
                            tint = if (selected) StudioColors.Text else StudioColors.Muted,
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = label,
                            color = if (selected) StudioColors.Text else StudioColors.Muted,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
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
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(UnstableApi::class)
@Composable
private fun ScreeningCanvas(
    state: FilmEditorUiState,
    onQuoteRef: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val currentState by rememberUpdatedState(state)
    val activeVideo = remember(state.doc, state.playheadSec, state.mediaDurationsSec) {
        state.activeVideoClipAt(state.playheadSec)
    }
    val activePage = remember(state.doc, state.playheadSec, state.mediaDurationsSec) {
        state.activePageClipAt(state.playheadSec)
    }
    val videoFile = remember(activeVideo?.src, state.projectDir) {
        val dir = state.projectDir
        val src = activeVideo?.src
        if (dir != null && src != null) {
            (if (src.startsWith("/")) File(src) else File(dir, src)).takeIf { it.isFile }
        } else null
    }
    val videoGrade = if (state.liveGradeOverride != null && state.selectedClipId == activeVideo?.id) {
        state.liveGradeOverride
    } else {
        remember(activeVideo?.style) { FilmColorGrade.fromCssStyle(activeVideo?.style) }
    }
    val pageGrade = if (state.liveGradeOverride != null && state.selectedClipId == activePage?.id) {
        state.liveGradeOverride
    } else {
        remember(activePage?.style) { FilmColorGrade.fromCssStyle(activePage?.style) }
    }
    val videoColorMatrix = remember(videoGrade) {
        if (videoGrade.isIdentity()) null else buildColorMatrixValues(videoGrade)
    }
    val pageColorMatrix = remember(pageGrade) {
        if (pageGrade.isIdentity()) null else buildColorMatrixValues(pageGrade)
    }
    val liveColorFilter = remember(videoColorMatrix) {
        videoColorMatrix?.let { ColorFilter.colorMatrix(ColorMatrix(it)) }
    }

    // Real Media3 hardware ExoPlayer for smooth 60fps video + audio playback.
    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context.applicationContext).build().apply {
            repeatMode = ExoPlayer.REPEAT_MODE_OFF
        }
    }
    var videoAspectRatio by remember { mutableFloatStateOf(0f) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    DisposableEffect(exoPlayer) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val par = videoSize.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
                    videoAspectRatio = (videoSize.width.toFloat() * par) / videoSize.height.toFloat()
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.clearVideoTextureView(textureViewRef)
            exoPlayer.release()
        }
    }

    // Load active <video> clip into ExoPlayer when file changes.
    var loadedPath by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(videoFile?.absolutePath, activeVideo?.id) {
        val path = videoFile?.absolutePath
        if (path == null) {
            exoPlayer.pause()
            loadedPath = null
            return@LaunchedEffect
        }
        if (loadedPath != path) {
            loadedPath = path
            exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(videoFile)))
            exoPlayer.prepare()
        }
        val clip = activeVideo ?: return@LaunchedEffect
        val srcSec = (clip.fragment.startSec ?: 0.0) + (currentState.playheadSec - clip.atSec).coerceAtLeast(0.0) * clip.speed
        exoPlayer.seekTo((srcSec * 1000.0).toLong().coerceAtLeast(0L))
    }

    // Sync mute/volume/speed with active clip & track flags.
    val activeVideoTrackMuted = remember(state.doc, activeVideo?.id) {
        val id = activeVideo?.id ?: return@remember false
        state.doc?.findClip(id)?.first?.muted == true
    }
    LaunchedEffect(activeVideo?.speed, activeVideo?.effectiveVolume, activeVideoTrackMuted) {
        val clip = activeVideo ?: return@LaunchedEffect
        exoPlayer.playbackParameters = PlaybackParameters(clip.speed.toFloat().coerceIn(0.25f, 4f))
        exoPlayer.volume = if (activeVideoTrackMuted) 0f else clip.effectiveVolume.toFloat().coerceIn(0f, 1f)
    }

    // Real 60fps clock loop driven directly by ExoPlayer.currentPosition (or fallback clock on pure HTML/still).
    LaunchedEffect(state.isPlaying, videoFile?.absolutePath) {
        if (!state.isPlaying) {
            exoPlayer.pause()
            return@LaunchedEffect
        }
        if (videoFile != null) {
            val clip = currentState.activeVideoClipAt(currentState.playheadSec)
            if (clip != null) {
                val srcMs = (((clip.fragment.startSec ?: 0.0) + (currentState.playheadSec - clip.atSec).coerceAtLeast(0.0) * clip.speed) * 1000.0).toLong()
                exoPlayer.seekTo(srcMs.coerceAtLeast(0L))
            }
            exoPlayer.setSeekParameters(SeekParameters.DEFAULT)
            exoPlayer.play()
        }
        var lastTickMs = System.currentTimeMillis()
        while (currentState.isPlaying) {
            delay(33L)
            val nowMs = System.currentTimeMillis()
            val dtSec = (nowMs - lastTickMs) / 1000.0
            lastTickMs = nowMs
            val st = currentState
            val vc = st.activeVideoClipAt(st.playheadSec)
            if (vc != null && loadedPath != null) {
                val srcSec = exoPlayer.currentPosition / 1000.0
                val filmSec = vc.atSec + (srcSec - (vc.fragment.startSec ?: 0.0)) / vc.speed.coerceAtLeast(0.1)
                val rStart = st.rangeStartSec
                val rEnd = st.rangeEndSec
                if (st.abLoopEnabled && rStart != null && rEnd != null && rEnd > rStart && filmSec >= rEnd - 0.04) {
                    val restartSrcMs = (((vc.fragment.startSec ?: 0.0) + (rStart - vc.atSec).coerceAtLeast(0.0) * vc.speed) * 1000.0).toLong()
                    exoPlayer.seekTo(restartSrcMs.coerceAtLeast(0L))
                    FilmEditorSessionHolder.setPlayheadFromPlayer(rStart)
                } else {
                    FilmEditorSessionHolder.setPlayheadFromPlayer(filmSec)
                }
            } else {
                FilmEditorSessionHolder.setPlayheadFromPlayer(st.playheadSec + dtSec)
            }
        }
        exoPlayer.pause()
    }

    // Seek ExoPlayer whenever user scrubs while paused.
    LaunchedEffect(state.playheadSec, state.isScrubbing, state.isPlaying, loadedPath) {
        if (state.isPlaying || loadedPath == null) return@LaunchedEffect
        val clip = activeVideo ?: return@LaunchedEffect
        val targetMs = (((clip.fragment.startSec ?: 0.0) + (state.playheadSec - clip.atSec).coerceAtLeast(0.0) * clip.speed) * 1000.0).toLong().coerceAtLeast(0L)
        exoPlayer.setSeekParameters(if (state.isScrubbing) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        exoPlayer.seekTo(targetMs)
    }

    // Apply live GPU color filter directly onto TextureView on Android 12+ (API 31+).
    LaunchedEffect(videoColorMatrix, textureViewRef) {
        val tv = textureViewRef ?: return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            tv.setRenderEffect(
                videoColorMatrix?.let {
                    RenderEffect.createColorFilterEffect(AndroidColorMatrixColorFilter(it))
                },
            )
        }
    }

    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragCurrent by remember { mutableStateOf<Offset?>(null) }

    // Lazy transparent WebView for live HTML <iframe> overlay preview.
    val pageHtmlFile = remember(activePage?.src, state.projectDir) {
        val dir = state.projectDir
        val src = activePage?.src
        if (dir != null && src != null) {
            (if (src.startsWith("/")) File(src) else File(dir, src)).takeIf { it.isFile }
        } else null
    }
    var overlayWebView by remember { mutableStateOf<WebView?>(null) }
    var loadedOverlaySrc by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(pageColorMatrix, overlayWebView) {
        val wv = overlayWebView ?: return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wv.setRenderEffect(
                pageColorMatrix?.let {
                    RenderEffect.createColorFilterEffect(AndroidColorMatrixColorFilter(it))
                },
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            overlayWebView?.let { wv ->
                runCatching { wv.destroy() }
            }
            overlayWebView = null
        }
    }

    // Seek active HTML overlay frame smoothly (approx 15fps during playback, instant on scrub).
    LaunchedEffect(activePage?.id, pageHtmlFile?.absolutePath, state.playheadSec) {
        val wv = overlayWebView ?: return@LaunchedEffect
        val page = activePage
        val file = pageHtmlFile
        if (page == null || file == null) {
            wv.visibility = View.INVISIBLE
            return@LaunchedEffect
        }
        wv.visibility = View.VISIBLE
        if (loadedOverlaySrc != file.absolutePath) {
            loadedOverlaySrc = file.absolutePath
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@LaunchedEffect
            val bootstrap = FilmOverridesRuntime.buildFilmHostBootstrapJs(previewMode = true)
            val ovJson = FilmOverridesRuntime.buildOverridesJson(page.overrides)
            val injected = if (raw.contains("</head>", ignoreCase = true)) {
                raw.replaceFirst(
                    Regex("</head>", RegexOption.IGNORE_CASE),
                    "<script>$bootstrap;window.__piFilmOverrides=$ovJson;</script></head>",
                )
            } else {
                "<script>$bootstrap;window.__piFilmOverrides=$ovJson;</script>$raw"
            }
            val baseUrl = "file://${file.parentFile?.absolutePath ?: state.projectDir}/"
            wv.loadDataWithBaseURL(baseUrl, injected, "text/html", "UTF-8", null)
        } else {
            val localSec = (page.fragment.startSec ?: 0.0) + (state.playheadSec - page.atSec).coerceAtLeast(0.0) * page.speed
            wv.evaluateJavascript(
                "try{if(window.__piApplyFilmOverrides)window.__piApplyFilmOverrides($localSec);if(window.film&&typeof window.film.frame==='function')window.film.frame($localSec);else if(typeof window.__piSeek==='function')window.__piSeek($localSec);}catch(e){}",
                null,
            )
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF050608))
            .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(14.dp))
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
                        onDragStart = { pos -> dragStart = pos; dragCurrent = pos },
                        onDrag = { change, _ -> change.consume(); dragCurrent = change.position },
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
                        onDragCancel = { dragStart = null; dragCurrent = null },
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val stageAspect = when {
            videoAspectRatio > 0.2f -> videoAspectRatio.coerceIn(0.4f, 2.6f)
            state.doc != null && state.doc.stage.height > 0 ->
                (state.doc.stage.width.toFloat() / state.doc.stage.height.toFloat()).coerceIn(0.4f, 2.6f)
            else -> 16f / 9f
        }

        // Aspect-matched inner preview stage (so portrait videos don't drown in black voids).
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(stageAspect, matchHeightConstraintsFirst = true),
            contentAlignment = Alignment.Center,
        ) {
            if (videoFile != null) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { tv ->
                            textureViewRef = tv
                            exoPlayer.setVideoTextureView(tv)
                        }
                    },
                    update = { tv ->
                        if (textureViewRef !== tv) {
                            textureViewRef = tv
                            exoPlayer.setVideoTextureView(tv)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (state.scrubPreviewBitmap != null) {
                Image(
                    bitmap = state.scrubPreviewBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    colorFilter = liveColorFilter,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PiIcon(
                        icon = PiIcons.Movie,
                        size = PiIconSize.Hero,
                        tint = StudioColors.Muted.copy(alpha = 0.45f),
                        contentDescription = null,
                    )
                    Text(
                        text = if (state.doc?.allClips().isNullOrEmpty()) {
                            tr("导入素材，或让 Pi 创建镜头", "Import media or ask Pi to build shots")
                        } else {
                            "${state.doc?.stage?.width ?: 1920} × ${state.doc?.stage?.height ?: 1080}"
                        },
                        color = StudioColors.Muted,
                        fontSize = 11.5.sp,
                    )
                }
            }

            // Live transparent HTML <iframe> overlay layer (lazy WebView allocation).
            if (pageHtmlFile != null) {
                AndroidView(
                    factory = { ctx ->
                        PiWebViewBootstrap.ensureWholeDocumentDraw()
                        WebView(ctx).apply {
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = true
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.textZoom = 100
                            settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            webViewClient = WebViewClient()
                            setLayerType(View.LAYER_TYPE_HARDWARE, null)
                            isClickable = false
                            isFocusable = false
                            overlayWebView = this
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Annotation selection overlay.
        val liveBox = if (dragStart != null && dragCurrent != null) dragStart!! to dragCurrent!! else null
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (liveBox != null) {
                val (a, b) = liveBox
                val tl = Offset(min(a.x, b.x), min(a.y, b.y))
                val sz = Size(abs(b.x - a.x), abs(b.y - a.y))
                drawRoundRect(color = StudioColors.Highlight.copy(alpha = 0.16f), topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f))
                drawRoundRect(color = StudioColors.Highlight, topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f), style = Stroke(width = 3f))
            } else {
                state.selectedBox?.let { box ->
                    val tl = Offset(box.x * size.width, box.y * size.height)
                    val sz = Size(box.w * size.width, box.h * size.height)
                    drawRoundRect(color = StudioColors.Highlight.copy(alpha = 0.16f), topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f))
                    drawRoundRect(color = StudioColors.Highlight, topLeft = tl, size = sz, cornerRadius = CornerRadius(8f, 8f), style = Stroke(width = 3f))
                }
            }
        }

        // Live WebVTT caption subtitle overlay.
        val activeCue = state.cues.firstOrNull { state.playheadSec in it.startSec..it.endSec }
        if (activeCue != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 42.dp, start = 16.dp, end = 16.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xC4000000))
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

        // Subtle layer badge top-left when an HTML layer is live.
        if (pageHtmlFile != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xB3000000))
                    .border(0.5.dp, StudioColors.PageTrack.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "HTML · ${activePage?.id ?: "page"}",
                    color = Color(0xFFD8CCFF),
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        if (state.annotateMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(StudioColors.Highlight.copy(alpha = 0.88f))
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

        // Clean bottom-right quote-to-Pi pill.
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xD9161920))
                .border(0.75.dp, StudioColors.HairlineStrong, RoundedCornerShape(16.dp))
                .clickable(onClick = onQuoteRef)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            PiIcon(
                icon = PiIcons.Send,
                size = PiIconSize.Inline,
                tint = StudioColors.Text,
                contentDescription = null,
            )
            Text(
                text = if (state.selectedBox != null) tr("引用框选", "Send box") else tr("引用此时刻", "Quote frame"),
                color = StudioColors.Text,
                fontSize = 10.5.sp,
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
    val tracks = state.doc?.tracks.orEmpty()
    val dur = state.durationSec.coerceAtLeast(1.0)
    val latestPlayhead by rememberUpdatedState(state.playheadSec)
    val rulerHeight = 18.dp
    val density = LocalDensity.current

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(StudioColors.Dock)
            .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp)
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
                    onDragEnd = { FilmEditorSessionHolder.seekTo(latestPlayhead, dragging = false) },
                    onDragCancel = { FilmEditorSessionHolder.seekTo(latestPlayhead, dragging = false) },
                )
            },
    ) {
        // Time ruler ticks row.
        Box(modifier = Modifier.fillMaxWidth().height(rulerHeight)) {
            val ticks = remember(dur) {
                val step = when {
                    dur <= 8.0 -> 1.0
                    dur <= 20.0 -> 2.0
                    dur <= 60.0 -> 5.0
                    else -> 10.0
                }
                val out = ArrayList<Double>()
                var t = 0.0
                while (t <= dur + 0.01) {
                    out.add(t)
                    t += step
                }
                out
            }
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                for (t in ticks) {
                    val x = ((t / dur) * w).toFloat().coerceIn(0f, w)
                    drawLine(
                        color = StudioColors.HairlineStrong,
                        start = Offset(x, size.height - 6f),
                        end = Offset(x, size.height),
                        strokeWidth = 1f,
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("0:00", color = StudioColors.Muted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text(FilmCaptions.formatTimecode(dur * 0.5), color = StudioColors.Muted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                Text(FilmCaptions.formatTimecode(dur), color = StudioColors.Muted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // Lanes with real filmstrip thumbnails, waveforms & playhead overlay.
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val count = max(tracks.size, 1)
                val gapPx = with(density) { 4.dp.toPx() }
                val laneH = ((h - gapPx * (count - 1)) / count).coerceAtLeast(18f)

                tracks.forEachIndexed { ti, track ->
                    val top = ti * (laneH + gapPx)
                    drawRoundRect(
                        color = if (track.locked) Color(0x1FF59E0B) else Color(0x10FFFFFF),
                        topLeft = Offset(0f, top),
                        size = Size(w, laneH),
                        cornerRadius = CornerRadius(6f, 6f),
                    )
                    for (clip in track.clips) {
                        val filmDur = state.clipDurationSec(clip)
                        val x0 = ((clip.atSec / dur) * w).toFloat().coerceIn(0f, w)
                        val x1 = (((clip.atSec + filmDur) / dur) * w).toFloat().coerceIn(x0 + 10f, w)
                        val clipW = (x1 - x0).coerceAtLeast(10f)
                        val baseColor = when (clip.kind) {
                            FilmClipKind.VIDEO -> StudioColors.VideoTrack
                            FilmClipKind.PAGE -> StudioColors.PageTrack
                            FilmClipKind.STILL -> StudioColors.StillTrack
                            FilmClipKind.SOUND -> StudioColors.SoundTrack
                        }
                        val alpha = if (clip.disabled || track.hidden) 0.25f else if (clip.id == state.selectedClipId) 0.90f else 0.62f
                        drawRoundRect(
                            color = baseColor.copy(alpha = alpha),
                            topLeft = Offset(x0, top + 1f),
                            size = Size(clipW, laneH - 2f),
                            cornerRadius = CornerRadius(6f, 6f),
                        )

                        // Filmstrip thumbnails inside VIDEO clips!
                        val thumbs = state.clipThumbnails[clip.id]
                        if (thumbs != null && thumbs.isNotEmpty() && clipW > 28f) {
                            val tileW = (clipW / thumbs.size).roundToInt().coerceAtLeast(4)
                            val dstH = (laneH - 2f).roundToInt().coerceAtLeast(4)
                            thumbs.forEachIndexed { idx, bmp ->
                                val dx = (x0 + idx * (clipW / thumbs.size)).roundToInt()
                                drawImage(
                                    image = bmp.asImageBitmap(),
                                    dstOffset = IntOffset(dx, (top + 1f).roundToInt()),
                                    dstSize = IntSize(tileW, dstH),
                                    alpha = if (clip.disabled || track.hidden) 0.25f else 0.78f,
                                )
                            }
                        }

                        // Audio waveform peaks.
                        val peaks = state.waveforms[clip.id]
                        if (peaks != null && peaks.isNotEmpty() && clipW > 18f) {
                            val barCount = (clipW / 4f).toInt().coerceIn(4, peaks.size)
                            val barStep = clipW / barCount
                            val midY = top + laneH * 0.5f
                            for (bi in 0 until barCount) {
                                val srcIdx = ((bi.toFloat() / barCount) * peaks.size).toInt().coerceIn(0, peaks.lastIndex)
                                val amp = peaks[srcIdx] * (laneH * 0.34f)
                                val bx = x0 + bi * barStep + barStep * 0.5f
                                drawLine(
                                    color = Color.White.copy(alpha = 0.52f),
                                    start = Offset(bx, midY - amp),
                                    end = Offset(bx, midY + amp),
                                    strokeWidth = 1.5f,
                                )
                            }
                        }

                        if (clip.id == state.selectedClipId) {
                            drawRoundRect(
                                color = Color.White,
                                topLeft = Offset(x0, top + 1f),
                                size = Size(clipW, laneH - 2f),
                                cornerRadius = CornerRadius(6f, 6f),
                                style = Stroke(width = 2.5f),
                            )
                        }
                    }
                }

                // A/B loop range highlight.
                val rStart = state.rangeStartSec
                val rEnd = state.rangeEndSec
                if (rStart != null && rEnd != null && rEnd > rStart) {
                    val rx0 = ((rStart / dur) * w).toFloat().coerceIn(0f, w)
                    val rx1 = ((rEnd / dur) * w).toFloat().coerceIn(rx0 + 2f, w)
                    drawRect(
                        color = StudioColors.Highlight.copy(alpha = if (state.abLoopEnabled) 0.22f else 0.12f),
                        topLeft = Offset(rx0, 0f),
                        size = Size(rx1 - rx0, h),
                    )
                }

                for (m in state.markers) {
                    val mx = ((m.t / dur) * w).toFloat().coerceIn(2f, w - 2f)
                    drawCircle(color = StudioColors.Warn, radius = 4f, center = Offset(mx, 4f))
                    drawLine(color = StudioColors.Warn.copy(alpha = 0.6f), start = Offset(mx, 4f), end = Offset(mx, h), strokeWidth = 1.5f)
                }

                val px = ((state.playheadSec / dur) * w).toFloat().coerceIn(0f, w)
                drawLine(color = Color.White, start = Offset(px, 0f), end = Offset(px, h), strokeWidth = 2.5f)
                drawCircle(color = Color.White, radius = 4.5f, center = Offset(px, 0f))
            }
        }
    }
}

@Composable
private fun CutPanel(state: FilmEditorUiState) {
    val tracks = state.doc?.tracks.orEmpty()
    val view = LocalView.current
    val context = LocalContext.current
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            FilmEditorSessionHolder.importMediaUris(context, uris)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = tr("${tracks.size} 条轨道", "${tracks.size} tracks"),
                color = StudioColors.Muted,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(StudioColors.CardElevated)
                    .border(0.5.dp, StudioColors.HairlineStrong, RoundedCornerShape(8.dp))
                    .clickable {
                        PiTactile.tick(view)
                        picker.launch(arrayOf("video/*", "image/*", "audio/*"))
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PiIcon(PiIcons.Add, size = PiIconSize.Inline, tint = StudioColors.Text, contentDescription = null)
                Text(tr("导入媒体", "Import"), color = StudioColors.Text, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
        }

        if (tracks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = tr("空工程：点右上角导入视频/图片/音频", "Empty project: tap Import to add media"),
                    color = StudioColors.Muted,
                    fontSize = 12.sp,
                )
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 14.dp, top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tracks, key = { "track_${it.index}" }) { track ->
                TrackCard(
                    state = state,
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
    state: FilmEditorUiState,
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioColors.Card)
            .border(
                0.75.dp,
                if (track.locked) StudioColors.Warn.copy(alpha = 0.55f) else StudioColors.Hairline,
                RoundedCornerShape(12.dp),
            )
            .padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = track.id ?: tr("轨道 ${track.index + 1}", "Track ${track.index + 1}"),
                color = StudioColors.Text,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (track.locked) {
                Text(tr("已锁（AI 禁改）", "Locked"), color = StudioColors.Warn, fontSize = 10.sp)
            }
            Spacer(Modifier.weight(1f))
            MiniIconToggle(if (track.locked) PiIcons.Verified else PiIcons.Key, track.locked, StudioColors.Warn, onToggleLock)
            MiniIconToggle(if (track.muted) PiIcons.VolumeOff else PiIcons.VolumeUp, track.muted, StudioColors.Danger, onToggleMute)
            MiniIconToggle(if (track.hidden) PiIcons.VisibilityOff else PiIcons.Visibility, track.hidden, StudioColors.Muted, onToggleHidden)
        }
        for (clip in track.clips) {
            val selected = clip.id == selectedClipId
            val durSec = state.clipDurationSec(clip)
            val kindColor = when (clip.kind) {
                FilmClipKind.VIDEO -> StudioColors.VideoTrack
                FilmClipKind.PAGE -> StudioColors.PageTrack
                FilmClipKind.STILL -> StudioColors.StillTrack
                FilmClipKind.SOUND -> StudioColors.SoundTrack
            }
            val kindLabel = when (clip.kind) {
                FilmClipKind.VIDEO -> "VIDEO"
                FilmClipKind.PAGE -> "HTML"
                FilmClipKind.STILL -> "IMG"
                FilmClipKind.SOUND -> "AUDIO"
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) StudioColors.CardElevated else StudioColors.Bg.copy(alpha = 0.55f))
                    .border(
                        0.75.dp,
                        if (selected) StudioColors.Highlight.copy(alpha = 0.65f) else Color.Transparent,
                        RoundedCornerShape(9.dp),
                    )
                    .clickable { onSelectClip(clip) }
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(kindColor.copy(alpha = 0.25f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(kindLabel, color = kindColor, fontSize = 8.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    Text(
                        text = clip.id,
                        color = if (clip.disabled) StudioColors.Muted else StudioColors.Text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${FilmCaptions.formatTimecode(clip.atSec)} · ${"%.1f".format(durSec)}s",
                        color = StudioColors.Muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (selected) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Only show speed controls for time-based media (VIDEO / SOUND), never for HTML pages.
                        if (clip.kind == FilmClipKind.VIDEO || clip.kind == FilmClipKind.SOUND) {
                            for (spd in listOf(0.5, 1.0, 1.5, 2.0)) {
                                ChipToggle(label = "${spd}x", active = abs(clip.speed - spd) < 0.05) { onSetSpeed(clip, spd) }
                            }
                        }
                        if (clip.kind == FilmClipKind.VIDEO) {
                            val stabOn = clip.style?.contains("--of-stabilize", ignoreCase = true) == true
                            val deflickOn = clip.style?.contains("--of-deflicker", ignoreCase = true) == true
                            ChipToggle(tr("防抖", "Stabilize"), stabOn) {
                                FilmEditorSessionHolder.toggleSelectedTreat(stabilize = !stabOn)
                            }
                            ChipToggle(tr("去频闪", "Deflicker"), deflickOn) {
                                FilmEditorSessionHolder.toggleSelectedTreat(deflicker = !deflickOn)
                            }
                        }
                        ChipToggle(if (clip.disabled) tr("启用", "Enable") else tr("禁用", "Disable"), clip.disabled) {
                            onToggleClipDisabled(clip)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x22EF4444))
                                .clickable { onRemoveClip(clip) }
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        ) {
                            PiIcon(PiIcons.Delete, size = PiIconSize.Inline, tint = StudioColors.Danger, contentDescription = tr("删除", "Delete"))
                        }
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
                            ChipToggle(tr("人声增强", "Voice"), enhanceOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(enhance = if (enhanceOn) 0.0 else 0.7)
                            }
                            ChipToggle(tr("降噪", "Denoise"), denoiseOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(denoise = if (denoiseOn) 0.0 else 0.6)
                            }
                            ChipToggle(tr("去混响", "Dereverb"), dereverbOn) {
                                FilmEditorSessionHolder.updateSelectedAudioDsp(dereverb = if (dereverbOn) 0.0 else 0.5)
                            }
                            for ((id, zh, en) in listOf(
                                Triple("phone", "电话", "Phone"),
                                Triple("radio", "电台", "Radio"),
                                Triple("hall", "大厅", "Hall"),
                                Triple("room", "房间", "Room"),
                            )) {
                                val active = audioOv?.place == id
                                ChipToggle(tr(zh, en), active) {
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
    val clip = state.selectedClip
    if (clip == null || clip.kind == FilmClipKind.SOUND) {
        val firstVisual = state.doc?.tracks
            ?.flatMap { t -> t.clips.map { c -> t.index to c } }
            ?.firstOrNull { (_, c) -> c.kind == FilmClipKind.VIDEO || c.kind == FilmClipKind.STILL || c.kind == FilmClipKind.PAGE }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (clip == null) {
                    tr("请先在剪辑中选中一个画面片段", "Select a visual clip in Cut tab first")
                } else {
                    tr("纯音频片段不支持调色（当前选中：${clip.id}）", "Audio clips cannot be color-graded (selected: ${clip.id})")
                },
                color = StudioColors.Muted,
                fontSize = 12.sp,
            )
            if (firstVisual != null) {
                ChipToggle(tr("切换到 ${firstVisual.second.id}", "Switch to ${firstVisual.second.id}"), active = true) {
                    FilmEditorSessionHolder.selectClip(firstVisual.second.id, firstVisual.first)
                }
            }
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

    fun currentGrade() = FilmColorGrade(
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
        lutChain = initial.lutChain,
    )

    fun preview() = FilmEditorSessionHolder.setLiveGradeOverride(currentGrade())
    fun commit() {
        FilmEditorSessionHolder.setLiveGradeOverride(null)
        FilmEditorSessionHolder.applyColorGradeToSelected(currentGrade())
    }

    DisposableEffect(clip.id) {
        onDispose { FilmEditorSessionHolder.setLiveGradeOverride(null) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        state.scopeData?.let { scope ->
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(StudioColors.Bg)
                        .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(9.dp))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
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
                Text(
                    tr("ACEScct 调色 · ${clip.id}", "ACEScct Color · ${clip.id}"),
                    color = StudioColors.Text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = tr("重置", "Reset"),
                    color = StudioColors.Highlight,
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
                    ChipToggle(label = tr(p.zh, p.en), active = active) {
                        exposure = p.exp; contrast = p.con; saturation = p.sat; temperature = p.temp; fade = p.fade
                        commit()
                    }
                }
            }
        }
        item { GradeSlider(tr("曝光", "Exposure"), exposure, -2f..2f, { exposure = it; preview() }, { commit() }) }
        item { GradeSlider(tr("对比度", "Contrast"), contrast, -100f..100f, { contrast = it; preview() }, { commit() }) }
        item { GradeSlider(tr("高光", "Highlights"), highlights, -100f..100f, { highlights = it; preview() }, { commit() }) }
        item { GradeSlider(tr("阴影", "Shadows"), shadows, -100f..100f, { shadows = it; preview() }, { commit() }) }
        item { GradeSlider(tr("白色色阶", "Whites"), whites, -100f..100f, { whites = it; preview() }, { commit() }) }
        item { GradeSlider(tr("黑色色阶", "Blacks"), blacks, -100f..100f, { blacks = it; preview() }, { commit() }) }
        item { GradeSlider(tr("中间调", "Brilliance"), brilliance, -100f..100f, { brilliance = it; preview() }, { commit() }) }
        item { GradeSlider(tr("饱和度", "Saturation"), saturation, -100f..100f, { saturation = it; preview() }, { commit() }) }
        item { GradeSlider(tr("自然饱和度", "Vibrance"), vibrance, -100f..100f, { vibrance = it; preview() }, { commit() }) }
        item { GradeSlider(tr("色温", "Temperature"), temperature, -100f..100f, { temperature = it; preview() }, { commit() }) }
        item { GradeSlider(tr("色调", "Tint"), tint, -100f..100f, { tint = it; preview() }, { commit() }) }
        item { GradeSlider(tr("胶片褪色", "Fade"), fade, 0f..100f, { fade = it; preview() }, { commit() }) }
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
    Column {
        Row {
            Text(label, color = StudioColors.Text, fontSize = 11.sp, modifier = Modifier.weight(1f))
            Text("%.2f".format(value), color = StudioColors.Muted, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = StudioColors.Highlight,
                inactiveTrackColor = StudioColors.CardElevated,
            ),
        )
    }
}

@Composable
private fun CaptionsPanel(state: FilmEditorUiState) {
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var draftText by remember { mutableStateOf("") }

    if (state.cues.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(tr("暂无 WebVTT 字幕轨", "No WebVTT caption cues yet"), color = StudioColors.Muted, fontSize = 12.sp)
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
                    .clip(RoundedCornerShape(9.dp))
                    .background(StudioColors.Card)
                    .clickable { FilmEditorSessionHolder.seekTo(cue.startSec, dragging = false) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = FilmCaptions.formatTimecode(cue.startSec),
                    color = StudioColors.Highlight,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = cue.text,
                    color = StudioColors.Text,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { editingIndex = index; draftText = cue.text },
                    modifier = Modifier.size(28.dp),
                ) {
                    PiIcon(PiIcons.Edit, size = PiIconSize.Inline, tint = StudioColors.Muted, contentDescription = tr("编辑字幕", "Edit cue"))
                }
            }
        }
    }

    val editIdx = editingIndex
    if (editIdx != null) {
        AlertDialog(
            onDismissRequest = { editingIndex = null },
            title = { Text(tr("编辑字幕", "Edit Caption"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        FilmEditorSessionHolder.updateCueText(editIdx, draftText.trim())
                        editingIndex = null
                    },
                ) { Text(tr("保存", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { editingIndex = null }) { Text(tr("取消", "Cancel")) }
            },
        )
    }
}

@Composable
private fun HistoryPanel(state: FilmEditorUiState) {
    if (state.history.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(tr("尚无版本快照", "No snapshots yet"), color = StudioColors.Muted, fontSize = 12.sp)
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
                    .background(StudioColors.Card)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(entry.label, color = StudioColors.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${entry.actor} · #${entry.rev.take(7)}${if (entry.summary.isNotBlank()) " · ${entry.summary}" else ""}",
                        color = StudioColors.Muted,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { FilmEditorSessionHolder.restoreHistory(entry.id) }, modifier = Modifier.size(32.dp)) {
                    PiIcon(PiIcons.Refresh, size = PiIconSize.Inline, tint = StudioColors.Highlight, contentDescription = tr("恢复", "Restore"))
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
    var selectedQuality by remember { mutableStateOf("balanced") }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(StudioColors.Card)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${state.executionTierLabel} · ${state.requiredWebViewLayers} WebView",
                    color = StudioColors.Highlight,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = if (state.planWarnings.isEmpty()) tr("硬件合成就绪", "HW compositor ready") else tr("${state.planWarnings.size} 条提示", "${state.planWarnings.size} warnings"),
                    color = if (state.planWarnings.isEmpty()) StudioColors.Muted else StudioColors.Warn,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((id, zh, en) in listOf(
                    Triple("fast", "极速预览", "Fast"),
                    Triple("balanced", "均衡", "Balanced"),
                    Triple("high", "高清", "High"),
                    Triple("master", "母版", "Master"),
                )) {
                    ChipToggle(tr(zh, en), active = selectedQuality == id) { selectedQuality = id }
                }
            }
        }
        item {
            Button(
                onClick = { onRenderMp4(selectedQuality) },
                modifier = Modifier.fillMaxWidth().height(42.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF0A0B0E)),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(tr("硬件渲染导出 MP4", "Render Hardware MP4"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
                    .background(StudioColors.Card)
                    .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(10.dp))
                    .clickable(onClick = onMix)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PiIcon(PiIcons.Timeline, size = PiIconSize.Inline, tint = StudioColors.Highlight, contentDescription = null)
                Text(tr("一键全片混音（-16 LUFS + 人声闪避）", "Auto-mix (-16 LUFS + Ducking)"), color = StudioColors.Text, fontSize = 12.sp)
            }
        }
        if (state.lastExportPaths.isNotEmpty()) {
            item {
                Text(
                    text = state.lastExportPaths.joinToString("\n"),
                    color = StudioColors.Muted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        item {
            Text(
                text = tr("关闭当前影片工程", "Close Film Project"),
                color = StudioColors.Danger,
                fontSize = 12.sp,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable(onClick = onCloseProject),
            )
        }
    }
}

@Composable
private fun ActionPill(
    icon: ImageVector,
    active: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) StudioColors.Highlight.copy(alpha = 0.22f) else StudioColors.Card)
            .border(0.5.dp, if (active) StudioColors.Highlight.copy(alpha = 0.6f) else StudioColors.Hairline, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        PiIcon(icon = icon, size = PiIconSize.Inline, tint = if (active) StudioColors.Highlight else StudioColors.Text, contentDescription = label)
        Text(label, color = if (active) StudioColors.Highlight else StudioColors.Text, fontSize = 10.5.sp)
    }
}

@Composable
private fun MiniIconToggle(
    icon: ImageVector,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
) {
    PiIcon(
        icon = icon,
        size = PiIconSize.Inline,
        tint = if (active) activeColor else StudioColors.Muted.copy(alpha = 0.65f),
        contentDescription = null,
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun ChipToggle(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) StudioColors.Highlight.copy(alpha = 0.24f) else StudioColors.Bg.copy(alpha = 0.8f))
            .border(0.5.dp, if (active) StudioColors.Highlight.copy(alpha = 0.65f) else StudioColors.Hairline, RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(label, color = if (active) StudioColors.Highlight else StudioColors.Text, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ExportChip(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(StudioColors.Card)
            .border(0.5.dp, StudioColors.Hairline, RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = StudioColors.Text, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
