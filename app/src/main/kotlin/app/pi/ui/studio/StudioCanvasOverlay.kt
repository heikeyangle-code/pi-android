package app.pi.ui.studio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.studio.editor.StudioCanvasAnnotation
import app.pi.bridge.studio.editor.StudioOverlayRect
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.i18n.tr
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CanvasHandle {
    None,
    Move,
    Rotate,
    ResizeTL,
    ResizeT,
    ResizeTR,
    ResizeR,
    ResizeBR,
    ResizeB,
    ResizeBL,
    ResizeL,
}

/**
 * Native 120Hz Compose Canvas overlay sitting 1:1 over the logical-aspect [StudioPreviewStage].
 *
 * Two crisp interaction modes:
 *  1. **Direct Manipulation Mode** (`!annotationMode`):
 *     - Tap any element -> official `__hfHitTestAt` transparent-PNG selection + `#4BA3D2` box,
 *       8 resize handles, top rotate handle, magnetic center snapping, and floating upstream-style
 *       Element Quick Bar (`编辑` / `样式` / `✨ 问 AI` / `微调` / `删除`).
 *     - Double-tap text element -> instant inline text edit dialog.
 *     - 4-edge crop mask inset mode & touch motion-path recording.
 *  2. **Visual AI Annotation Mode** (`annotationMode == true`):
 *     - Tap anywhere -> drops numbered coral pin `①`, `②`, `③` (auto-resolves DOM element under pin).
 *     - Drag anywhere -> draws dashed coral region callout box `[①]` covering that exact area.
 *     - Tap an existing pin -> selects it & seeks to its timestamp for editing its note.
 */
