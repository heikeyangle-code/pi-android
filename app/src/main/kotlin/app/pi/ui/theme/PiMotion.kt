package app.pi.ui.theme

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * Unified 2026 physical spring motion tokens aligned with Material 3 Expressive:
 *  - Spatial specs drive position, scale, and geometry with crisp damped momentum (interruptible).
 *  - Effects specs drive opacity and color with critical damping (zero overshoot).
 */
@Immutable
object PiMotion {
    fun <T> spatialFast(): SpringSpec<T> = spring(
        dampingRatio = 0.86f,
        stiffness = 760f,
    )

    fun <T> spatialDefault(): SpringSpec<T> = spring(
        dampingRatio = 0.88f,
        stiffness = 480f,
    )

    fun <T> spatialGentle(): SpringSpec<T> = spring(
        dampingRatio = 0.90f,
        stiffness = 340f,
    )

    fun <T> effectsFast(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 1400f,
    )

    fun <T> effectsDefault(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 620f,
    )
}

/**
 * Semantic multi-tier haptic language built on official Compose 1.8+ [HapticFeedbackType]
 * (automatically maps to native Android 11–16 linear-motor primitives with clean fallbacks).
 */
@Immutable
object PiHaptics {
    fun tap(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)

    fun toggle(haptic: HapticFeedback, checked: Boolean) =
        haptic.performHapticFeedback(
            if (checked) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
        )

    fun confirm(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)

    fun reject(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.Reject)

    fun longPress(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)

    fun threshold(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)

    fun tick(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)

    fun select(haptic: HapticFeedback) =
        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
}

/**
 * Smooth hyperbolic rubber-band damping for overscroll and edge-peek gestures.
 * Asymptotically approaches [maxDisplacementPx] with continuous slope 1.0 at the origin.
 */
@Immutable
object PiRubberBand {
    fun damp(rawDeltaPx: Float, maxDisplacementPx: Float): Float {
        if (rawDeltaPx == 0f || maxDisplacementPx <= 0f) return 0f
        val magnitude = abs(rawDeltaPx)
        val damped = maxDisplacementPx * (1f - 1f / (1f + magnitude / maxDisplacementPx))
        return damped * sign(rawDeltaPx)
    }
}

/**
 * Bespoke Studio tactile press indication replacing Android's legacy expanding Material ripple:
 *  - Draws purely inside Compose's [DrawModifierNode] (zero `RippleHostView` / RenderThread
 *    desync, zero post-collapse ghost flashes in `LazyColumn`, zero draw overhead at rest).
 *  - Combines a whisper-soft tonal veil with a fingertip-anchored soft radial luminance sheen
 *    that melts away smoothly with critically-damped physics on release or cancel.
 *  - Immediately resets on `onDetach()` so collapsed or recycled list rows never replay stale ink.
 */
@Immutable
class PiTactileIndication(
    private val color: Color = Color.Unspecified,
    private val veilAlpha: Float = 0.068f,
    private val glowAlpha: Float = 0.062f,
) : IndicationNodeFactory {

    override fun create(interactionSource: InteractionSource): DelegatableNode =
        PiTactileIndicationNode(
            interactionSource = interactionSource,
            explicitColor = color,
            veilAlpha = veilAlpha,
            glowAlpha = glowAlpha,
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PiTactileIndication) return false
        return color == other.color &&
            veilAlpha == other.veilAlpha &&
            glowAlpha == other.glowAlpha
    }

    override fun hashCode(): Int {
        var result = color.hashCode()
        result = 31 * result + veilAlpha.hashCode()
        result = 31 * result + glowAlpha.hashCode()
        return result
    }

    companion object {
        /** Global Studio default provided via `LocalIndication` in [PiTheme]. */
        val Default = PiTactileIndication()

        /** Ultra-subtle variant for large collapsible transcript cards and trace rows. */
        val Subtle = PiTactileIndication(veilAlpha = 0.052f, glowAlpha = 0.044f)
    }
}

