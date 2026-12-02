package app.pi.ui.components

import android.animation.ValueAnimator
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import app.pi.ui.theme.PiHaptics
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTactileIndication
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import kotlin.math.roundToInt

/**
 * Canonical Studio UI primitives — flat tonal geometry, 10dp buttons, 0.5dp hairlines,
 * theme-contrast ink, bespoke tactile press sheen, and semantic haptic feedback.
 */

private val STUDIO_BUTTON_SHAPE = RoundedCornerShape(10.dp)
private val STUDIO_BUTTON_HEIGHT = 42.dp
private val STUDIO_BUTTON_HEIGHT_COMPACT = 36.dp

/**
 * Tactile spring press scale read strictly inside `graphicsLayer` (zero child recomposition,
 * respects Android system animator-duration scale).
 */
@Composable
fun Modifier.piPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.96f,
    enabled: Boolean = true,
): Modifier {
    val animEnabled = ValueAnimator.areAnimatorsEnabled()
    if (!animEnabled || !enabled) return this
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = PiMotion.spatialFast(),
        label = "pi-press-scale",
    )
    return this.graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}

@Composable
fun PiPrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    compact: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val palette = PiTheme.palette
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val fill = tone ?: palette.accent
    val fg = palette.contrastOn(fill)
    val pressIndication = remember(fg) { PiTactileIndication(color = fg, veilAlpha = 0.11f, glowAlpha = 0.10f) }
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = 0.965f, enabled = enabled)
            .height(if (compact) STUDIO_BUTTON_HEIGHT_COMPACT else STUDIO_BUTTON_HEIGHT)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(STUDIO_BUTTON_SHAPE)
            .background(fill)
            .clickable(
                interactionSource = interactionSource,
                indication = pressIndication,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiHaptics.tap(haptic)
                onClick()
            }
            .padding(horizontal = if (compact) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(16.dp), tint = fg)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiSecondaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    compact: Boolean = false,
    leadingIcon: ImageVector? = null,
    containerColor: Color = PiSheetChromeMetrics.sheetControlBg,
) {
    val palette = PiTheme.palette
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = tone ?: MaterialTheme.colorScheme.onSurface
    val borderColor = if (tone != null) tone.copy(alpha = 0.42f) else palette.borderMuted.copy(alpha = 0.65f)
    val pressIndication = remember(fg) { PiTactileIndication(color = fg) }
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = 0.965f, enabled = enabled)
            .height(if (compact) STUDIO_BUTTON_HEIGHT_COMPACT else STUDIO_BUTTON_HEIGHT)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(STUDIO_BUTTON_SHAPE)
            .background(containerColor)
            .border(PiSpacing.hairlineThin, borderColor, STUDIO_BUTTON_SHAPE)
            .clickable(
                interactionSource = interactionSource,
                indication = pressIndication,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiHaptics.tap(haptic)
                onClick()
            }
            .padding(horizontal = if (compact) 12.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(16.dp), tint = fg)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiDestructiveButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
) = PiPrimaryButton(
    label = label,
    onClick = onClick,
    modifier = modifier,
    enabled = enabled,
    tone = PiTheme.palette.error,
    compact = compact,
)

@Composable
fun PiTextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    leadingIcon: ImageVector? = null,
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = tone ?: PiTheme.palette.accent
    val pressIndication = remember(fg) { PiTactileIndication(color = fg) }
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = 0.96f, enabled = enabled)
            .height(40.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(RoundedCornerShape(8.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = pressIndication,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiHaptics.tap(haptic)
                onClick()
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(15.dp), tint = fg)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiIconSquareButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    containerColor: Color = Color.Transparent,
    borderColor: Color? = null,
    size: Dp = 38.dp,
    iconSize: Dp = 18.dp,
) {
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(10.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressIndication = remember(tint) { PiTactileIndication(color = tint) }
    Box(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = 0.92f, enabled = enabled)
            .size(size)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(shape)
            .background(containerColor)
            .then(
                if (borderColor != null) Modifier.border(PiSpacing.hairlineThin, borderColor, shape)
                else Modifier,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = pressIndication,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = contentDescription,
            ) {
                PiHaptics.tap(haptic)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )
    }
}

@Composable
fun PiSheetActionBar(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * Single canonical Studio switch (`38x22dp` visual pill inside a generous `44x36dp` touch target,
 * spring-animated knob with press bloom, and semantic `ToggleOn` / `ToggleOff` haptic feedback).
 */
@Composable
fun PiSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val haptic = LocalHapticFeedback.current
    val accent = PiTheme.palette.accent
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val track by animateColorAsState(
        targetValue = if (checked) accent else MaterialTheme.colorScheme.surfaceContainerHighest,
        animationSpec = PiMotion.effectsFast(),
        label = "piSwitchTrack",
    )
    val border by animateColorAsState(
        targetValue = if (checked) accent else PiTheme.palette.borderMuted.copy(alpha = 0.72f),
        animationSpec = PiMotion.effectsFast(),
        label = "piSwitchBorder",
    )
    val knobOffset by animateDpAsState(
        targetValue = if (checked) 18.dp else 0.dp,
        animationSpec = PiMotion.spatialFast(),
        label = "piSwitchKnob",
    )
    val knobScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 1.12f else 1f,
        animationSpec = PiMotion.spatialFast(),
        label = "piSwitchKnobScale",
    )
    val knobColor = if (checked) PiTheme.palette.contrastOn(accent) else PiTheme.palette.muted
    val interactive = if (onCheckedChange != null) {
        Modifier.toggleable(
            value = checked,
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { next ->
                PiHaptics.toggle(haptic, next)
                onCheckedChange(next)
            },
        )
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .size(width = 44.dp, height = 36.dp)
            .then(interactive),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .alpha(if (enabled) 1f else 0.45f)
                .size(width = 38.dp, height = 22.dp)
                .clip(CircleShape)
                .background(track)
                .border(PiSpacing.hairlineThin, border, CircleShape)
                .padding(2.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .offset(x = knobOffset)
                    .size(16.dp)
                    .graphicsLayer {
                        scaleX = knobScale
                        scaleY = knobScale
                    }
                    .clip(CircleShape)
                    .background(knobColor),
            )
        }
    }
}