@Composable
internal fun StudioCanvasOverlay(
    composition: StudioParsedComposition,
    selectedClip: StudioTimelineClip?,
    overlay: StudioOverlayRect?,
    playheadMs: Long,
    cropMaskMode: Boolean,
    recordingMotionPath: Boolean,
    annotationMode: Boolean = false,
    annotations: List<StudioCanvasAnnotation> = emptyList(),
    activeAnnotationId: String? = null,
    onTapHitTest: (normX: Float, normY: Float) -> Unit,
    onAddAnnotation: (leftNorm: Float, topNorm: Float, widthNorm: Float, heightNorm: Float, isBox: Boolean) -> Unit = { _, _, _, _, _ -> },
    onSelectAnnotation: (String?) -> Unit = {},
    onAskAiForSelected: () -> Unit = {},
    onOpenStyleForSelected: () -> Unit = {},
    onDeleteSelected: () -> Unit = {},
    onPreviewOffset: (hfId: String, domId: String, dxPx: Float, dyPx: Float, sx: Float, sy: Float, rotDeg: Float, clear: Boolean) -> Unit,
    onCommitTransform: (StudioOverlayRect, dxPx: Float, dyPx: Float, newW: Float?, newH: Float?, newAngle: Float?) -> Unit,
    onCommitTextEdit: (hfId: String, domId: String, newText: String) -> Unit,
    onCommitCropInset: (hfId: String, domId: String, topPct: Int, rightPct: Int, bottomPct: Int, leftPct: Int) -> Unit,
    onCommitMotionPath: (StudioTimelineClip, startSec: Double, durationSec: Double, samples: List<Pair<Double, Pair<Float, Float>>>) -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    var activeHandle by remember { mutableStateOf(CanvasHandle.None) }
    var dragDxPx by remember { mutableFloatStateOf(0f) }
    var dragDyPx by remember { mutableFloatStateOf(0f) }
    var dragScaleX by remember { mutableFloatStateOf(1f) }
    var dragScaleY by remember { mutableFloatStateOf(1f) }
    var dragRotDelta by remember { mutableFloatStateOf(0f) }
    var fingerPos by remember { mutableStateOf(Offset.Zero) }
    var snappedCenterX by remember { mutableStateOf(false) }
    var snappedCenterY by remember { mutableStateOf(false) }
    var showNudgePad by remember(overlay?.hfId) { mutableStateOf(false) }

    // Live drag-box state in Visual Annotation Mode
    var annDragStart by remember { mutableStateOf<Offset?>(null) }
    var annDragCurrent by remember { mutableStateOf<Offset?>(null) }

    // Inline text editor dialog state
    var editingTextTarget by remember { mutableStateOf<StudioOverlayRect?>(null) }
    var editingTextDraft by remember { mutableStateOf("") }

    // 4-edge crop mask state (percentages 0..45)
    var cropTopPct by remember(overlay?.hfId, cropMaskMode) { mutableIntStateOf(0) }
    var cropRightPct by remember(overlay?.hfId, cropMaskMode) { mutableIntStateOf(0) }
    var cropBottomPct by remember(overlay?.hfId, cropMaskMode) { mutableIntStateOf(0) }
    var cropLeftPct by remember(overlay?.hfId, cropMaskMode) { mutableIntStateOf(0) }

    // Touch motion path recording points
    val recordedScreenPts = remember { mutableStateListOf<Offset>() }
    val recordedLogicalSamples = remember { ArrayList<Pair<Double, Pair<Float, Float>>>() }
    var recordStartWallMs by remember { mutableStateOf(0L) }
    var recordStartPlayheadSec by remember { mutableStateOf(0.0) }

    val handleHitRadiusPx = with(density) { 20.dp.toPx() }
    val rotateStemPx = with(density) { 26.dp.toPx() }
    val pinTapRadiusPx = with(density) { 20.dp.toPx() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (annotationMode) Modifier.border(1.5.dp, StudioPalette.Annotation.copy(alpha = 0.85f), RoundedCornerShape(6.dp))
                else Modifier,
            )
            .onSizeChanged { boxSize = it }
            .pointerInput(overlay, boxSize, recordingMotionPath, annotationMode, annotations) {
                detectTapGestures(
                    onTap = { pos ->
                        if (recordingMotionPath || boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
                        if (annotationMode) {
                            // If tapping an existing pin badge, select it; otherwise drop a new numbered pin
                            val hitPin = annotations.firstOrNull { a ->
                                val px = a.leftNorm * boxSize.width
                                val py = a.topNorm * boxSize.height
                                hypot(pos.x - px, pos.y - py) <= pinTapRadiusPx
                            }
                            if (hitPin != null) {
                                onSelectAnnotation(hitPin.id)
                            } else {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onAddAnnotation(
                                    pos.x / boxSize.width.toFloat(),
                                    pos.y / boxSize.height.toFloat(),
                                    0f,
                                    0f,
                                    false,
                                )
                            }
                            return@detectTapGestures
                        }
                        onTapHitTest(pos.x / boxSize.width.toFloat(), pos.y / boxSize.height.toFloat())
                    },
                    onDoubleTap = { pos ->
                        if (annotationMode || recordingMotionPath || boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
                        val cur = overlay
                        if (cur != null && cur.hfId.isNotBlank()) {
                            editingTextDraft = cur.textContent
                            editingTextTarget = cur
                        } else {
                            onTapHitTest(pos.x / boxSize.width.toFloat(), pos.y / boxSize.height.toFloat())
                        }
                    },
                )
            }
            .pointerInput(overlay, selectedClip, boxSize, cropMaskMode, recordingMotionPath, annotationMode) {
                detectDragGestures(
                    onDragStart = { startPos ->
                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectDragGestures
                        fingerPos = startPos
                        if (annotationMode) {
                            annDragStart = startPos
                            annDragCurrent = startPos
                            return@detectDragGestures
                        }
                        if (recordingMotionPath && selectedClip != null) {
                            onDraggingChanged(true)
                            recordedScreenPts.clear()
                            recordedLogicalSamples.clear()
                            recordedScreenPts.add(startPos)
                            recordStartWallMs = System.currentTimeMillis()
                            recordStartPlayheadSec = playheadMs / 1000.0
                            recordedLogicalSamples.add(0.0 to (0f to 0f))
                            return@detectDragGestures
                        }

                        val ov = overlay ?: return@detectDragGestures
                        val left = ov.leftNorm * boxSize.width
                        val top = ov.topNorm * boxSize.height
                        val w = ov.widthNorm * boxSize.width
                        val h = ov.heightNorm * boxSize.height
                        val right = left + w
                        val bottom = top + h
                        val cx = left + w * 0.5f
                        val cy = top + h * 0.5f

                        val handles = listOf(
                            CanvasHandle.Rotate to Offset(cx, top - rotateStemPx),
                            CanvasHandle.ResizeTL to Offset(left, top),
                            CanvasHandle.ResizeT to Offset(cx, top),
                            CanvasHandle.ResizeTR to Offset(right, top),
                            CanvasHandle.ResizeR to Offset(right, cy),
                            CanvasHandle.ResizeBR to Offset(right, bottom),
                            CanvasHandle.ResizeB to Offset(cx, bottom),
                            CanvasHandle.ResizeBL to Offset(left, bottom),
                            CanvasHandle.ResizeL to Offset(left, cy),
                        )
                        val hit = handles.firstOrNull { (_, pt) ->
                            hypot(startPos.x - pt.x, startPos.y - pt.y) <= handleHitRadiusPx
                        }?.first
                        activeHandle = hit ?: CanvasHandle.Move
                        dragDxPx = 0f
                        dragDyPx = 0f
                        dragScaleX = 1f
                        dragScaleY = 1f
                        dragRotDelta = 0f
                        snappedCenterX = false
                        snappedCenterY = false
                        onDraggingChanged(true)
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectDragGestures
                        fingerPos = change.position
                        if (annotationMode) {
                            annDragCurrent = change.position
                            return@detectDragGestures
                        }
                        val scaleToLogicalX = composition.width.toFloat() / boxSize.width.toFloat()
                        val scaleToLogicalY = composition.height.toFloat() / boxSize.height.toFloat()

                        if (recordingMotionPath && selectedClip != null) {
                            recordedScreenPts.add(change.position)
                            val origin = recordedScreenPts.first()
                            val elapsedSec = ((System.currentTimeMillis() - recordStartWallMs) / 1000.0).coerceAtLeast(0.01)
                            val lx = (change.position.x - origin.x) * scaleToLogicalX
                            val ly = (change.position.y - origin.y) * scaleToLogicalY
                            recordedLogicalSamples.add(elapsedSec to (lx to ly))
                            onPreviewOffset(selectedClip.hfId, selectedClip.domId, lx, ly, 1f, 1f, 0f, false)
                            return@detectDragGestures
                        }

                        val ov = overlay ?: return@detectDragGestures
                        val boxW = (ov.widthNorm * boxSize.width).coerceAtLeast(24f)
                        val boxH = (ov.heightNorm * boxSize.height).coerceAtLeast(24f)

                        if (cropMaskMode) {
                            when (activeHandle) {
                                CanvasHandle.ResizeT, CanvasHandle.ResizeTL, CanvasHandle.ResizeTR ->
                                    cropTopPct = (cropTopPct + (dragAmount.y / boxH * 100f).roundToInt()).coerceIn(0, 45)
                                CanvasHandle.ResizeB, CanvasHandle.ResizeBL, CanvasHandle.ResizeBR ->
                                    cropBottomPct = (cropBottomPct - (dragAmount.y / boxH * 100f).roundToInt()).coerceIn(0, 45)
                                CanvasHandle.ResizeL ->
                                    cropLeftPct = (cropLeftPct + (dragAmount.x / boxW * 100f).roundToInt()).coerceIn(0, 45)
                                CanvasHandle.ResizeR ->
                                    cropRightPct = (cropRightPct - (dragAmount.x / boxW * 100f).roundToInt()).coerceIn(0, 45)
                                else -> Unit
                            }
                            return@detectDragGestures
                        }

                        when (activeHandle) {
                            CanvasHandle.Move -> {
                                var nextDx = dragDxPx + dragAmount.x * scaleToLogicalX
                                var nextDy = dragDyPx + dragAmount.y * scaleToLogicalY
                                val centerLogX = (ov.leftNorm + ov.widthNorm * 0.5f) * composition.width + nextDx
                                val centerLogY = (ov.topNorm + ov.heightNorm * 0.5f) * composition.height + nextDy
                                val snapX = abs(centerLogX - composition.width * 0.5f) <= 14f
                                val snapY = abs(centerLogY - composition.height * 0.5f) <= 14f
                                if (snapX) {
                                    if (!snappedCenterX) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    nextDx = composition.width * 0.5f - (ov.leftNorm + ov.widthNorm * 0.5f) * composition.width
                                }
                                if (snapY) {
                                    if (!snappedCenterY) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    nextDy = composition.height * 0.5f - (ov.topNorm + ov.heightNorm * 0.5f) * composition.height
                                }
                                snappedCenterX = snapX
                                snappedCenterY = snapY
                                dragDxPx = nextDx
                                dragDyPx = nextDy
                            }
                            CanvasHandle.ResizeBR, CanvasHandle.ResizeTR, CanvasHandle.ResizeBL, CanvasHandle.ResizeTL -> {
                                val signX = if (activeHandle == CanvasHandle.ResizeTL || activeHandle == CanvasHandle.ResizeBL) -1f else 1f
                                val signY = if (activeHandle == CanvasHandle.ResizeTL || activeHandle == CanvasHandle.ResizeTR) -1f else 1f
                                val ds = ((dragAmount.x * signX) / boxW + (dragAmount.y * signY) / boxH) * 0.5f
                                val nextS = (dragScaleX + ds).coerceIn(0.15f, 5f)
                                dragScaleX = nextS
                                dragScaleY = nextS
                            }
                            CanvasHandle.ResizeR, CanvasHandle.ResizeL -> {
                                val sign = if (activeHandle == CanvasHandle.ResizeL) -1f else 1f
                                dragScaleX = (dragScaleX + (dragAmount.x * sign) / boxW).coerceIn(0.15f, 5f)
                            }
                            CanvasHandle.ResizeB, CanvasHandle.ResizeT -> {
                                val sign = if (activeHandle == CanvasHandle.ResizeT) -1f else 1f
                                dragScaleY = (dragScaleY + (dragAmount.y * sign) / boxH).coerceIn(0.15f, 5f)
                            }
                            CanvasHandle.Rotate -> {
                                val cx = (ov.leftNorm + ov.widthNorm * 0.5f) * boxSize.width
                                val cy = (ov.topNorm + ov.heightNorm * 0.5f) * boxSize.height
                                val prevPt = change.position - dragAmount
                                val a0 = atan2((prevPt.y - cy).toDouble(), (prevPt.x - cx).toDouble())
                                val a1 = atan2((change.position.y - cy).toDouble(), (change.position.x - cx).toDouble())
                                val dDeg = Math.toDegrees(a1 - a0).toFloat()
                                var nextRot = dragRotDelta + dDeg
                                val total = ov.angleDeg + nextRot
                                val snappedTotal = (total / 15f).roundToInt() * 15f
                                if (abs(total - snappedTotal) < 3.5f) nextRot = snappedTotal - ov.angleDeg
                                dragRotDelta = nextRot
                            }
                            CanvasHandle.None -> Unit
                        }
                        onPreviewOffset(ov.hfId, ov.domId, dragDxPx, dragDyPx, dragScaleX, dragScaleY, dragRotDelta, false)
                    },
                    onDragEnd = {
                        if (annotationMode) {
                            val s = annDragStart
                            val e = annDragCurrent
                            annDragStart = null
                            annDragCurrent = null
                            if (s != null && e != null && boxSize.width > 0 && boxSize.height > 0) {
                                val dist = hypot(e.x - s.x, e.y - s.y)
                                val minBoxPx = with(density) { 18.dp.toPx() }
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (dist >= minBoxPx) {
                                    val l = min(s.x, e.x) / boxSize.width.toFloat()
                                    val t = min(s.y, e.y) / boxSize.height.toFloat()
                                    val w = abs(e.x - s.x) / boxSize.width.toFloat()
                                    val h = abs(e.y - s.y) / boxSize.height.toFloat()
                                    onAddAnnotation(l, t, w, h, true)
                                } else {
                                    onAddAnnotation(s.x / boxSize.width.toFloat(), s.y / boxSize.height.toFloat(), 0f, 0f, false)
                                }
                            }
                            return@detectDragGestures
                        }
                        onDraggingChanged(false)
                        if (recordingMotionPath && selectedClip != null) {
                            onPreviewOffset(selectedClip.hfId, selectedClip.domId, 0f, 0f, 1f, 1f, 0f, true)
                            val durSec = ((System.currentTimeMillis() - recordStartWallMs) / 1000.0).coerceAtLeast(0.3)
                            if (recordedLogicalSamples.size >= 2) {
                                onCommitMotionPath(selectedClip, recordStartPlayheadSec, durSec, recordedLogicalSamples.toList())
                            }
                            recordedScreenPts.clear()
                            recordedLogicalSamples.clear()
                            return@detectDragGestures
                        }
                        val ov = overlay
                        val handle = activeHandle
                        activeHandle = CanvasHandle.None
                        snappedCenterX = false
                        snappedCenterY = false
                        if (ov != null) {
                            onPreviewOffset(ov.hfId, ov.domId, 0f, 0f, 1f, 1f, 0f, true)
                            if (cropMaskMode) {
                                onCommitCropInset(ov.hfId, ov.domId, cropTopPct, cropRightPct, cropBottomPct, cropLeftPct)
                            } else if (handle != CanvasHandle.None) {
                                val newW = if (abs(dragScaleX - 1f) > 0.01f) ov.widthNorm * composition.width * dragScaleX else null
                                val newH = if (abs(dragScaleY - 1f) > 0.01f) ov.heightNorm * composition.height * dragScaleY else null
                                val newAngle = if (abs(dragRotDelta) > 0.2f) ov.angleDeg + dragRotDelta else null
                                onCommitTransform(ov, dragDxPx, dragDyPx, newW, newH, newAngle)
                            }
                        }
                        dragDxPx = 0f; dragDyPx = 0f; dragScaleX = 1f; dragScaleY = 1f; dragRotDelta = 0f
                    },
                    onDragCancel = {
                        annDragStart = null
                        annDragCurrent = null
                        onDraggingChanged(false)
                        activeHandle = CanvasHandle.None
                        overlay?.let { onPreviewOffset(it.hfId, it.domId, 0f, 0f, 1f, 1f, 0f, true) }
                        dragDxPx = 0f; dragDyPx = 0f; dragScaleX = 1f; dragScaleY = 1f; dragRotDelta = 0f
                    },
                )
            },
    ) {
        // ---- 120Hz Vector Overlay Canvas (Selection Box, Handles, Motion Path, Visual Annotations) ----
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Magnetic center snap guide lines
            if (snappedCenterX) {
                drawLine(StudioPalette.Annotation, Offset(size.width * 0.5f, 0f), Offset(size.width * 0.5f, size.height), 1.dp.toPx())
            }
            if (snappedCenterY) {
                drawLine(StudioPalette.Annotation, Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 1.dp.toPx())
            }

            // Motion path preview trail
            if (recordingMotionPath && recordedScreenPts.size >= 2) {
                val path = Path().apply {
                    moveTo(recordedScreenPts.first().x, recordedScreenPts.first().y)
                    for (i in 1 until recordedScreenPts.size) lineTo(recordedScreenPts[i].x, recordedScreenPts[i].y)
                }
                drawPath(path, color = StudioPalette.Warning, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
            }

            // Selected element bounding box + 8 handles + rotate stem (hidden during annotation mode)
            if (overlay != null && !recordingMotionPath && !annotationMode) {
                val dxScreen = dragDxPx / composition.width.toFloat() * size.width
                val dyScreen = dragDyPx / composition.height.toFloat() * size.height
                val baseW = overlay.widthNorm * size.width
                val baseH = overlay.heightNorm * size.height
                val w = (baseW * dragScaleX).coerceAtLeast(10f)
                val h = (baseH * dragScaleY).coerceAtLeast(10f)
                val cx = (overlay.leftNorm * size.width + baseW * 0.5f) + dxScreen
                val cy = (overlay.topNorm * size.height + baseH * 0.5f) + dyScreen
                val left = cx - w * 0.5f
                val top = cy - h * 0.5f
                val right = cx + w * 0.5f
                val bottom = cy + h * 0.5f

                val boxColor = if (cropMaskMode) StudioPalette.Warning else StudioPalette.Selection
                drawRect(
                    color = boxColor,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        pathEffect = if (cropMaskMode) PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f) else null,
                    ),
                )

                val handleR = 4.2.dp.toPx()
                val pts = listOf(
                    Offset(left, top), Offset(cx, top), Offset(right, top),
                    Offset(right, cy), Offset(right, bottom), Offset(cx, bottom),
                    Offset(left, bottom), Offset(left, cy),
                )
                for (pt in pts) {
                    drawCircle(color = Color.White, radius = handleR, center = pt)
                    drawCircle(color = boxColor, radius = handleR, center = pt, style = Stroke(width = 1.5.dp.toPx()))
                }
                if (!cropMaskMode) {
                    val rotTop = Offset(cx, (top - rotateStemPx).coerceAtLeast(8f))
                    drawLine(boxColor, Offset(cx, top), rotTop, 1.25.dp.toPx())
                    drawCircle(color = Color.White, radius = 5.dp.toPx(), center = rotTop)
                    drawCircle(color = boxColor, radius = 5.dp.toPx(), center = rotTop, style = Stroke(width = 1.5.dp.toPx()))
                }
            }

            // Visual Canvas Annotations (boxes rendered in Canvas; numbered pin badges rendered as crisp Compose circles below)
            val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f)
            for (ann in annotations) {
                if (!ann.isBox) continue
                val isActive = ann.id == activeAnnotationId
                val alpha = if (isActive || abs(ann.timeMs - playheadMs) <= 250L) 1f else 0.45f
                val tl = Offset(ann.leftNorm * size.width, ann.topNorm * size.height)
                val sz = Size(ann.widthNorm * size.width, ann.heightNorm * size.height)
                drawRoundRect(
                    color = StudioPalette.Annotation.copy(alpha = 0.14f * alpha),
                    topLeft = tl,
                    size = sz,
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                )
                drawRoundRect(
                    color = StudioPalette.Annotation.copy(alpha = alpha),
                    topLeft = tl,
                    size = sz,
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                    style = Stroke(width = if (isActive) 2.2.dp.toPx() else 1.5.dp.toPx(), pathEffect = dash),
                )
            }

            // Live drag region box preview while finger is drawing
            val ds = annDragStart
            val dc = annDragCurrent
            if (annotationMode && ds != null && dc != null) {
                val tl = Offset(min(ds.x, dc.x), min(ds.y, dc.y))
                val sz = Size(abs(dc.x - ds.x), abs(dc.y - ds.y))
                drawRoundRect(
                    color = StudioPalette.Annotation.copy(alpha = 0.18f),
                    topLeft = tl,
                    size = sz,
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                )
                drawRoundRect(
                    color = StudioPalette.Annotation,
                    topLeft = tl,
                    size = sz,
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                    style = Stroke(width = 2.dp.toPx(), pathEffect = dash),
                )
            }
        }

        // Crisp numbered coral pin badges ① ② ③ for Visual AI Annotations
        if (boxSize.width > 0 && boxSize.height > 0 && annotations.isNotEmpty()) {
            val badgeHalfPx = with(density) { 12.dp.toPx() }
            for (ann in annotations) {
                val isActive = ann.id == activeAnnotationId
                val nearPlayhead = abs(ann.timeMs - playheadMs) <= 250L
                val px = (ann.leftNorm * boxSize.width - badgeHalfPx).roundToInt()
                    .coerceIn(0, max(0, boxSize.width - (badgeHalfPx * 2f).roundToInt()))
                val py = (ann.topNorm * boxSize.height - badgeHalfPx).roundToInt()
                    .coerceIn(0, max(0, boxSize.height - (badgeHalfPx * 2f).roundToInt()))
                Box(
                    modifier = Modifier
                        .offset { IntOffset(px, py) }
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(
                            if (isActive) StudioPalette.Annotation
                            else StudioPalette.Annotation.copy(alpha = if (nearPlayhead) 0.88f else 0.50f),
                        )
                        .border(
                            width = if (isActive) 2.dp else 1.25.dp,
                            color = Color.White,
                            shape = CircleShape,
                        )
                        .clickable { onSelectAnnotation(ann.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = ann.number.toString(),
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    )
                }
            }
        }

        // Anti-occlusion floating coordinate readout while dragging
        if (activeHandle != CanvasHandle.None && overlay != null && boxSize.width > 0 && !annotationMode) {
            val xVal = ((overlay.leftNorm * composition.width) + dragDxPx).roundToInt()
            val yVal = ((overlay.topNorm * composition.height) + dragDyPx).roundToInt()
            val scalePct = (dragScaleX * 100f).roundToInt()
            val angle = (overlay.angleDeg + dragRotDelta)
            val label = if (cropMaskMode) {
                "T:$cropTopPct% R:$cropRightPct% B:$cropBottomPct% L:$cropLeftPct%"
            } else {
                String.format(Locale.US, "X:%d  Y:%d  %d%%  %.1f°", xVal, yVal, scalePct, angle)
            }
            val pillOffsetY = with(density) { (fingerPos.y - 52.dp.toPx()).roundToInt().coerceAtLeast(8) }
            val pillOffsetX = with(density) { (fingerPos.x - 86.dp.toPx()).roundToInt().coerceIn(8, (boxSize.width - 172.dp.toPx().toInt()).coerceAtLeast(8)) }
            Surface(
                modifier = Modifier.offset { IntOffset(pillOffsetX, pillOffsetY) },
                shape = RoundedCornerShape(999.dp),
                color = StudioPalette.Surface.copy(alpha = 0.94f),
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = label,
                    color = StudioPalette.TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // Annotation Mode compact guide pill at top of frame
        if (annotationMode) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp),
                shape = RoundedCornerShape(999.dp),
                color = StudioPalette.Annotation.copy(alpha = 0.92f),
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = tr("点击落标点 · 拖动框选区域", "Tap to pin · Drag to box region"),
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }

        // Recording motion path indicator pill
        if (recordingMotionPath) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp),
                shape = RoundedCornerShape(999.dp),
                color = StudioPalette.Danger.copy(alpha = 0.92f),
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = tr("按住并拖动元素录制路径", "Press & drag element to record path"),
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }

        // Upstream-style floating Selected Element Quick Action Pill (replaces stray `1px ⊹`!)
        if (overlay != null && !recordingMotionPath && !annotationMode && activeHandle == CanvasHandle.None) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp),
                shape = RoundedCornerShape(999.dp),
                color = StudioPalette.Surface.copy(alpha = 0.94f),
                tonalElevation = 0.dp,
                shadowElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier
                        .border(0.75.dp, StudioPalette.BorderStrong, RoundedCornerShape(999.dp))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (showNudgePad) {
                        QuickPillChip("←") { onCommitTransform(overlay, -1f, 0f, null, null, null) }
                        QuickPillChip("↑") { onCommitTransform(overlay, 0f, -1f, null, null, null) }
                        QuickPillChip("↓") { onCommitTransform(overlay, 0f, 1f, null, null, null) }
                        QuickPillChip("→") { onCommitTransform(overlay, 1f, 0f, null, null, null) }
                        QuickPillChip(tr("完成", "Done"), accent = true) { showNudgePad = false }
                    } else {
                        if (overlay.textContent.isNotBlank()) {
                            QuickPillChip(tr("改字", "Text")) {
                                editingTextDraft = overlay.textContent
                                editingTextTarget = overlay
                            }
                        }
                        QuickPillChip(tr("样式", "Style"), onClick = onOpenStyleForSelected)
                        QuickPillChip(tr("✨ 问AI", "✨ Ask AI"), accent = true, onClick = onAskAiForSelected)
                        QuickPillChip("1px") { showNudgePad = true }
                        QuickPillChip(tr("删", "Del"), danger = true, onClick = onDeleteSelected)
                    }
                }
            }
        }
    }

    // Inline text editor dialog
    val editTarget = editingTextTarget
    if (editTarget != null) {
        AlertDialog(
            onDismissRequest = { editingTextTarget = null },
            containerColor = StudioPalette.SurfaceRaised,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = tr("编辑文字内容", "Edit Text"),
                    color = StudioPalette.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                OutlinedTextField(
                    value = editingTextDraft,
                    onValueChange = { editingTextDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5,
                    placeholder = { Text(tr("输入文字", "Enter text"), color = StudioPalette.TextMuted) },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onCommitTextEdit(editTarget.hfId, editTarget.domId, editingTextDraft)
                        editingTextTarget = null
                    },
                ) {
                    Text(tr("应用", "Apply"), color = StudioPalette.Accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTextTarget = null }) {
                    Text(tr("取消", "Cancel"), color = StudioPalette.TextMuted)
                }
            },
        )
    }
}

@Composable
private fun QuickPillChip(
    label: String,
    accent: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        accent -> StudioPalette.Accent.copy(alpha = 0.18f)
        danger -> StudioPalette.Danger.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val fg = when {
        accent -> StudioPalette.Accent
        danger -> StudioPalette.Danger
        else -> StudioPalette.TextPrimary
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}
