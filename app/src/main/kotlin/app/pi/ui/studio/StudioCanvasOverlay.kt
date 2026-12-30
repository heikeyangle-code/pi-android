package app.pi.ui.studio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.geometry.Offset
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
import app.pi.bridge.studio.editor.StudioOverlayRect
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.i18n.tr
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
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
 * Native 120Hz Compose Canvas overlay sitting directly over [StudioPreviewStage].
 *
 * Implements:
 *  - Tap hit-test (`__piEditorHitTest`), double-tap inline text editing
 *  - Single-finger drag move with magnetic center snapping + graded haptics
 *  - Real 8-way resize handles + top rotate handle (with 15° snap)
 *  - 4-edge mask inset crop mode
 *  - Touch motion path recording (captures timed `(x, y)` gesture path for upstream RDP + velocity ease fitter)
 *  - Anti-occlusion floating coordinate readout pill (48dp above finger) + toggleable 1px D-pad micro-nudge
 */
@Composable
internal fun StudioCanvasOverlay(
    composition: StudioParsedComposition,
    selectedClip: StudioTimelineClip?,
    overlay: StudioOverlayRect?,
    playheadMs: Long,
    cropMaskMode: Boolean,
    recordingMotionPath: Boolean,
    onTapHitTest: (normX: Float, normY: Float) -> Unit,
    onPreviewOffset: (hfId: String, domId: String, dxPx: Float, dyPx: Float, sx: Float, sy: Float, rotDeg: Float, clear: Boolean) -> Unit,
    onCommitTransform: (StudioOverlayRect, dxPx: Float, dyPx: Float, newW: Float?, newH: Float?, newAngle: Float?) -> Unit,
    onCommitTextEdit: (hfId: String, domId: String, newText: String) -> Unit,
    onCommitCropInset: (hfId: String, domId: String, topPct: Int, rightPct: Int, bottomPct: Int, leftPct: Int) -> Unit,
    onCommitMotionPath: (StudioTimelineClip, startSec: Double, durationSec: Double, samples: List<Pair<Double, Pair<Float, Float>>>) -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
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
    var showNudgePad by remember { mutableStateOf(false) }

    // Inline double-tap text editor dialog state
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

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(overlay, boxSize, recordingMotionPath) {
                detectTapGestures(
                    onTap = { pos ->
                        if (recordingMotionPath || boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
                        onTapHitTest(pos.x / boxSize.width.toFloat(), pos.y / boxSize.height.toFloat())
                    },
                    onDoubleTap = { pos ->
                        if (recordingMotionPath || boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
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
            .pointerInput(overlay, selectedClip, boxSize, cropMaskMode, recordingMotionPath) {
                detectDragGestures(
                    onDragStart = { startPos ->
                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectDragGestures
                        fingerPos = startPos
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
                                // Center-line magnetic snap (within 14 logical px)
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
                            CanvasHandle.Rotate -> {
                                val cx = (ov.leftNorm + ov.widthNorm * 0.5f) * boxSize.width
                                val cy = (ov.topNorm + ov.heightNorm * 0.5f) * boxSize.height
                                val rawDeg = (atan2(change.position.y - cy, change.position.x - cx) * 180.0 / Math.PI).toFloat() + 90f
                                val snapped = (rawDeg / 15f).roundToInt() * 15f
                                val finalDeg = if (abs(rawDeg - snapped) < 3.5f) snapped else rawDeg
                                dragRotDelta = finalDeg - ov.angleDeg
                            }
                            CanvasHandle.ResizeR -> dragScaleX = ((boxW * dragScaleX + dragAmount.x) / boxW).coerceIn(0.15f, 4f)
                            CanvasHandle.ResizeL -> dragScaleX = ((boxW * dragScaleX - dragAmount.x) / boxW).coerceIn(0.15f, 4f)
                            CanvasHandle.ResizeB -> dragScaleY = ((boxH * dragScaleY + dragAmount.y) / boxH).coerceIn(0.15f, 4f)
                            CanvasHandle.ResizeT -> dragScaleY = ((boxH * dragScaleY - dragAmount.y) / boxH).coerceIn(0.15f, 4f)
                            CanvasHandle.ResizeBR, CanvasHandle.ResizeTR, CanvasHandle.ResizeBL, CanvasHandle.ResizeTL -> {
                                val signX = if (activeHandle == CanvasHandle.ResizeBL || activeHandle == CanvasHandle.ResizeTL) -1f else 1f
                                val signY = if (activeHandle == CanvasHandle.ResizeTR || activeHandle == CanvasHandle.ResizeTL) -1f else 1f
                                val delta = ((dragAmount.x * signX) / boxW + (dragAmount.y * signY) / boxH) * 0.5f
                                val nextS = (dragScaleX + delta).coerceIn(0.15f, 4f)
                                dragScaleX = nextS
                                dragScaleY = nextS
                            }
                            CanvasHandle.None -> Unit
                        }
                        onPreviewOffset(ov.hfId, ov.domId, dragDxPx, dragDyPx, dragScaleX, dragScaleY, dragRotDelta, false)
                    },
                    onDragEnd = {
                        onDraggingChanged(false)
                        if (recordingMotionPath && selectedClip != null) {
                            onPreviewOffset(selectedClip.hfId, selectedClip.domId, 0f, 0f, 1f, 1f, 0f, true)
                            val totalSec = ((System.currentTimeMillis() - recordStartWallMs) / 1000.0).coerceAtLeast(0.25)
                            if (recordedLogicalSamples.size >= 2) {
                                onCommitMotionPath(selectedClip, recordStartPlayheadSec, totalSec, recordedLogicalSamples.toList())
                            }
                            recordedScreenPts.clear()
                            recordedLogicalSamples.clear()
                            return@detectDragGestures
                        }

                        val ov = overlay
                        if (ov != null) {
                            if (cropMaskMode) {
                                onCommitCropInset(ov.hfId, ov.domId, cropTopPct, cropRightPct, cropBottomPct, cropLeftPct)
                            } else if (activeHandle != CanvasHandle.None) {
                                onPreviewOffset(ov.hfId, ov.domId, 0f, 0f, 1f, 1f, 0f, true)
                                val newW = if (abs(dragScaleX - 1f) > 0.01f) ov.widthNorm * composition.width * dragScaleX else null
                                val newH = if (abs(dragScaleY - 1f) > 0.01f) ov.heightNorm * composition.height * dragScaleY else null
                                val newAng = if (abs(dragRotDelta) > 0.1f) ov.angleDeg + dragRotDelta else null
                                onCommitTransform(ov, dragDxPx, dragDyPx, newW, newH, newAng)
                            }
                        }
                        activeHandle = CanvasHandle.None
                        dragDxPx = 0f
                        dragDyPx = 0f
                        dragScaleX = 1f
                        dragScaleY = 1f
                        dragRotDelta = 0f
                        snappedCenterX = false
                        snappedCenterY = false
                    },
                    onDragCancel = {
                        onDraggingChanged(false)
                        overlay?.let { onPreviewOffset(it.hfId, it.domId, 0f, 0f, 1f, 1f, 0f, true) }
                        activeHandle = CanvasHandle.None
                        recordedScreenPts.clear()
                    },
                )
            },
    ) {
        // 120Hz Selection Box + 8 Handles + Rotate Stem + Snap Guides + Motion Path Curve
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            // Center magnetic snap guides
            if (snappedCenterX) {
                drawLine(
                    color = Color(0xFF38BDF8),
                    start = Offset(w * 0.5f, 0f),
                    end = Offset(w * 0.5f, h),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            if (snappedCenterY) {
                drawLine(
                    color = Color(0xFF38BDF8),
                    start = Offset(0f, h * 0.5f),
                    end = Offset(w, h * 0.5f),
                    strokeWidth = 1.dp.toPx(),
                )
            }

            // Live touch motion path trail
            if (recordingMotionPath && recordedScreenPts.size >= 2) {
                val path = Path().apply {
                    moveTo(recordedScreenPts[0].x, recordedScreenPts[0].y)
                    for (i in 1 until recordedScreenPts.size) {
                        lineTo(recordedScreenPts[i].x, recordedScreenPts[i].y)
                    }
                }
                drawPath(
                    path = path,
                    color = Color(0xFF38BDF8),
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            val ov = overlay ?: return@Canvas
            val strokeColor = if (cropMaskMode) Color(0xFFF59E0B) else Color(0xFF38BDF8)

            // Draw rotated 4-corner polygon if available
            if (ov.cornersNorm.size == 4 && activeHandle == CanvasHandle.None && !cropMaskMode) {
                val p = Path().apply {
                    val c0 = ov.cornersNorm[0]
                    moveTo(c0.first * w, c0.second * h)
                    for (i in 1..3) {
                        val c = ov.cornersNorm[i]
                        lineTo(c.first * w, c.second * h)
                    }
                    close()
                }
                drawPath(p, color = strokeColor, style = Stroke(width = 1.5.dp.toPx()))
            }

            val dxScreen = dragDxPx / composition.width.coerceAtLeast(1) * w
            val dyScreen = dragDyPx / composition.height.coerceAtLeast(1) * h
            val boxLeft = ov.leftNorm * w + dxScreen
            val boxTop = ov.topNorm * h + dyScreen
            val boxW = (ov.widthNorm * w * dragScaleX).coerceAtLeast(16f)
            val boxH = (ov.heightNorm * h * dragScaleY).coerceAtLeast(16f)
            val boxRight = boxLeft + boxW
            val boxBottom = boxTop + boxH
            val cx = boxLeft + boxW * 0.5f
            val cy = boxTop + boxH * 0.5f

            // Axis-aligned active edit frame or crop inset frame
            if (activeHandle != CanvasHandle.None || cropMaskMode || ov.cornersNorm.size != 4) {
                drawRect(
                    color = strokeColor,
                    topLeft = Offset(boxLeft, boxTop),
                    size = androidx.compose.ui.geometry.Size(boxW, boxH),
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        pathEffect = if (cropMaskMode) PathEffect.dashPathEffect(floatArrayOf(10f, 6f)) else null,
                    ),
                )
            }

            if (cropMaskMode) {
                val cl = boxLeft + boxW * cropLeftPct / 100f
                val ct = boxTop + boxH * cropTopPct / 100f
                val cr = boxRight - boxW * cropRightPct / 100f
                val cb = boxBottom - boxH * cropBottomPct / 100f
                if (cr > cl && cb > ct) {
                    drawRect(
                        color = Color(0xFFF59E0B),
                        topLeft = Offset(cl, ct),
                        size = androidx.compose.ui.geometry.Size(cr - cl, cb - ct),
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            // 8 resize handles
            val handlePts = listOf(
                Offset(boxLeft, boxTop),
                Offset(cx, boxTop),
                Offset(boxRight, boxTop),
                Offset(boxRight, cy),
                Offset(boxRight, boxBottom),
                Offset(cx, boxBottom),
                Offset(boxLeft, boxBottom),
                Offset(boxLeft, cy),
            )
            val r = 4.5.dp.toPx()
            for (pt in handlePts) {
                drawCircle(color = Color.White, radius = r, center = pt)
                drawCircle(color = strokeColor, radius = r, center = pt, style = Stroke(width = 1.5.dp.toPx()))
            }

            // Top rotate handle
            if (!cropMaskMode) {
                val rotCenter = Offset(cx, boxTop - rotateStemPx)
                drawLine(color = strokeColor, start = Offset(cx, boxTop), end = rotCenter, strokeWidth = 1.5.dp.toPx())
                drawCircle(color = Color.White, radius = 5.dp.toPx(), center = rotCenter)
                drawCircle(color = strokeColor, radius = 5.dp.toPx(), center = rotCenter, style = Stroke(width = 1.5.dp.toPx()))
            }
        }

        // Anti-Occlusion floating readout pill (48dp above finger during active transform)
        if (activeHandle != CanvasHandle.None && overlay != null && boxSize.width > 0) {
            val xVal = (overlay.leftNorm * composition.width + dragDxPx).roundToInt()
            val yVal = (overlay.topNorm * composition.height + dragDyPx).roundToInt()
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
                color = Color(0xE6111419),
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = label,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        // Recording motion path indicator pill
        if (recordingMotionPath) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
                shape = RoundedCornerShape(999.dp),
                color = Color(0xE6DC2626),
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = tr("按住并拖动元素录制运动路径", "Press & drag element to record motion path"),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        }

        // 1px Micro-Nudge D-pad toggle & compact pad when element is selected
        if (overlay != null && !recordingMotionPath) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xCC111419),
                    tonalElevation = 0.dp,
                    modifier = Modifier.clickable { showNudgePad = !showNudgePad },
                ) {
                    Text(
                        text = if (showNudgePad) "1px ×" else "1px ⊹",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                if (showNudgePad) {
                    NudgeBtn("←") { onCommitTransform(overlay, -1f, 0f, null, null, null) }
                    NudgeBtn("↑") { onCommitTransform(overlay, 0f, -1f, null, null, null) }
                    NudgeBtn("↓") { onCommitTransform(overlay, 0f, 1f, null, null, null) }
                    NudgeBtn("→") { onCommitTransform(overlay, 1f, 0f, null, null, null) }
                }
            }
        }
    }

    // Inline double-tap text editor dialog
    val editTarget = editingTextTarget
    if (editTarget != null) {
        AlertDialog(
            onDismissRequest = { editingTextTarget = null },
            containerColor = palette.cardBg,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = tr("编辑文字内容", "Edit Text"),
                    color = palette.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                OutlinedTextField(
                    value = editingTextDraft,
                    onValueChange = { editingTextDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5,
                    placeholder = { Text(tr("输入文字", "Enter text"), color = palette.muted) },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onCommitTextEdit(editTarget.hfId, editTarget.domId, editingTextDraft)
                        editingTextTarget = null
                    },
                ) {
                    Text(tr("应用", "Apply"), color = palette.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTextTarget = null }) {
                    Text(tr("取消", "Cancel"), color = palette.muted)
                }
            },
        )
    }
}

@Composable
private fun NudgeBtn(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(Color(0xCC111419))
            .border(0.5.dp, Color.White.copy(alpha = 0.25f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}