/**
 * Bespoke Studio slim-track slider (zero Material 3 `Slider`).
 * Supports linear and full-spectrum gradient tracks, spring thumb bloom while dragging,
 * and semantic `SegmentFrequentTick` haptic detents on discrete steps and endpoints.
 */
@Composable
fun PiSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    trackHeight: Dp = 4.dp,
    thumbRadius: Dp = 9.dp,
    trackBrush: Brush? = null,
    activeColor: Color = PiTheme.palette.accent,
    thumbFillColor: Color? = null,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val thumbPx = with(density) { thumbRadius.toPx() }
    val trackHeightPx = with(density) { trackHeight.toPx() }
    val start = valueRange.start
    val end = valueRange.endInclusive
    val span = (end - start).coerceAtLeast(1e-6f)
    val fraction = ((value - start) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var lastDetent by remember(steps) { mutableFloatStateOf(Float.NaN) }

    val thumbScale by animateFloatAsState(
        targetValue = if (dragging && enabled) 1.18f else 1f,
        animationSpec = PiMotion.spatialFast(),
        label = "piSliderThumbScale",
    )

    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestEnabled by rememberUpdatedState(enabled)

    fun mapOffsetToValue(x: Float): Float {
        val usable = (widthPx - thumbPx * 2f).coerceAtLeast(1f)
        val rawFrac = ((x - thumbPx) / usable).coerceIn(0f, 1f)
        val snappedFrac = if (steps > 0) {
            val segments = steps + 1
            (rawFrac * segments).roundToInt().toFloat() / segments.toFloat()
        } else {
            rawFrac
        }
        return (start + snappedFrac * span).coerceIn(start, end)
    }

    fun emitValueWithDetent(next: Float) {
        if (steps > 0) {
            if (next != lastDetent) {
                lastDetent = next
                PiHaptics.tick(haptic)
            }
        } else {
            val atEdge = next <= start + 1e-4f || next >= end - 1e-4f
            if (atEdge && next != lastDetent) {
                lastDetent = next
                PiHaptics.tick(haptic)
            } else if (!atEdge) {
                lastDetent = Float.NaN
            }
        }
        latestOnChange(next)
    }

    val inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.55f else 0.45f)
    val resolvedThumbFill = thumbFillColor ?: if (trackBrush != null) Color.White else MaterialTheme.colorScheme.onSurface
    val thumbRingColor = if (trackBrush != null) {
        if (isDark) Color.Black.copy(alpha = 0.65f) else Color.Black.copy(alpha = 0.35f)
    } else {
        palette.pageBg
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .onSizeChanged { widthPx = it.width.toFloat() }
            .pointerInput(start, end, steps) {
                detectTapGestures { offset ->
                    if (latestEnabled) {
                        emitValueWithDetent(mapOffsetToValue(offset.x))
                        latestOnFinished?.invoke()
                    }
                }
            }
            .pointerInput(start, end, steps) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        if (latestEnabled) dragging = true
                    },
                    onDragEnd = {
                        dragging = false
                        if (latestEnabled) latestOnFinished?.invoke()
                    },
                    onDragCancel = {
                        dragging = false
                        if (latestEnabled) latestOnFinished?.invoke()
                    },
                ) { change, _ ->
                    if (!latestEnabled) return@detectHorizontalDragGestures
                    change.consume()
                    emitValueWithDetent(mapOffsetToValue(change.position.x))
                }
            },
    ) {
        val cy = size.height / 2f
        val left = thumbPx
        val right = (size.width - thumbPx).coerceAtLeast(left)
        val trackW = (right - left).coerceAtLeast(1f)
        val corner = CornerRadius(trackHeightPx / 2f, trackHeightPx / 2f)
        val top = cy - trackHeightPx / 2f

        if (trackBrush != null) {
            drawRoundRect(
                brush = trackBrush,
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = palette.borderMuted.copy(alpha = 0.45f),
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
                style = Stroke(width = 0.5.dp.toPx()),
            )
        } else {
            drawRoundRect(
                color = inactiveTrackColor,
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
            )
            val activeW = (trackW * fraction).coerceAtLeast(0f)
            if (activeW > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(left, top),
                    size = Size(activeW, trackHeightPx),
                    cornerRadius = corner,
                )
            }
        }

        val cx = left + trackW * fraction
        val drawnRadius = thumbPx * thumbScale
        drawCircle(
            color = resolvedThumbFill,
            radius = drawnRadius,
            center = Offset(cx, cy),
        )
        drawCircle(
            color = thumbRingColor,
            radius = drawnRadius,
            center = Offset(cx, cy),
            style = Stroke(width = 1.5.dp.toPx()),
        )
    }
}

