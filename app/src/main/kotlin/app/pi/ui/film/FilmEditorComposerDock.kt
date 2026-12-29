package app.pi.ui.film

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.DeviceCapability
import app.pi.bridge.DeviceCapabilityStore
import app.pi.film.audio.FilmCaptions
import app.pi.film.doc.FilmRef
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.PiType
import app.pi.ui.components.piPressScale
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * Native Director chip matching the exact visual DNA of `ComposerExtensionChip` and
 * `UnifiedModelThinkingCapsule` in the chat composer's top control bar.
 *
 * Visibility rules (first-principles zero clutter):
 *  - Bound to the `video_engine` capability switch: hidden when the tool is OFF.
 *  - Shown only when an active film project is open/collapsed, so it stays completely
 *    invisible during ordinary coding/chat sessions.
 *
 * Interactions:
 *  - Tap: smoothly expands the full-screen native Compose Director Console.
 *  - Long-press: quotes the active frame/region reference (`film.html#t=...&xywh=...`)
 *    straight into the composer draft for instant "point and ask Pi" editing.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilmEditorComposerChip(
    onExpandEditor: () -> Unit,
    onQuoteRef: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by FilmEditorSessionHolder.state.collectAsStateWithLifecycle()
    val capStore = remember(context) { runCatching { DeviceCapabilityStore.get(context) }.getOrNull() }
    val capVersion by (capStore?.version ?: kotlinx.coroutines.flow.MutableStateFlow(0)).collectAsStateWithLifecycle()
    val videoEngineEnabled = remember(capStore, capVersion) {
        capStore?.isEnabled(DeviceCapability.VideoEngine) ?: false
    }

    // Always visible whenever Hardware Video Engine (`video_engine`) is enabled and console is collapsed.
    val shouldShow = videoEngineEnabled && !state.isExpanded

    AnimatedVisibility(
        visible = shouldShow,
        enter = expandHorizontally(expandFrom = Alignment.Start) + fadeIn(),
        exit = shrinkHorizontally(shrinkTowards = Alignment.Start) + fadeOut(),
        modifier = modifier,
    ) {
        val palette = PiTheme.palette
        val haptic = LocalHapticFeedback.current
        val view = LocalView.current
        val shape = PiShapes.chip
        val hasProject = state.hasActiveProject
        val hasRefOrLive = hasProject && (state.selectedBox != null || state.isPlaying || state.renderJobId != null)
        val liveDotColor = androidx.compose.ui.graphics.Color(0xFF60A5FA)
        val capsuleBg = lerp(palette.pageBg, palette.cardBg, 0.38f)
        val borderColor = if (hasRefOrLive) {
            liveDotColor.copy(alpha = 0.55f)
        } else {
            palette.borderMuted.copy(alpha = 0.58f)
        }
        val interaction = remember { MutableInteractionSource() }

        Row(
            modifier = Modifier
                .piPressScale(interaction, pressedScale = PiMotion.pressScale)
                .height(28.dp)
                .widthIn(max = 156.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = shape,
                    containerColor = capsuleBg,
                    borderColor = borderColor,
                    borderWidth = PiSpacing.hairlineThin,
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    onClickLabel = tr("打开影片导演台", "Open Film Director"),
                    onClick = {
                        PiTactile.tick(view)
                        FilmEditorSessionHolder.openOrCreateDefault(context)
                        onExpandEditor()
                    },
                    onLongClickLabel = if (hasProject) tr("引用当前画面到输入框", "Quote current frame") else null,
                    onLongClick = if (hasProject) {
                        {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            PiTactile.confirm(view)
                            onQuoteRef(state.buildRef().format())
                        }
                    } else null,
                )
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (hasRefOrLive) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(liveDotColor),
                )
            } else {
                PiIcon(
                    icon = PiIcons.Movie,
                    size = PiIconSize.Inline,
                    tint = palette.text.copy(alpha = 0.80f),
                    contentDescription = null,
                )
            }
            Text(
                text = if (hasProject) state.projectName.ifBlank { tr("导演台", "Film") } else tr("导演台", "Film"),
                modifier = Modifier.weight(1f, fill = false),
                style = PiType.chipLabel,
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasProject) {
                Text(
                    text = FilmCaptions.formatTimecode(state.playheadSec),
                    color = palette.muted,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Clickable inline reference chip for `film.html#t=1.2,3.4&xywh=...&clip=...` tokens in chat.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilmRefChip(
    ref: FilmRef,
    onClick: (FilmRef) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val label = buildString {
        append(ref.clipId ?: "film.html")
        ref.startSec?.let { s ->
            append(" · ")
            append(FilmCaptions.formatTimecode(s))
            ref.endSec?.let { e ->
                if (e > s + 0.05) {
                    append("–")
                    append(FilmCaptions.formatTimecode(e))
                }
            }
        }
        if (ref.hasBox) append(" · ▢")
    }

    Row(
        modifier = modifier
            .piPressScale(interaction, pressedScale = PiMotion.pressScale)
            .height(26.dp)
            .piSurface(
                depth = PiDepth.Flat,
                shape = RoundedCornerShape(8.dp),
                containerColor = lerp(palette.pageBg, palette.cardBg, 0.45f),
                borderColor = palette.borderMuted.copy(alpha = 0.65f),
                borderWidth = PiSpacing.hairlineThin,
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = { onClick(ref) },
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PiIcon(
            icon = PiIcons.Movie,
            size = PiIconSize.Inline,
            tint = palette.text.copy(alpha = 0.78f),
            contentDescription = null,
        )
        Text(
            text = label,
            color = palette.text,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