private class PiTactileIndicationNode(
    private val interactionSource: InteractionSource,
    private val explicitColor: Color,
    private val veilAlpha: Float,
    private val glowAlpha: Float,
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {

    private val wash = Animatable(0f)
    private val glow = Animatable(0f)
    private var pressOffset: Offset = Offset.Unspecified
    private var isPressed = false
    private var isHovered = false
    private var isFocused = false
    private var washJob: Job? = null
    private var glowJob: Job? = null

    private fun animateToState() {
        val animEnabled = ValueAnimator.areAnimatorsEnabled()
        val targetWash = when {
            isPressed -> 1f
            isFocused -> 0.62f
            isHovered -> 0.45f
            else -> 0f
        }
        val targetGlow = if (isPressed) 1f else 0f

        washJob?.cancel()
        glowJob?.cancel()

        if (!animEnabled) {
            washJob = coroutineScope.launch {
                wash.snapTo(targetWash)
                invalidateDraw()
            }
            glowJob = coroutineScope.launch {
                glow.snapTo(targetGlow)
                invalidateDraw()
            }
            return
        }

        washJob = coroutineScope.launch {
            if (targetWash > wash.value) {
                wash.animateTo(targetWash, tween(durationMillis = 52, easing = FastOutSlowInEasing))
            } else {
                wash.animateTo(targetWash, PiMotion.effectsDefault())
            }
        }
        glowJob = coroutineScope.launch {
            if (targetGlow > glow.value) {
                glow.animateTo(targetGlow, tween(durationMillis = 68, easing = FastOutSlowInEasing))
            } else {
                glow.animateTo(targetGlow, PiMotion.effectsDefault())
            }
        }
    }

    override fun onAttach() {
        isPressed = false
        isHovered = false
        isFocused = false
        pressOffset = Offset.Unspecified
        coroutineScope.launch {
            if (wash.value != 0f) wash.snapTo(0f)
            if (glow.value != 0f) glow.snapTo(0f)
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        isPressed = true
                        pressOffset = interaction.pressPosition
                        animateToState()
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel,
                    -> {
                        isPressed = false
                        animateToState()
                    }
                    is HoverInteraction.Enter -> {
                        isHovered = true
                        animateToState()
                    }
                    is HoverInteraction.Exit -> {
                        isHovered = false
                        animateToState()
                    }
                    is FocusInteraction.Focus -> {
                        isFocused = true
                        animateToState()
                    }
                    is FocusInteraction.Unfocus -> {
                        isFocused = false
                        animateToState()
                    }
                }
            }
        }
    }

    override fun onDetach() {
        washJob?.cancel()
        glowJob?.cancel()
        washJob = null
        glowJob = null
        isPressed = false
        isHovered = false
        isFocused = false
        pressOffset = Offset.Unspecified
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        val w = wash.value
        val g = glow.value
        if (w <= 0.002f && g <= 0.002f) return

        val tint = if (explicitColor != Color.Unspecified) {
            explicitColor
        } else {
            currentValueOf(LocalContentColor)
        }

        if (w > 0.002f) {
            drawRect(color = tint.copy(alpha = (w * veilAlpha).coerceIn(0f, 0.25f)))
        }
        if (
            g > 0.002f &&
            pressOffset != Offset.Unspecified &&
            size.minDimension > 1f &&
            pressOffset.x in 0f..size.width &&
            pressOffset.y in 0f..size.height
        ) {
            val radius = (size.maxDimension * 0.68f).coerceIn(44.dp.toPx(), 168.dp.toPx())
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        tint.copy(alpha = (g * glowAlpha).coerceIn(0f, 0.22f)),
                        Color.Transparent,
                    ),
                    center = pressOffset,
                    radius = radius,
                ),
            )
        }
    }
}

/**
 * Refined directional hairline border for elevated dark/light surfaces: catches a subtle top
 * specular edge in dark mode while keeping clean neutral framing in light mode.
 */
fun Modifier.piSpecularBorder(
    shape: Shape,
    isDark: Boolean,
    borderColor: Color,
    width: Dp = PiSpacing.hairlineThin,
): Modifier {
    val brush = if (isDark) {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.14f),
            0.35f to borderColor.copy(alpha = 0.62f),
            1.0f to borderColor.copy(alpha = 0.42f),
        )
    } else {
        Brush.verticalGradient(
            0.0f to borderColor.copy(alpha = 0.52f),
            1.0f to borderColor.copy(alpha = 0.68f),
        )
    }
    return this.border(width = width, brush = brush, shape = shape)
}

/**
 * Draw-phase-only 1:1 finger-following preview for Android 14+ `PredictiveBackHandler`.
 * Reads [progress] strictly inside `graphicsLayer` so back gestures cause zero recomposition.
 */
fun Modifier.piPredictiveBackPreview(progress: () -> Float): Modifier =
    graphicsLayer {
        val p = progress().coerceIn(0f, 1f)
        if (p > 0.001f) {
            val scale = 1f - 0.03f * p
            scaleX = scale
            scaleY = scale
            translationX = size.width * 0.07f * p
            alpha = 1f - 0.14f * p
        }
    }

