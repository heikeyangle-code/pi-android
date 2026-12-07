package app.pi.ui.components

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * How far a surface floats above what is under it.
 *
 * Depth is earned, not decorative: a surface gets a level because something
 * else is underneath it that it must separate from.
 */
enum class PiDepth {
    /** Dense in-content surfaces (a tool card, an icon well): a hairline and nothing else. */
    Flat,
    /** A card resting on the page: the default for grouped content. */
    Card,
    /** A card that must separate from a card: quick tiles, selected tiles, raised chips. */
    Raised,
    /** Something floating over scrolling content: the composer, the top capsules, a menu. */
    Floating,
    /** A window-level surface: a bottom sheet, a dialog. */
    Overlay,
}

/**
 * The resolved material of one [PiDepth] in the active theme.
 *
 * Uses Compose 1.13 GPU-accelerated `Modifier.dropShadow` (soft ambient bloom
 * plus tight contact umbra) and `Modifier.innerShadow` (top inner specular
 * catchlight on opaque surfaces) paired with a complete 360-degree hairline
 * border so light-mode top edges never wash out into white.
 */
@Immutable
data class PiMaterialSpec(
    /** Primary ambient drop-shadow blur radius; 0 means no drop shadow. */
    val elevation: Dp,
    /** Vertical offset of the primary ambient bloom. */
    val shadowOffsetY: Dp,
    /** Primary ambient bloom alpha. */
    val shadowAlpha: Float,
    /** Tight ground-contact umbra blur radius. */
    val contactRadius: Dp,
    /** Tight ground-contact umbra vertical offset. */
    val contactOffsetY: Dp,
    /** Tight ground-contact umbra alpha. */
    val contactAlpha: Float,
    /** How far the surface's top edge is lifted toward white (vertical micro-gradient). */
    val lift: Float,
    /** Top inner specular catchlight alpha (applied only to opaque surfaces). */
    val rimTopAlpha: Float,
    /** Full-perimeter default hairline alpha over `borderMuted`. */
    val rimBottomAlpha: Float,
)

/**
 * The material of [depth] for the active theme.
 *
 * Dark themes lean on subtle top surface lift, delicate inner top specular
 * catchlight, and deep diffused shadows. Light themes pair clean ceramic
 * porcelain fills with soft multi-layer drop shadows and a complete, unbleached
 * hairline perimeter.
 */
@Composable
fun piMaterialSpec(depth: PiDepth): PiMaterialSpec {
    val isDark = PiTheme.isDark
    return if (isDark) {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0.dp, 0f, 0.dp, 0.dp, 0f, 0.016f, 0.075f, 0.58f)
            PiDepth.Card -> PiMaterialSpec(5.dp, 2.dp, 0.26f, 1.dp, 0.5.dp, 0.16f, 0.028f, 0.090f, 0.62f)
            PiDepth.Raised -> PiMaterialSpec(12.dp, 4.dp, 0.38f, 2.dp, 1.dp, 0.22f, 0.048f, 0.115f, 0.58f)
            PiDepth.Floating -> PiMaterialSpec(20.dp, 8.dp, 0.50f, 3.dp, 1.5.dp, 0.28f, 0.070f, 0.145f, 0.52f)
            PiDepth.Overlay -> PiMaterialSpec(30.dp, 12.dp, 0.58f, 4.dp, 2.dp, 0.32f, 0.050f, 0.125f, 0.54f)
        }
    } else {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0.dp, 0f, 0.dp, 0.dp, 0f, 0.018f, 0.42f, 0.62f)
            PiDepth.Card -> PiMaterialSpec(7.dp, 2.dp, 0.055f, 1.5.dp, 0.5.dp, 0.038f, 0.025f, 0.52f, 0.60f)
            PiDepth.Raised -> PiMaterialSpec(14.dp, 4.dp, 0.085f, 2.dp, 1.dp, 0.054f, 0.060f, 0.62f, 0.56f)
            PiDepth.Floating -> PiMaterialSpec(22.dp, 8.dp, 0.118f, 3.dp, 1.5.dp, 0.068f, 0.24f, 0.72f, 0.50f)
            PiDepth.Overlay -> PiMaterialSpec(32.dp, 12.dp, 0.155f, 4.dp, 2.dp, 0.085f, 0.18f, 0.66f, 0.52f)
        }
    }
}

/**
 * Give a surface the app's physical material: dual-layer GPU drop shadow,
 * vertical micro-gradient, inner top catchlight on opaque surfaces, and a
 * complete hairline border.
 */
