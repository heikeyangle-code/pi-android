package app.pi.ui.components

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
import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * How far a surface floats above what is under it.
 *
 * The app used to have exactly one answer — "nothing floats, hierarchy is a 1px
 * line and the surface ladder" — while the chat top bar had quietly grown its
 * own answer (a soft ambient shadow, a vertical micro-gradient and a top
 * highlight rim). Two answers in one product is what makes a screen feel like it
 * belongs to a different app, so this enum is the single answer both now share.
 *
 * Depth is *earned*, not decorative: a surface gets a level because something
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
 * Held as data so the four numbers a level is made of can be reasoned about
 * together (and changed together) instead of being spread across five `when`
 * blocks at five call sites.
 */
@Immutable
data class PiMaterialSpec(
    /** `Modifier.shadow` elevation; 0 means no shadow node at all. */
    val elevation: Dp,
    /** Shadow tint alpha — dark themes need a much denser shadow to be visible at all. */
    val shadowAlpha: Float,
    /** How far the surface's top edge is lifted toward white (the vertical micro-gradient). */
    val lift: Float,
    /** Alpha of the top rim highlight, which is what carries depth in a dark theme. */
    val rimTopAlpha: Float,
    /** Alpha of the bottom rim over `borderMuted`. */
    val rimBottomAlpha: Float,
)

/**
 * The material of [depth] for the theme in scope.
 *
 * Dark and light need genuinely different recipes, not the same numbers:
 *
 *  * In a dark theme a shadow is nearly invisible (black on near-black), so the
 *    depth has to be carried by the **rim highlight** and the **surface lift** —
 *    light catching the top edge, exactly how a real object reads in a dark room.
 *  * In a light theme a rim highlight is invisible (white on white), so the depth
 *    is carried by a **soft ambient shadow** under the surface plus a slightly
 *    denser hairline.
 */
@Composable
fun piMaterialSpec(depth: PiDepth): PiMaterialSpec {
    val isDark = PiTheme.isDark
    return if (isDark) {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0f, 0f, 0.05f, 0.55f)
            PiDepth.Card -> PiMaterialSpec(0.dp, 0f, 0.02f, 0.07f, 0.55f)
            PiDepth.Raised -> PiMaterialSpec(0.dp, 0f, 0.045f, 0.10f, 0.50f)
            PiDepth.Floating -> PiMaterialSpec(6.dp, 0.50f, 0.085f, 0.16f, 0.42f)
            PiDepth.Overlay -> PiMaterialSpec(18.dp, 0.55f, 0.05f, 0.12f, 0.50f)
        }
    } else {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0f, 0f, 0.90f, 0.70f)
            PiDepth.Card -> PiMaterialSpec(1.dp, 0.06f, 0f, 0.92f, 0.70f)
            PiDepth.Raised -> PiMaterialSpec(4.dp, 0.10f, 0f, 0.95f, 0.62f)
            PiDepth.Floating -> PiMaterialSpec(10.dp, 0.16f, 0.55f, 0.95f, 0.48f)
            PiDepth.Overlay -> PiMaterialSpec(24.dp, 0.20f, 0.35f, 0.95f, 0.55f)
        }
    }
}

