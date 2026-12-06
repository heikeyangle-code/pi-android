package app.pi.ui.settings

import app.pi.ui.components.piTrackRecess
import app.pi.ui.components.piThumbShadow
import app.pi.ui.components.piSurfaceSpecularRim
import app.pi.ui.components.PiTactile
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.ui.components.EffectiveKind
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiSectionHeader
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Quiet section header shared across dedicated modern settings screens.
 */
@Composable
internal fun PiSettingsSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    PiSectionHeader(
        label = title,
        modifier = modifier.padding(
            start = PiSettingsMetrics.pageHorizontal + PiSpacing.small,
            end = PiSettingsMetrics.pageHorizontal,
        ),
        aside = trailing,
    )
}

/**
 * 1-tap inline tactile segmented selector for 2–4 concise choices (same visual grammar as `AppearanceScreen`).
 */
@Composable
internal fun PiInlineSegmentRow(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    subtitle: String? = null,
    effective: EffectiveKind = EffectiveKind.Immediate,
    onExplainEffect: (() -> Unit)? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    val isDark = PiTheme.isDark
    val accent = PiTheme.palette.accent
    val trackBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer
    val activeBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    val activeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.75f else 0.90f)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
            .then(
                if (highlighted) {
                    Modifier.drawBehind {
                        drawRect(accent.copy(alpha = 0.08f))
                        drawLine(
                            color = accent,
                            start = Offset(0f, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = 2.dp.toPx(),
                        )
                    }
                } else {
                    Modifier
                },
            )
            .padding(
                horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                vertical = 11.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.supportingGap)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.titleGap),
                ) {
                    Text(
                        text = title,
                        style = PiType.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (effective != EffectiveKind.Immediate && onExplainEffect != null) {
                        PiEffectivePill(kind = effective, onClick = onExplainEffect)
                    }
                }
                if (subtitle != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = subtitle,
                        style = PiTheme.text.monoSmall.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val selectedIdx = options.indexOfFirst { it.first == selected }
        val trackShape = RoundedCornerShape(10.dp)
        val thumbShape = RoundedCornerShape(7.dp)
        val view = LocalView.current
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .background(trackBg, trackShape)
                .piTrackRecess(trackShape, isDark)
                .border(PiSpacing.hairlineThin, trackBorder, trackShape)
                .padding(3.dp),
        ) {
            val count = options.size.coerceAtLeast(1)
            val gap = 3.dp
            val slotWidth = ((maxWidth - gap * (count - 1)) / count).coerceAtLeast(0.dp)
            val density = LocalDensity.current
            val stepPx = with(density) { (slotWidth + gap).toPx() }
            val thumbOffset = remember(count) { Animatable(if (selectedIdx >= 0) selectedIdx * stepPx else 0f) }
            var ready by remember(count) { mutableStateOf(false) }

            LaunchedEffect(selectedIdx, stepPx) {
                if (selectedIdx < 0) return@LaunchedEffect
                val targetPx = selectedIdx * stepPx
                if (!ready) {
                    thumbOffset.snapTo(targetPx)
                    ready = true
                } else {
                    thumbOffset.animateTo(targetPx, PiMotion.snap())
                }
            }

            if (selectedIdx >= 0) {
                Box(
                    modifier = Modifier
                        .matchParentSize(),
                ) {
                    Box(
                        modifier = Modifier
                            .width(slotWidth)
                            .fillMaxHeight()
                            .graphicsLayer { translationX = thumbOffset.value }
                            .piThumbShadow(thumbShape, isDark)
                            .clip(thumbShape)
                            .background(activeBg)
                            .piSurfaceSpecularRim(thumbShape, isDark)
                            .border(PiSpacing.hairlineThin, activeBorder, thumbShape),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                options.forEach { (wire, label) ->
                    val active = wire == selected
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(thumbShape)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                enabled = enabled,
                                role = Role.Tab,
                            ) {
                                if (!active) {
                                    PiTactile.tick(view)
                                    onSelect(wire)
                                }
                            }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = PiTheme.text.meta.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                fontFeatureSettings = PiFontFeatures.TABULAR,
                            ),
                            color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 1-tap horizontal preset strip for multi-choice or numeric settings, with an optional
 * tappable value pill on the right to open the exact editor sheet for arbitrary custom values.
 */
@Composable
internal fun <T> PiInlinePresetRow(
    title: String,
    valueText: String,
    presets: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    onCustomClick: (() -> Unit)? = null,
    effective: EffectiveKind = EffectiveKind.Immediate,
    onExplainEffect: (() -> Unit)? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val pillBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer
    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
            .then(
                if (highlighted) {
                    Modifier.drawBehind {
                        drawRect(palette.accent.copy(alpha = 0.08f))
                        drawLine(
                            color = palette.accent,
                            start = Offset(0f, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = 2.dp.toPx(),
                        )
                    }
                } else {
                    Modifier
                },
            )
            .padding(
                horizontal = PiSettingsMetrics.rowPaddingHorizontal,
                vertical = 11.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.supportingGap)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.titleGap),
                ) {
                    Text(
                        text = title,
                        style = PiType.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (effective != EffectiveKind.Immediate && onExplainEffect != null) {
                        PiEffectivePill(kind = effective, onClick = onExplainEffect)
                    }
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(8.dp),
                            containerColor = pillBg,
                            borderColor = MaterialTheme.colorScheme.outlineVariant,
                            enabled = enabled && onCustomClick != null,
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onCustomClick?.invoke() },
                        
                        ),
                ) {
                    Text(
                        text = if (onCustomClick != null) "$valueText ✎" else valueText,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        style = PiTheme.text.monoSmall.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = if (onCustomClick != null) palette.accent else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            presets.forEach { (value, label) ->
                val active = selected == value
                Box(
                    modifier = Modifier
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(9.dp),
                            containerColor = if (active) palette.accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerLow,
                            borderColor = if (active) palette.accent.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant,
                            borderWidth = if (active) 1.dp else PiSpacing.hairlineThin,
                            enabled = enabled,
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onSelect(value) },
                        
                        ),
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        style = PiTheme.text.meta.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = if (active) palette.accent else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
            if (onCustomClick != null) {
                Box(
                    modifier = Modifier
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(9.dp),
                            containerColor = Color.Transparent,
                            borderColor = MaterialTheme.colorScheme.outlineVariant,
                            enabled = enabled,
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = onCustomClick,
                        
                        ),
                ) {
                    Text(
                        text = tr("自定义", "Custom"),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PiEffectivePill(
    kind: EffectiveKind,
    onClick: () -> Unit,
) {
    val label = when (kind) {
        EffectiveKind.Reload -> tr("需重载", "Reload")
        EffectiveKind.NewSession -> tr("新会话", "New session")
        EffectiveKind.RestartEngine -> tr("重启引擎", "Restart")
        EffectiveKind.AutoRestartEngine -> tr("自动重启", "Auto-restart")
        EffectiveKind.RestartApp -> tr("重启 App", "Relaunch")
        EffectiveKind.Immediate -> return
    }
    Box(
        modifier = Modifier
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = PiShapes.chip,
                containerColor = PiTheme.palette.warning.copy(alpha = 0.12f),
                borderWidth = 0.dp,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            ),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = PiTheme.palette.warning,
            maxLines = 1,
        )
    }
}