@Composable
fun Modifier.piSurface(
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    shadowColor: Color? = null,
    elevation: Dp? = null,
    shadowAlpha: Float? = null,
    rimTopAlpha: Float? = null,
    surfaceAlpha: Float = 1f,
): Modifier {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val spec = piMaterialSpec(depth)
    val resolvedRadius = elevation ?: spec.elevation
    val resolvedOffsetY = if (elevation != null) (elevation * 0.42f) else spec.shadowOffsetY
    val resolvedShadowAlpha = shadowAlpha ?: spec.shadowAlpha
    val resolvedInnerHighlight = rimTopAlpha ?: spec.rimTopAlpha
    val resolvedAlpha = (containerColor.alpha * surfaceAlpha).coerceIn(0f, 1f)
    val bloomTint = (shadowColor ?: Color.Black).copy(alpha = resolvedShadowAlpha)

    val surfaceBrush = remember(containerColor, spec.lift, resolvedAlpha) {
        val base = containerColor.copy(alpha = 1f)
        Brush.verticalGradient(
            colors = listOf(
                lerp(base, Color.White, spec.lift).copy(alpha = resolvedAlpha),
                base.copy(alpha = resolvedAlpha),
            ),
        )
    }

    val rimBrush = remember(palette.borderMuted, borderColor, isDark, spec.rimBottomAlpha) {
        if (borderColor != null) {
            // Explicit semantic borders (accent, error, warning) stay crisp and
            // uniform around the entire perimeter instead of fading to white.
            Brush.verticalGradient(colors = listOf(borderColor, borderColor))
        } else {
            val baseBorder = palette.borderMuted.copy(alpha = spec.rimBottomAlpha)
            if (isDark) {
                val topEdge = lerp(baseBorder, Color.White, 0.14f)
                Brush.verticalGradient(colors = listOf(topEdge, baseBorder))
            } else {
                Brush.verticalGradient(colors = listOf(baseBorder, baseBorder))
            }
        }
    }

    return this
        .then(
            if (resolvedRadius > 0.dp && resolvedShadowAlpha > 0f) {
                val ambient = Modifier.dropShadow(
                    shape = shape,
                    shadow = Shadow(
                        radius = resolvedRadius,
                        color = bloomTint,
                        spread = 0.dp,
                        offset = DpOffset(0.dp, resolvedOffsetY),
                    ),
                )
                if (spec.contactAlpha > 0f && shadowColor == null) {
                    ambient.dropShadow(
                        shape = shape,
                        shadow = Shadow(
                            radius = spec.contactRadius,
                            color = Color.Black.copy(alpha = spec.contactAlpha),
                            spread = 0.dp,
                            offset = DpOffset(0.dp, spec.contactOffsetY),
                        ),
                    )
                } else {
                    ambient
                }
            } else {
                Modifier
            },
        )
        .clip(shape)
        .background(surfaceBrush)
        .then(
            if (resolvedAlpha >= 0.82f && resolvedInnerHighlight > 0f) {
                Modifier.innerShadow(
                    shape = shape,
                    shadow = Shadow(
                        radius = if (isDark) 1.5.dp else 2.dp,
                        color = Color.White.copy(alpha = resolvedInnerHighlight),
                        spread = 0.dp,
                        offset = DpOffset(0.dp, 1.dp),
                    ),
                )
            } else {
                Modifier
            },
        )
        .then(
            if (borderWidth > 0.dp) Modifier.border(borderWidth, rimBrush, shape) else Modifier,
        )
}

/**
 * Multi-layer floating shadow for capsules, composer shells, and floating action pills.
 * Supports an optional ambient [glowColor] (for focus, thinking, or bash mode).
 */
fun Modifier.piFloatingCapsuleShadow(
    shape: Shape,
    isDark: Boolean,
    glowColor: Color? = null,
    intensity: Float = 1f,
): Modifier {
    val k = intensity.coerceIn(0f, 1.5f)
    if (k <= 0f) return this
    val ambientColor = (glowColor ?: Color.Black).copy(
        alpha = (if (glowColor != null) (if (isDark) 0.34f else 0.16f) else (if (isDark) 0.48f else 0.11f)) * k,
    )
    val contactAlpha = (if (isDark) 0.28f else 0.065f) * k
    return this
        .dropShadow(
            shape = shape,
            shadow = Shadow(
                radius = 18.dp * k,
                color = ambientColor,
                spread = 0.dp,
                offset = DpOffset(0.dp, 7.dp * k),
            ),
        )
        .dropShadow(
            shape = shape,
            shadow = Shadow(
                radius = 3.dp,
                color = Color.Black.copy(alpha = contactAlpha),
                spread = 0.dp,
                offset = DpOffset(0.dp, 1.5.dp),
            ),
        )
}

/** Subtle recessed well shadow for segmented-control tracks and switch troughs. */
fun Modifier.piTrackRecess(
    shape: Shape,
    isDark: Boolean,
): Modifier = this.innerShadow(
    shape = shape,
    shadow = Shadow(
        radius = 3.dp,
        color = Color.Black.copy(alpha = if (isDark) 0.34f else 0.08f),
        spread = 0.dp,
        offset = DpOffset(0.dp, 1.dp),
    ),
)

/** Crisp tactile drop shadow for segmented-control sliding thumbs and switch knobs. */
fun Modifier.piThumbShadow(
    shape: Shape,
    isDark: Boolean,
): Modifier = this
    .dropShadow(
        shape = shape,
        shadow = Shadow(
            radius = if (isDark) 6.dp else 5.dp,
            color = Color.Black.copy(alpha = if (isDark) 0.44f else 0.12f),
            spread = 0.dp,
            offset = DpOffset(0.dp, 2.dp),
        ),
    )
    .dropShadow(
        shape = shape,
        shadow = Shadow(
            radius = 1.5.dp,
            color = Color.Black.copy(alpha = if (isDark) 0.24f else 0.07f),
            spread = 0.dp,
            offset = DpOffset(0.dp, 0.5.dp),
        ),
    )