/** Canonical 0.5dp tonal hairline divider. */
@Composable
fun PiDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = 0.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startInset),
        thickness = PiSpacing.hairlineThin,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/**
 * Configures a fullscreen edge-to-edge Compose `Dialog` window synchronously before frame 0:
 *  - Forces `MATCH_PARENT` + `Gravity.FILL` so custom scrims and sheets never clip or shift;
 *  - Clears platform `FLAG_DIM_BEHIND` so custom scrims never double-stack or flash;
 *  - Keeps system status/navigation bars truly transparent with matching icon polarity and
 *    disables Android 10+ navigation-bar contrast enforcement (no white bottom strip on HyperOS);
 *  - On pre-API-30 devices ensures `SOFT_INPUT_ADJUST_RESIZE` so `WindowInsets.ime` reports reliably.
 */
private const val DIALOG_BLUR_BEHIND_RADIUS_PX = 20

@Composable
fun ConfigurePiDialogWindow(isDark: Boolean, blurBehind: Boolean = false) {
    val view = LocalView.current
    fun apply(w: Window, initEdgeToEdge: Boolean) {
        if (initEdgeToEdge) {
            WindowCompat.setDecorFitsSystemWindows(w, false)
        }
        if (w.attributes.width != WindowManager.LayoutParams.MATCH_PARENT ||
            w.attributes.height != WindowManager.LayoutParams.MATCH_PARENT
        ) {
            w.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            w.setGravity(Gravity.FILL)
        }
        if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 ||
            w.attributes.dimAmount != 0f
        ) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
        if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) == 0) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val adjustMode = w.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
            @Suppress("DEPRECATION")
            if (adjustMode != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) {
                val stateMode = w.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
                w.setSoftInputMode(stateMode or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            if (w.statusBarColor != AndroidColor.TRANSPARENT) {
                w.statusBarColor = AndroidColor.TRANSPARENT
            }
            @Suppress("DEPRECATION")
            if (w.navigationBarColor != AndroidColor.TRANSPARENT) {
                w.navigationBarColor = AndroidColor.TRANSPARENT
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            w.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val wm = w.windowManager
                if (blurBehind && wm != null && wm.isCrossWindowBlurEnabled) {
                    @Suppress("DEPRECATION")
                    if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) == 0) {
                        w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    }
                    val lp = w.attributes
                    if (lp.blurBehindRadius != DIALOG_BLUR_BEHIND_RADIUS_PX) {
                        lp.blurBehindRadius = DIALOG_BLUR_BEHIND_RADIUS_PX
                        w.attributes = lp
                    }
                } else {
                    @Suppress("DEPRECATION")
                    if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0) {
                        w.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    }
                }
            }
        }
        val controller = WindowCompat.getInsetsController(w, view)
        if (controller.isAppearanceLightStatusBars != !isDark) {
            controller.isAppearanceLightStatusBars = !isDark
        }
        if (controller.isAppearanceLightNavigationBars != !isDark) {
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }
    remember(view, isDark, blurBehind) {
        (view.parent as? DialogWindowProvider)?.window?.let { apply(it, initEdgeToEdge = true) }
        true
    }
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { apply(it, initEdgeToEdge = false) }
    }
}

/**
 * Custom Canvas-drawn studio spinner: hairline tonal track ring + smooth round-capped arc.
 * Reads animation phase strictly inside draw scope for zero recomposition overhead and respects
 * Android system animator-duration scale.
 */
@Composable
fun PiSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 1.8.dp,
    color: Color = PiTheme.palette.accent,
) {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val angleState = if (animEnabled) {
        rememberInfiniteTransition(label = "pi-spinner").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 860, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "pi-spinner-angle",
        )
    } else {
        null
    }
    val trackColor = color.copy(alpha = 0.16f)
    Canvas(modifier = modifier.size(size)) {
        val strokePx = strokeWidth.toPx()
        val inset = strokePx / 2f
        val arcSize = Size(
            (this.size.width - strokePx).coerceAtLeast(1f),
            (this.size.height - strokePx).coerceAtLeast(1f),
        )
        val topLeft = Offset(inset, inset)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx),
        )
        drawArc(
            color = color,
            startAngle = (angleState?.value ?: -90f) - 90f,
            sweepAngle = 115f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx, cap = androidx.compose.ui.graphics.StrokeCap.Round),
        )
    }
}
