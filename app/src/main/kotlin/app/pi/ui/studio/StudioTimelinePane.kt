package app.pi.ui.studio

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.media.AudioAnalysisReport
import app.pi.bridge.studio.editor.StudioClipKind
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.i18n.tr
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Native 120Hz Compose multi-track timeline pane.
 *
 * Features:
 *  - Deterministic layout (zero `BoxWithConstraints` or `SubcomposeLayout` inside lists)
 *  - Ruler with time ticks + BPM beat diamond markers (`♦`) + snap-to-edge/beat scrubbing
 *  - Pinch-to-zoom (`pxPerSec`) & smooth horizontal/vertical scrolling
 *  - Hardware video thumbnail filmstrips & real audio waveform bars
 *  - Real clip drag (`data-start`), left/right thick trim handles (`trimClip`), and sub-composition drill-in
 */
@Composable
internal fun StudioTimelinePane(
    projectDir: File,
    composition: StudioParsedComposition,
    playheadMs: Long,
    selectedHfIds: Set<String>,
    audioReport: AudioAnalysisReport?,
    onSeekMs: (Long) -> Unit,
    onSelectClip: (StudioTimelineClip) -> Unit,
    onDrillSubComposition: (String) -> Unit,
    onMoveClip: (StudioTimelineClip, newStartMs: Long, newTrack: Int) -> Unit,
    onTrimClip: (StudioTimelineClip, newStartMs: Long, newDurationMs: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    var pxPerSec by remember { mutableFloatStateOf(72f) }
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()

    val totalSec = (composition.durationMs / 1000f).coerceAtLeast(2f)
    val contentWidthDp = with(density) { ((totalSec + 2f) * pxPerSec).toDp().coerceAtLeast(360.dp) }
    val tracksMap = remember(composition.clips) {
        composition.clips.groupBy { it.trackIndex }.toSortedMap()
    }
    val beatMsList = audioReport?.beatsMs.orEmpty()
    val snapTargetsMs = remember(composition.clips, beatMsList) {
        buildList {
            add(0L)
            for (c in composition.clips) {
                add(c.startMs)
                add(c.endMs)
            }
            addAll(beatMsList)
        }
    }

    fun snapTimeMs(rawMs: Long): Long {
        val thresholdMs = (10f / pxPerSec * 1000f).roundToLong().coerceIn(40L, 220L)
        val nearest = snapTargetsMs.minByOrNull { abs(it - rawMs) }
        return if (nearest != null && abs(nearest - rawMs) <= thresholdMs) {
            nearest
        } else {
            rawMs
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.pageBg)
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (abs(zoom - 1f) > 0.01f) {
                        pxPerSec = (pxPerSec * zoom).coerceIn(32f, 260f)
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .horizontalScroll(hScroll),
        ) {
            Column(
                modifier = Modifier
                    .width(contentWidthDp)
                    .fillMaxHeight(),
            ) {
                // Time ruler + BPM beat diamonds + drag scrub
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp)
                        .background(palette.cardBg)
                        .pointerInput(pxPerSec, composition.durationMs, snapTargetsMs) {
                            detectTapGestures { offset ->
                                val rawMs = ((offset.x / pxPerSec) * 1000f).roundToLong().coerceIn(0L, composition.durationMs)
                                onSeekMs(snapTimeMs(rawMs))
                            }
                        }
                        .pointerInput(pxPerSec, composition.durationMs, snapTargetsMs) {
                            var lastSnapped = -1L
                            detectHorizontalDragGestures { change, _ ->
                                change.consume()
                                val rawMs = ((change.position.x / pxPerSec) * 1000f).roundToLong().coerceIn(0L, composition.durationMs)
                                val snapped = snapTimeMs(rawMs)
                                if (snapped != rawMs && snapped != lastSnapped) {
                                    lastSnapped = snapped
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                onSeekMs(snapped)
                            }
                        },
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stepSec = when {
                            pxPerSec >= 140f -> 0.5f
                            pxPerSec >= 60f -> 1f
                            else -> 2f
                        }
                        var s = 0f
                        while (s <= totalSec + 1f) {
                            val x = s * pxPerSec
                            val isMajor = abs(s - s.roundToInt()) < 0.01f
                            drawLine(
                                color = palette.muted.copy(alpha = if (isMajor) 0.55f else 0.28f),
                                start = Offset(x, size.height),
                                end = Offset(x, size.height - if (isMajor) 10.dp.toPx() else 5.dp.toPx()),
                                strokeWidth = 1.dp.toPx(),
                            )
                            s += stepSec
                        }
                        // Beat diamonds (♦)
                        val r = 3.dp.toPx()
                        for (bMs in beatMsList) {
                            val bx = (bMs / 1000f) * pxPerSec
                            if (bx > size.width) break
                            val cy = 8.dp.toPx()
                            val diamond = Path().apply {
                                moveTo(bx, cy - r)
                                lineTo(bx + r, cy)
                                lineTo(bx, cy + r)
                                lineTo(bx - r, cy)
                                close()
                            }
                            drawPath(diamond, color = Color(0xFFF59E0B))
                        }
                    }
                    // Second labels
                    val labelStep = if (pxPerSec >= 55f) 1 else 2
                    for (sec in 0..totalSec.toInt() step labelStep) {
                        Text(
                            text = "${sec}s",
                            color = palette.muted,
                            fontSize = 9.sp,
                            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            modifier = Modifier
                                .offset { IntOffset((sec * pxPerSec).roundToInt() + 3, 2) },
                        )
                    }
                }

                // Multi-track clip lanes
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(vScroll)
                        .padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (tracksMap.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .padding(horizontal = 16.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = tr("点击底部「+ 素材」或「文字」开始创作", "Tap '+ Media' or 'Text' below to start"),
                                color = palette.muted,
                                fontSize = 12.sp,
                            )
                        }
                    } else {
                        for ((trackIdx, trackClips) in tracksMap) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                                    .background(palette.cardBg.copy(alpha = 0.45f)),
                            ) {
                                for (clip in trackClips) {
                                    val isSelected = clip.hfId in selectedHfIds || (clip.domId.isNotBlank() && clip.domId in selectedHfIds)
                                    TimelineClipBlock(
                                        projectDir = projectDir,
                                        clip = clip,
                                        isSelected = isSelected,
                                        pxPerSec = pxPerSec,
                                        audioReport = if (clip.kind == StudioClipKind.AUDIO || clip.kind == StudioClipKind.VIDEO) audioReport else null,
                                        onSelect = { onSelectClip(clip) },
                                        onDrillSub = {
                                            if (clip.subCompositionSrc.isNotBlank()) {
                                                onDrillSubComposition(clip.subCompositionSrc)
                                            }
                                        },
                                        onMove = { newStart -> onMoveClip(clip, newStart, trackIdx) },
                                        onTrim = { newStart, newDur -> onTrimClip(clip, newStart, newDur) },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }

            // Global vertical playhead needle spanning ruler + all tracks
            val playheadX = ((playheadMs / 1000f) * pxPerSec).roundToInt()
            Box(
                modifier = Modifier
                    .offset { IntOffset(playheadX - 1, 0) }
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(palette.accent),
            )
        }
    }
}

@Composable
private fun TimelineClipBlock(
    projectDir: File,
    clip: StudioTimelineClip,
    isSelected: Boolean,
    pxPerSec: Float,
    audioReport: AudioAnalysisReport?,
    onSelect: () -> Unit,
    onDrillSub: () -> Unit,
    onMove: (newStartMs: Long) -> Unit,
    onTrim: (newStartMs: Long, newDurationMs: Long) -> Unit,
) {
    val ctx = LocalContext.current
    val palette = PiTheme.palette
    val density = LocalDensity.current

    var dragShiftMs by remember(clip.hfId, clip.startMs) { mutableStateOf(0L) }
    var trimLeftDeltaMs by remember(clip.hfId, clip.startMs, clip.durationMs) { mutableStateOf(0L) }
    var trimRightDeltaMs by remember(clip.hfId, clip.durationMs) { mutableStateOf(0L) }

    val displayStartMs = (clip.startMs + dragShiftMs + trimLeftDeltaMs).coerceAtLeast(0L)
    val displayDurMs = (clip.durationMs - trimLeftDeltaMs + trimRightDeltaMs).coerceAtLeast(200L)
    val xPx = ((displayStartMs / 1000f) * pxPerSec).roundToInt()
    val widthDp = with(density) { ((displayDurMs / 1000f) * pxPerSec).toDp().coerceAtLeast(28.dp) }

    val baseColor = when (clip.kind) {
        StudioClipKind.VIDEO -> Color(0xFF1E3A5F)
        StudioClipKind.IMAGE -> Color(0xFF284B63)
        StudioClipKind.AUDIO -> Color(0xFF1B4332)
        StudioClipKind.TEXT -> Color(0xFF3F3D56)
        StudioClipKind.SUBCOMPOSITION -> Color(0xFF4A3520)
        StudioClipKind.GROUP -> Color(0xFF3B3E46)
        StudioClipKind.ELEMENT -> Color(0xFF2B2F3A)
    }
    val fillColor = if (clip.hidden) baseColor.copy(alpha = 0.35f) else baseColor
    val fgColor = palette.contrastOn(fillColor)

    // Lazy video thumbnail filmstrip (off main thread, <= 24MB LRU)
    var thumbs by remember(clip.hfId, clip.src, clip.mediaInMs, clip.durationMs) { mutableStateOf<List<Bitmap>>(emptyList()) }
    LaunchedEffect(clip.hfId, clip.src, clip.mediaInMs, clip.durationMs, widthDp) {
        if (clip.kind == StudioClipKind.VIDEO && clip.src.isNotBlank()) {
            val slots = (widthDp.value / 42f).roundToInt().coerceIn(1, 8)
            thumbs = StudioThumbWaveformCache.loadVideoThumbnails(
                context = ctx,
                projectDir = projectDir,
                src = clip.src,
                mediaInMs = clip.mediaInMs,
                durationMs = clip.durationMs,
                count = slots,
            )
        }
    }

    val shape = RoundedCornerShape(7.dp)
    Box(
        modifier = Modifier
            .offset { IntOffset(xPx, 2) }
            .width(widthDp)
            .height(40.dp)
            .clip(shape)
            .background(fillColor)
            .border(
                width = if (isSelected) 1.5.dp else 0.6.dp,
                color = if (isSelected) palette.accent else palette.border.copy(alpha = 0.65f),
                shape = shape,
            )
            .clickable { onSelect() }
            .pointerInput(clip.hfId, clip.startMs, pxPerSec) {
                detectHorizontalDragGestures(
                    onDragStart = { onSelect() },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        dragShiftMs += ((dragAmount / pxPerSec) * 1000f).roundToLong()
                    },
                    onDragEnd = {
                        if (abs(dragShiftMs) >= 30L) {
                            onMove((clip.startMs + dragShiftMs).coerceAtLeast(0L))
                        }
                        dragShiftMs = 0L
                    },
                    onDragCancel = { dragShiftMs = 0L },
                )
            },
    ) {
        // Video thumbnail filmstrip backdrop
        if (thumbs.isNotEmpty()) {
            Row(modifier = Modifier.fillMaxSize()) {
                for (bmp in thumbs) {
                    if (!bmp.isRecycled) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            alpha = if (clip.hidden) 0.25f else 0.65f,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }

        // Audio waveform peaks backdrop
        if (clip.kind == StudioClipKind.AUDIO && audioReport != null && audioReport.waveformPeaks.isNotEmpty()) {
            val peaks = audioReport.waveformPeaks
            Canvas(modifier = Modifier.fillMaxSize()) {
                val barW = size.width / peaks.size.coerceAtLeast(1)
                val midY = size.height * 0.55f
                for (i in peaks.indices) {
                    val amp = (peaks[i].coerceIn(0.05f, 1f)) * size.height * 0.38f
                    val bx = i * barW + barW * 0.5f
                    drawLine(
                        color = Color(0xFF6EE7B7).copy(alpha = 0.65f),
                        start = Offset(bx, midY - amp),
                        end = Offset(bx, midY + amp),
                        strokeWidth = (barW * 0.55f).coerceAtLeast(1.2f),
                    )
                }
            }
        }

        // Clip title + indicators
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (isSelected) 12.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = clip.label,
                color = fgColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (clip.subCompositionSrc.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.35f))
                        .clickable { onDrillSub() }
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = tr("进入", "Open"),
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (clip.muted) {
                Icon(
                    imageVector = PiIcons.VolumeOff,
                    contentDescription = null,
                    tint = fgColor.copy(alpha = 0.8f),
                    modifier = Modifier.size(11.dp),
                )
            }
            if (clip.hidden) {
                Icon(
                    imageVector = PiIcons.VisibilityOff,
                    contentDescription = null,
                    tint = fgColor.copy(alpha = 0.8f),
                    modifier = Modifier.size(11.dp),
                )
            }
        }

        // Left & right thick trim handles when selected
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(10.dp)
                    .fillMaxHeight()
                    .background(palette.accent)
                    .pointerInput(clip.hfId, clip.startMs, clip.durationMs, pxPerSec) {
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaMs = ((dragAmount / pxPerSec) * 1000f).roundToLong()
                                trimLeftDeltaMs = (trimLeftDeltaMs + deltaMs)
                                    .coerceIn(-clip.startMs, clip.durationMs - 200L)
                            },
                            onDragEnd = {
                                if (abs(trimLeftDeltaMs) >= 30L) {
                                    onTrim(
                                        (clip.startMs + trimLeftDeltaMs).coerceAtLeast(0L),
                                        (clip.durationMs - trimLeftDeltaMs).coerceAtLeast(200L),
                                    )
                                }
                                trimLeftDeltaMs = 0L
                            },
                            onDragCancel = { trimLeftDeltaMs = 0L },
                        )
                    },
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(10.dp)
                    .fillMaxHeight()
                    .background(palette.accent)
                    .pointerInput(clip.hfId, clip.durationMs, pxPerSec) {
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaMs = ((dragAmount / pxPerSec) * 1000f).roundToLong()
                                trimRightDeltaMs = (trimRightDeltaMs + deltaMs)
                                    .coerceAtLeast(-(clip.durationMs - 200L))
                            },
                            onDragEnd = {
                                if (abs(trimRightDeltaMs) >= 30L) {
                                    onTrim(clip.startMs, (clip.durationMs + trimRightDeltaMs).coerceAtLeast(200L))
                                }
                                trimRightDeltaMs = 0L
                            },
                            onDragCancel = { trimRightDeltaMs = 0L },
                        )
                    },
            )
        }
    }
}