/** Subtle top inner specular catchlight for opaque elevated pills and knobs. */
fun Modifier.piSurfaceSpecularRim(
    shape: Shape,
    isDark: Boolean,
): Modifier = this.innerShadow(
    shape = shape,
    shadow = Shadow(
        radius = if (isDark) 1.5.dp else 2.dp,
        color = Color.White.copy(alpha = if (isDark) 0.14f else 0.62f),
        spread = 0.dp,
        offset = DpOffset(0.dp, 1.dp),
    ),
)

/**
 * The app's card: one material, one radius, one border — for every grouped
 * surface in every screen.
 */
@Composable
fun PiCard(
    modifier: Modifier = Modifier,
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .piSurface(
                depth = depth,
                shape = shape,
                containerColor = containerColor,
                borderColor = borderColor,
                borderWidth = borderWidth,
            )
            .padding(contentPadding),
        content = content,
    )
}

/**
 * The icon well that aligns the icon column of a list: one size, one radius, one
 * material, so a row of rows reads as a single grid.
 *
 * A [tone] turns the well into a semantic chip (an error or warning row), which
 * is the only reason the well is ever coloured — everything else stays neutral.
 */
@Composable
fun PiIconTile(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
    iconSize: Dp = 17.dp,
    tone: Color? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    shape: Shape = RoundedCornerShape(10.dp),
    depth: PiDepth = PiDepth.Flat,
    contentDescription: String? = null,
) {
    val semantic = tone != null
    Box(
        modifier = modifier
            .size(size)
            .piSurface(
                depth = depth,
                shape = shape,
                containerColor = if (semantic) tone!!.copy(alpha = 0.12f) else containerColor,
                borderColor = if (semantic) tone!!.copy(alpha = 0.28f) else null,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
            tint = tone ?: MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Tracking of a section label: wide enough to read as a label, not as a sentence. */
private val PiSectionTracking = 0.24.sp

/**
 * The one section label: a quiet tracked caption with an optional count and an
 * optional trailing affordance.
 */
@Composable
fun PiSectionHeader(
    label: String,
    modifier: Modifier = Modifier,
    count: String? = null,
    aside: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            text = label,
            style = PiTheme.text.meta.copy(
                fontWeight = FontWeight.Medium,
                letterSpacing = PiSectionTracking,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Text(
                text = count,
                style = PiTheme.text.monoSmall,
                color = PiTheme.palette.dim,
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        aside?.invoke()
    }
}

/** Which physical sensation a tap should produce — see [PiTactile]. */
enum class PiHaptic { Tick, Click, Confirm, Reject, None }

private fun dispatchPiHaptic(view: android.view.View, haptic: PiHaptic) {
    when (haptic) {
        PiHaptic.Tick -> PiTactile.tick(view)
        PiHaptic.Click -> PiTactile.click(view)
        PiHaptic.Confirm -> PiTactile.confirm(view)
        PiHaptic.Reject -> PiTactile.reject(view)
        PiHaptic.None -> Unit
    }
}

/**
 * A tappable physical surface that scales **as one rigid object** (shadow,
 * background, border, and inner content together) while keeping its Material
 * ripple clipped strictly inside [shape].
 *
 * Always prefer this over chaining `.piSurface(...).piClickable(...)`, which
 * places press scaling *inside* the surface and shrinks inner text while leaving
 * the card border and shadow frozen.
 */
@Composable
fun Modifier.piInteractiveSurface(
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    shadowColor: Color? = null,
    elevation: Dp? = null,
    shadowAlpha: Float? = null,
    rimTopAlpha: Float? = null,
    surfaceAlpha: Float = 1f,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .piSurface(
            depth = depth,
            shape = shape,
            containerColor = containerColor,
            borderColor = borderColor,
            borderWidth = borderWidth,
            shadowColor = shadowColor,
            elevation = elevation,
            shadowAlpha = shadowAlpha,
            rimTopAlpha = rimTopAlpha,
            surfaceAlpha = surfaceAlpha,
        )
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}

/**
 * A lightweight tappable filled chip or pill whose background, optional border,
 * and content scale together on press with a shape-clipped ripple.
 */
@Composable
fun Modifier.piInteractiveBackground(
    color: Color,
    shape: Shape,
    borderWidth: Dp = 0.dp,
    borderColor: Color = Color.Transparent,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .clip(shape)
        .background(color)
        .then(
            if (borderWidth > 0.dp && borderColor != Color.Transparent) {
                Modifier.border(borderWidth, borderColor, shape)
            } else {
                Modifier
            },
        )
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}

/**
 * The app's one tappable modifier: press scale + semantic haptic + ripple.
 *
 * For surfaces that own a background or border, use [piInteractiveSurface] or
 * [piInteractiveBackground] instead so the entire surface scales with its content.
 */
@Composable
fun Modifier.piClickable(
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}