/**
 * Give a surface the app's material: soft shadow, vertical micro-gradient and a
 * top-lit rim.
 *
 * This is the one implementation of "a surface that floats". Every card, capsule,
 * menu, dialog and sheet in the app goes through it, which is what keeps a
 * settings card and a chat capsule looking like the same product.
 *
 * @param depth how far the surface floats — see [PiDepth].
 * @param shape the corner shape; the shadow, the clip and the rim all follow it.
 * @param containerColor the surface's own colour. The gradient lifts *from* it,
 *   so a caller never has to compute a lighter top stop.
 * @param borderColor overrides the bottom rim colour (a semantic tone for a
 *   selected or destructive surface) and is used **as given**, alpha included;
 *   `null` uses `borderMuted` at the level's own strength.
 * @param borderWidth the rim's width; 0.dp draws no rim at all.
 * @param shadowColor tints the shadow — a filled accent button casts an accent
 *   glow instead of a grey one. `null` is black.
 * @param elevation / [shadowAlpha] / [rimTopAlpha] override the level's own
 *   numbers for the one surface whose depth is a *state* rather than a role
 *   (the chat top capsule sharpens as the transcript scrolls under it).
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
    val spec = piMaterialSpec(depth)
    val resolvedElevation = elevation ?: spec.elevation
    val resolvedShadowAlpha = shadowAlpha ?: spec.shadowAlpha
    val resolvedRimTop = rimTopAlpha ?: spec.rimTopAlpha
    val shadowTint = (shadowColor ?: Color.Black).copy(alpha = resolvedShadowAlpha)
    val surfaceBrush = remember(containerColor, spec.lift, surfaceAlpha) {
        // `Color.copy(alpha = …)` *assigns* alpha — it does not scale it — and
        // `lerp` towards white interpolates alpha as well, so both stops must be
        // pinned to the container's own alpha. Writing `copy(alpha = surfaceAlpha)`
        // threw that alpha away: every translucent container (a 12 % semantic icon
        // well, a tinted chip) painted solid, and its same-tone icon vanished.
        val alpha = containerColor.alpha * surfaceAlpha
        val base = containerColor.copy(alpha = 1f)
        Brush.verticalGradient(
            colors = listOf(
                lerp(base, Color.White, spec.lift).copy(alpha = alpha),
                base.copy(alpha = alpha),
            ),
        )
    }
    val rimBrush = remember(palette.borderMuted, borderColor, resolvedRimTop, spec.rimBottomAlpha) {
        // An explicit rim colour is used **as given**. The level's own bottom alpha
        // exists to keep the *default* hairline quiet; a caller that passes an
        // accent or error rim has already chosen its strength, and multiplying it
        // again would silently halve every selected / destructive border in the app.
        val bottom = borderColor ?: palette.borderMuted.copy(alpha = spec.rimBottomAlpha)
        val top = Color.White.copy(alpha = resolvedRimTop)
        Brush.verticalGradient(colors = listOf(top, bottom))
    }
    return this
        .then(
            if (resolvedElevation > 0.dp && resolvedShadowAlpha > 0f) {
                Modifier.shadow(
                    elevation = resolvedElevation,
                    shape = shape,
                    clip = false,
                    ambientColor = shadowTint,
                    spotColor = shadowTint,
                )
            } else {
                Modifier
            },
        )
        .clip(shape)
        .background(surfaceBrush)
        .then(
            if (borderWidth > 0.dp) Modifier.border(borderWidth, rimBrush, shape) else Modifier,
        )
}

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
                borderColor = if (semantic) tone else null,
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
 *
 * Section headers used to be spelled four ways (settings, workspace, the chat
 * command centre and the extension hub each had their own). A screen that groups
 * content must say "this is a group" the same way everywhere.
 *
 * **Padding belongs to the caller.** A page-level header sits at the page's
 * horizontal inset, a header inside a sheet or a card is already inside that
 * surface's padding, and baking an inset in here would double-indent the second
 * kind. Pass `Modifier.padding(...)` when the header owns its own margin.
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

/**
 * The app's one tappable modifier: press scale + semantic haptic + ripple.
 *
 * ## Why this exists
 *
 * Half the rows in the app were a bare `clickable` (ripple only, no press, no
 * haptic) and the other half were `piPressScale` + `clickable` + an ad-hoc
 * `TextHandleMove`. The result was that the same kind of row felt different
 * depending on which screen it was on. This modifier is the whole interaction in
 * one call, so a row added next year cannot invent a fourth feel.
 *
 * The press scale is read strictly inside `graphicsLayer` (zero child
 * recomposition) and honours the system animator-duration scale, exactly like
 * [piPressScale].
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
            when (haptic) {
                PiHaptic.Tick -> PiTactile.tick(view)
                PiHaptic.Click -> PiTactile.click(view)
                PiHaptic.Confirm -> PiTactile.confirm(view)
                PiHaptic.Reject -> PiTactile.reject(view)
                PiHaptic.None -> Unit
            }
            onClick()
        }
}
