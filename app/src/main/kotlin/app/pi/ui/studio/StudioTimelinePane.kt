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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import app.pi.bridge.studio.editor.StudioTimelineScene
import app.pi.i18n.tr
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val GUTTER_WIDTH = 44.dp
private val RULER_HEIGHT = 28.dp
private val SCENE_STRIP_HEIGHT = 24.dp
private val LANE_HEIGHT = 42.dp
private val LANE_GAP = 4.dp

/**
 * Upstream-aligned dark graphite native 120Hz multi-track NLE timeline.
 *
 * Key upgrades:
 *  - Sticky left track gutter (`V1`, `T1`, `C1`, `A1`) synchronized vertically with lanes.
 *  - Clean non-overlapping time ruler (`0:00`, `0:02`...) with subtle amber beat dots on the
 *    bottom baseline only (never colliding with timestamp labels).
 *  - Optional Scene Strip driven by official `hyperframe.runtime.iife.js` `scenes[]`.
 *  - Upstream `theme.css` color coding (slate-blue video, teal text, amber sub-comp, violet audio
 *    with lavender waveform bars, crisp white editorial playhead, `#4BA3D2` selection ring).
 *  - Deterministic layout (zero `BoxWithConstraints` or `SubcomposeLayout`).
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
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val totalSec = (composition.durationMs / 1000f).coerceAtLeast(2f)
    // Auto-pick a clean initial zoom so 12s projects fill comfortably and 60s projects stay readable
    var pxPerSec by remember(composition.relativeHtmlPath) {
        mutableFloatStateOf(
            when {
                totalSec <= 15f -> 64f
                totalSec <= 35f -> 44f
                else -> 32f
            },
        )
    }
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()

    val contentWidthDp = with(density) { ((totalSec + 2f) * pxPerSec).toDp().coerceAtLeast(340.dp) }
    val tracksMap = remember(composition.clips) {
        composition.clips.groupBy { it.trackIndex }.toSortedMap()
    }
    val hasScenes = composition.scenes.isNotEmpty()
    val beatMsList = audioReport?.beatsMs.orEmpty()
    val snapTargetsMs = remember(composition.clips, composition.scenes, beatMsList) {
        buildList {
            add(0L)
            for (c in composition.clips) {
                add(c.startMs)
                add(c.endMs)
            }
            for (sc in composition.scenes) {
                add(sc.startMs)
                add(sc.endMs)
            }
            addAll(beatMsList)
        }
    }

    // Assign readable upstream-style zone labels (V1, T1, C1, A1...) per lane
    val laneLabels = remember(tracksMap) {
        var vIdx = 0; var aIdx = 0; var tIdx = 0; var cIdx = 0
        tracksMap.mapValues { (_, clipsInLane) ->
            val dominant = clipsInLane.firstOrNull()?.kind ?: StudioClipKind.ELEMENT
            when (dominant) {
                StudioClipKind.AUDIO -> "A${++aIdx}" to StudioPalette.AudioBorder
                StudioClipKind.VIDEO, StudioClipKind.IMAGE -> "V${++vIdx}" to StudioPalette.VideoBorder
                StudioClipKind.SUBCOMPOSITION -> "C${++cIdx}" to StudioPalette.CompBorder
                StudioClipKind.TEXT -> "T${++tIdx}" to StudioPalette.TextBorder
                else -> "L${++vIdx}" to StudioPalette.ElementBorder
            }
        }
    }

    fun snapTimeMs(rawMs: Long): Long {
        val thresholdMs = (9f / pxPerSec * 1000f).roundToLong().coerceIn(35L, 200L)
        val nearest = snapTargetsMs.minByOrNull { abs(it - rawMs) }
        return if (nearest != null && abs(nearest - rawMs) <= thresholdMs) nearest else rawMs
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(StudioPalette.ShellBg)
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (abs(zoom - 1f) > 0.01f) {
                        pxPerSec = (pxPerSec * zoom).coerceIn(18f, 240f)
                    }
                }
            },
    ) {
        // ---- Sticky Left Track Gutter ----
        Column(
            modifier = Modifier
                .width(GUTTER_WIDTH)
                .fillMaxHeight()
                .background(StudioPalette.GutterBg),
        ) {
            // Top-left zoom toggle cell aligned with Ruler
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(RULER_HEIGHT)
                    .background(StudioPalette.RulerBg),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "−",
                    color = StudioPalette.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable { pxPerSec = (pxPerSec * 0.78f).coerceIn(18f, 240f) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
                Text(
                    text = "+",
                    color = StudioPalette.TextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable { pxPerSec = (pxPerSec * 1.28f).coerceIn(18f, 240f) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
            Box(Modifier.fillMaxWidth().height(0.75.dp).background(StudioPalette.Hairline))

            if (hasScenes) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(SCENE_STRIP_HEIGHT)
                        .background(StudioPalette.GutterBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tr("场景", "SC"),
                        color = StudioPalette.CompBorder,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Box(Modifier.fillMaxWidth().height(0.75.dp).background(StudioPalette.Hairline))
            }

            // Lane headers scrolled synchronously with tracks
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(vScroll)
                    .padding(vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(LANE_GAP),
            ) {
                for ((trackIdx, _) in tracksMap) {
                    val (badge, accentCol) = laneLabels[trackIdx] ?: ("L$trackIdx" to StudioPalette.ElementBorder)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(LANE_HEIGHT),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(accentCol.copy(alpha = 0.14f))
                                .border(0.6.dp, accentCol.copy(alpha = 0.45f), RoundedCornerShape(5.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = badge,
                                color = accentCol,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            )
                        }
                    }
                }
            }
        }

        // Hairline gutter separator
        Box(
            modifier = Modifier
                .width(0.75.dp)
                .fillMaxHeight()
                .background(StudioPalette.BorderStrong),
        )

        // ---- Horizontally Scrollable Ruler + Scenes + Multi-Track Lanes + Playhead ----
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(hScroll),
        ) {
            Column(
                modifier = Modifier
                    .width(contentWidthDp)
                    .fillMaxHeight(),
            ) {
                // 1. Clean Non-Overlapping Time Ruler
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(RULER_HEIGHT)
                        .background(StudioPalette.RulerBg)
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
                    val majorStepSec = when {
                        pxPerSec >= 110f -> 1
                        pxPerSec >= 48f -> 2
                        pxPerSec >= 24f -> 5
                        else -> 10
                    }
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val minorStep = majorStepSec / 2f
                        var s = 0f
                        while (s <= totalSec + 1f) {
                            val x = s * pxPerSec
                            val isMajor = abs(s % majorStepSec) < 0.01f
                            drawLine(
                                color = if (isMajor) StudioPalette.BorderStrong else StudioPalette.Hairline,
                                start = Offset(x, size.height),
                                end = Offset(x, size.height - if (isMajor) 8.dp.toPx() else 4.dp.toPx()),
                                strokeWidth = 1.dp.toPx(),
                            )
                            s += minorStep
                        }
                        // Subtle amber beat ticks strictly along the bottom 3dp baseline (ZERO overlap with numbers!)
                        if (beatMsList.isNotEmpty()) {
                            val dotR = 1.6.dp.toPx()
                            val dotY = size.height - 2.5.dp.toPx()
                            for (bMs in beatMsList) {
                                val bx = (bMs / 1000f) * pxPerSec
                                if (bx > size.width) break
                                drawCircle(
                                    color = StudioPalette.Warning.copy(alpha = 0.78f),
                                    radius = dotR,
                                    center = Offset(bx, dotY),
                                )
                            }
                        }
                    }
                    // Crisp upper-band tabular timestamp labels
                    for (sec in 0..totalSec.toInt() step majorStepSec) {
                        val mins = sec / 60
                        val rem = sec % 60
                        val label = if (mins > 0) String.format(Locale.US, "%d:%02d", mins, rem) else "${sec}s"
                        Text(
                            text = label,
                            color = StudioPalette.TextMuted,
                            fontSize = 9.sp,
                            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            modifier = Modifier.offset { IntOffset((sec * pxPerSec).roundToInt() + 4, 3) },
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(0.75.dp).background(StudioPalette.Hairline))

                // 2. Official Runtime Scene Strip (if `scenes[]` reported)
                if (hasScenes) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(SCENE_STRIP_HEIGHT)
                            .background(StudioPalette.GutterBg),
                    ) {
                        for (scene in composition.scenes) {
                            TimelineScenePill(
                                scene = scene,
                                pxPerSec = pxPerSec,
                                isActive = playheadMs in scene.startMs..scene.endMs,
                                onTap = { onSeekMs(scene.startMs) },
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(0.75.dp).background(StudioPalette.Hairline))
                }

                // 3. Multi-track clip lanes
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(vScroll)
                        .padding(vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(LANE_GAP),
                ) {
                    if (tracksMap.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(68.dp)
                                .padding(horizontal = 16.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = tr("点击底部「素材」或「文字」添加轨道，或点击「标注」圈选画面让 AI 修改", "Tap Media/Text to add layers, or Annotate to direct AI"),
                                color = StudioPalette.TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    } else {
                        var rowIdx = 0
                        for ((_, trackClips) in tracksMap) {
                            val rowBg = if (rowIdx % 2 == 0) StudioPalette.TrackRowBg else StudioPalette.TrackRowAltBg
                            rowIdx++
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(LANE_HEIGHT)
                                    .background(rowBg),
                            ) {
                                for (clip in trackClips) {
                                    val isSelected = clip.hfId in selectedHfIds ||
                                        (clip.domId.isNotBlank() && clip.domId in selectedHfIds)
                                    TimelineClipBlock(
                                        projectDir = projectDir,
                                        clip = clip,
                                        pxPerSec = pxPerSec,
                                        isSelected = isSelected,
                                        snapTimeMs = ::snapTimeMs,
                                        onSelect = { onSelectClip(clip) },
                                        onDrillSub = {
                                            if (clip.subCompositionSrc.isNotBlank()) {
                                                onDrillSubComposition(clip.subCompositionSrc)
                                            }
                                        },
                                        onMove = { newStart -> onMoveClip(clip, newStart, clip.trackIndex) },
                                        onTrim = { newStart, newDur -> onTrimClip(clip, newStart, newDur) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. Crisp White Editorial Playhead Needle + Pill Cap
            val playheadX = (playheadMs / 1000f) * pxPerSec
            Canvas(
                modifier = Modifier
                    .width(contentWidthDp)
                    .fillMaxHeight(),
            ) {
                val x = playheadX.coerceIn(0f, size.width)
                val needleCol = StudioPalette.Playhead
                // Inverted pentagon / pill head at top of ruler
                val capW = 5.5.dp.toPx()
                val capH = 9.dp.toPx()
                val head = Path().apply {
                    moveTo(x - capW, 0f)
                    lineTo(x + capW, 0f)
                    lineTo(x + capW, capH * 0.65f)
                    lineTo(x, capH)
                    lineTo(x - capW, capH * 0.65f)
                    close()
                }
                drawPath(head, color = needleCol)
                // Crisp vertical line with subtle dark glow for visibility on light clips
                drawLine(
                    color = Color.Black.copy(alpha = 0.45f),
                    start = Offset(x, capH),
                    end = Offset(x, size.height),
                    strokeWidth = 3.dp.toPx(),
                )
                drawLine(
                    color = needleCol,
                    start = Offset(x, capH),
                    end = Offset(x, size.height),
                    strokeWidth = 1.5.dp.toPx(),
                )
            }
        }
    }
}

@Composable
private fun TimelineScenePill(
    scene: StudioTimelineScene,
    pxPerSec: Float,
    isActive: Boolean,
    onTap: () -> Unit,
) {
    val density = LocalDensity.current
    val leftPx = ((scene.startMs / 1000f) * pxPerSec).roundToInt()
    val widthDp = with(density) { ((scene.durationMs / 1000f) * pxPerSec).toDp().coerceAtLeast(36.dp) }
    val bg = if (isActive) StudioPalette.CompBorder.copy(alpha = 0.25f) else StudioPalette.SurfaceRaised
    val borderCol = if (isActive) StudioPalette.CompBorder else StudioPalette.Hairline
    Box(
        modifier = Modifier
            .offset { IntOffset(leftPx, 2) }
            .width(widthDp)
            .height(SCENE_STRIP_HEIGHT - 4.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(bg)
            .border(0.75.dp, borderCol, RoundedCornerShape(4.dp))
            .clickable(onClick = onTap)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = scene.label,
            color = if (isActive) StudioPalette.TextPrimary else StudioPalette.TextSecondary,
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TimelineClipBlock(
    projectDir: File,
    clip: StudioTimelineClip,
    pxPerSec: Float,
    isSelected: Boolean,
    snapTimeMs: (Long) -> Long,
    onSelect: () -> Unit,
    onDrillSub: () -> Unit,
    onMove: (newStartMs: Long) -> Unit,
    onTrim: (newStartMs: Long, newDurationMs: Long) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    var dragStartOffsetMs by remember(clip.hfId, clip.startMs) { mutableStateOf(0L) }
    var trimLeftDeltaMs by remember(clip.hfId, clip.startMs, clip.durationMs) { mutableStateOf(0L) }
    var trimRightDeltaMs by remember(clip.hfId, clip.durationMs) { mutableStateOf(0L) }

    val effectiveStartMs = (clip.startMs + dragStartOffsetMs + trimLeftDeltaMs).coerceAtLeast(0L)
    val effectiveDurMs = (clip.durationMs - trimLeftDeltaMs + trimRightDeltaMs).coerceAtLeast(150L)

    val leftPx = ((effectiveStartMs / 1000f) * pxPerSec).roundToInt()
    val widthDp = with(density) { ((effectiveDurMs / 1000f) * pxPerSec).toDp().coerceAtLeast(28.dp) }

    var videoThumbs by remember(clip.hfId, clip.src) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var waveformPeaks by remember(clip.hfId, clip.src) { mutableStateOf<List<Float>>(emptyList()) }

    LaunchedEffect(projectDir.absolutePath, clip.src, clip.kind) {
        if (clip.src.isBlank()) return@LaunchedEffect
        when (clip.kind) {
            StudioClipKind.VIDEO -> {
                videoThumbs = StudioThumbWaveformCache.loadVideoThumbnails(context, projectDir, clip.src, 6)
            }
            StudioClipKind.AUDIO -> {
                waveformPeaks = StudioThumbWaveformCache.loadAudioAnalysis(context, projectDir, clip.src)?.waveformPeaks.orEmpty()
            }
            else -> Unit
        }
    }

    val (baseFill, baseBorder) = StudioPalette.clipColors(clip.kind, muted = clip.muted)
    val fillColor = if (clip.hidden) StudioPalette.AudioMutedFill.copy(alpha = 0.65f) else baseFill
    val borderColor = if (isSelected) StudioPalette.Selection else baseBorder.copy(alpha = 0.65f)
    val shape = RoundedCornerShape(7.dp)

    Box(
        modifier = Modifier
            .offset { IntOffset(leftPx, 2) }
            .width(widthDp)
            .height(LANE_HEIGHT - 4.dp)
            .clip(shape)
            .background(fillColor)
            .border(width = if (isSelected) 1.75.dp else 0.75.dp, color = borderColor, shape = shape)
            .pointerInput(clip.hfId, clip.subCompositionSrc) {
                detectTapGestures(
                    onTap = { onSelect() },
                    onDoubleTap = {
                        onSelect()
                        if (clip.subCompositionSrc.isNotBlank()) onDrillSub()
                    },
                )
            }
            .pointerInput(clip.hfId, pxPerSec) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        onSelect()
                        dragStartOffsetMs = 0L
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        val dMs = (dragAmount / pxPerSec * 1000f).roundToLong()
                        dragStartOffsetMs += dMs
                    },
                    onDragEnd = {
                        val target = snapTimeMs((clip.startMs + dragStartOffsetMs).coerceAtLeast(0L))
                        dragStartOffsetMs = 0L
                        if (abs(target - clip.startMs) >= 15L) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onMove(target)
                        }
                    },
                    onDragCancel = { dragStartOffsetMs = 0L },
                )
            },
    ) {
        // Filmstrip thumbnails for video clips
        if (clip.kind == StudioClipKind.VIDEO && videoThumbs.isNotEmpty()) {
            Row(modifier = Modifier.fillMaxSize()) {
                for (bmp in videoThumbs) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f)),
            )
        }

        // Upstream-style crisp lavender waveform bars for audio clips
        if (clip.kind == StudioClipKind.AUDIO) {
            Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 6.dp)) {
                val peaks = waveformPeaks
                val maxBars = (size.width / 3.5.dp.toPx()).toInt().coerceIn(8, 180)
                val barW = (size.width / maxBars.toFloat() * 0.56f).coerceIn(1.2.dp.toPx(), 2.8.dp.toPx())
                val stepX = size.width / maxBars.toFloat()
                val midY = size.height * 0.5f
                val waveCol = if (clip.muted) StudioPalette.TextMuted.copy(alpha = 0.45f) else StudioPalette.AudioWaveBar.copy(alpha = 0.80f)
                // Baseline hairline
                drawLine(
                    color = waveCol.copy(alpha = 0.25f),
                    start = Offset(0f, midY),
                    end = Offset(size.width, midY),
                    strokeWidth = 0.6.dp.toPx(),
                )
                for (i in 0 until maxBars) {
                    val p = if (peaks.isNotEmpty()) {
                        peaks[(i * peaks.size / maxBars).coerceIn(0, peaks.lastIndex)]
                    } else {
                        // Subtle uniform placeholder envelope until PCM analysis resolves
                        0.18f + 0.14f * ((i * 7 + 3) % 5) / 4f
                    }
                    val h = (p.coerceIn(0.08f, 1f) * size.height * 0.88f).coerceAtLeast(2.dp.toPx())
                    val x = i * stepX
                    drawRoundRect(
                        color = waveCol,
                        topLeft = Offset(x, midY - h * 0.5f),
                        size = Size(barW, h),
                        cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f),
                    )
                }
            }
        }

        // Compact dark chip label badge (matching upstream `--timeline-clip-chip-bg`)
        Row(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(horizontal = if (isSelected) 12.dp else 6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xB80E0F12))
                .padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (clip.linkId.isNotBlank()) {
                Icon(PiIcons.Link, contentDescription = null, tint = StudioPalette.Accent, modifier = Modifier.size(10.dp))
            }
            if (clip.hasColorGrading || clip.hasVfxChain || clip.hasFxChain) {
                Icon(PiIcons.Sparkles, contentDescription = null, tint = StudioPalette.CompBorder, modifier = Modifier.size(10.dp))
            }
            Text(
                text = clip.label,
                color = StudioPalette.TextPrimary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val durLabel = String.format(Locale.US, "%.1fs", effectiveDurMs / 1000f)
            Text(
                text = durLabel,
                color = StudioPalette.TextMuted,
                fontSize = 9.sp,
                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
            )
        }

        // Selected clip left & right pill trim handles
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(10.dp)
                    .fillMaxHeight()
                    .background(StudioPalette.Selection)
                    .pointerInput(clip.hfId, pxPerSec) {
                        detectHorizontalDragGestures(
                            onDragStart = { trimLeftDeltaMs = 0L },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val dMs = (dragAmount / pxPerSec * 1000f).roundToLong()
                                val minDelta = -clip.startMs
                                val maxDelta = (clip.durationMs - 150L).coerceAtLeast(0L)
                                trimLeftDeltaMs = (trimLeftDeltaMs + dMs).coerceIn(minDelta, maxDelta)
                            },
                            onDragEnd = {
                                val nextStart = snapTimeMs((clip.startMs + trimLeftDeltaMs).coerceAtLeast(0L))
                                val nextDur = (clip.endMs - nextStart).coerceAtLeast(150L)
                                trimLeftDeltaMs = 0L
                                if (abs(nextStart - clip.startMs) >= 15L) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onTrim(nextStart, nextDur)
                                }
                            },
                            onDragCancel = { trimLeftDeltaMs = 0L },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.width(2.dp).height(14.dp).clip(RoundedCornerShape(1.dp)).background(Color.White))
            }

            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(10.dp)
                    .fillMaxHeight()
                    .background(StudioPalette.Selection)
                    .pointerInput(clip.hfId, pxPerSec) {
                        detectHorizontalDragGestures(
                            onDragStart = { trimRightDeltaMs = 0L },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val dMs = (dragAmount / pxPerSec * 1000f).roundToLong()
                                val minDelta = -(clip.durationMs - 150L).coerceAtLeast(0L)
                                trimRightDeltaMs = (trimRightDeltaMs + dMs).coerceAtLeast(minDelta)
                            },
                            onDragEnd = {
                                val rawEnd = clip.endMs + trimRightDeltaMs
                                val snappedEnd = snapTimeMs(rawEnd.coerceAtLeast(clip.startMs + 150L))
                                val nextDur = (snappedEnd - clip.startMs).coerceAtLeast(150L)
                                trimRightDeltaMs = 0L
                                if (abs(nextDur - clip.durationMs) >= 15L) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onTrim(clip.startMs, nextDur)
                                }
                            },
                            onDragCancel = { trimRightDeltaMs = 0L },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.width(2.dp).height(14.dp).clip(RoundedCornerShape(1.dp)).background(Color.White))
            }
        }
    }
}
