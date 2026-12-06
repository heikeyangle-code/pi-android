package app.pi.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.Notice
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.components.piSurface
import app.pi.ui.components.rememberPiClipboard
import app.pi.ui.extension.ExtensionSpans
import app.pi.ui.extension.chromeSpans
import app.pi.ui.extension.chromeText
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.delay

private const val COLLAPSE_LINE_LIMIT = 4
private const val COLLAPSE_CHAR_LIMIT = 180

/**
 * 聊天流内的状态/通知块（对齐官方 Pi `chatContainer` 中的 `showStatus` / `showWarning` / `showError`）：
 * - 短普通通知保持极轻单行样式；
 * - 警告/错误与长通知使用 12dp 统一陶瓷卡 + 内嵌圆角语义竖轨 + Lucide 徽章图标；
 * - 完整保留扩展 ANSI 样式，支持触感一键复制与长按复制纯文本（自动去 ANSI 码）。
 */
@Composable
fun NoticeBlock(
    item: Notice,
    modifier: Modifier = Modifier,
    showTimestamps: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val clipboard = rememberPiClipboard()
    val displayRaw = item.text.ifEmpty { tr("（无内容）", "(Empty)") }
    val spans = remember(displayRaw) { chromeSpans(displayRaw) }
    val plainText = remember(item.text) { chromeText(item.text) }
    val lineCount = remember(plainText) {
        if (plainText.isEmpty()) 1 else plainText.count { it == '\n' } + 1
    }
    val collapsible = lineCount > COLLAPSE_LINE_LIMIT || plainText.length > COLLAPSE_CHAR_LIMIT
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    var copied by remember(item.key) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    val copyPlainText: () -> Unit = {
        if (plainText.isNotEmpty()) {
            clipboard.copy(plainText)
            copied = true
        }
    }

    val iconColor = when (item.tone) {
        Notice.Tone.Info -> palette.muted
        Notice.Tone.Warning -> palette.warning
        Notice.Tone.Error -> palette.error
    }
    val iconVector = when (item.tone) {
        Notice.Tone.Info -> PiIcons.Info
        Notice.Tone.Warning -> PiIcons.Warning
        Notice.Tone.Error -> PiIcons.Error
    }
    val textColor = when (item.tone) {
        Notice.Tone.Info -> if (collapsible) palette.text else palette.muted
        Notice.Tone.Warning, Notice.Tone.Error -> palette.text
    }
    val framed = item.tone != Notice.Tone.Info || collapsible
    val hasAccentBar = item.tone == Notice.Tone.Warning || item.tone == Notice.Tone.Error
    val bg = remember(palette, item.tone, collapsible) {
        when {
            item.tone == Notice.Tone.Warning -> lerp(palette.cardBg, palette.warning, 0.048f)
            item.tone == Notice.Tone.Error -> lerp(palette.cardBg, palette.error, 0.048f)
            collapsible -> lerp(palette.cardBg, palette.accent, 0.025f)
            else -> Color.Transparent
        }
    }
    val borderColor = when {
        item.tone == Notice.Tone.Warning -> palette.warning.copy(alpha = 0.28f)
        item.tone == Notice.Tone.Error -> palette.error.copy(alpha = 0.28f)
        collapsible -> palette.borderMuted.copy(alpha = 0.48f)
        else -> null
    }

    val actions = remember(plainText, item.key) {
        if (plainText.isEmpty()) {
            emptyList()
        } else {
            listOf(BlockAction(tr("复制", "Copy"), copyPlainText))
        }
    }

    BlockActionMenu(actions = actions) {
        BlockColumn(modifier) {
            val containerModifier = Modifier
                .fillMaxWidth()
                .then(
                    if (framed) {
                        Modifier.piSurface(
                            depth = PiDepth.Flat,
                            shape = PiShapes.cardInner,
                            containerColor = bg,
                            borderColor = borderColor,
                            borderWidth = PiSpacing.hairlineThin,
                        )
                    } else {
                        Modifier
                    },
                )
                .then(
                    if (collapsible) {
                        Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = if (expanded) tr("收起通知", "Collapse notice") else tr("展开通知", "Expand notice"),
                        ) {
                            PiTactile.tick(view)
                            expanded = !expanded
                        }
                    } else {
                        Modifier
                    },
                )
                .then(
                    if (hasAccentBar) {
                        Modifier.drawBehind {
                            val barW = 2.5.dp.toPx()
                            val insetV = 8.dp.toPx()
                            val barH = (size.height - insetV * 2f).coerceAtLeast(10.dp.toPx())
                            drawRoundRect(
                                color = iconColor.copy(alpha = 0.85f),
                                topLeft = Offset(4.dp.toPx(), (size.height - barH) / 2f),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                            )
                        }
                    } else {
                        Modifier
                    },
                )

            Column(
                modifier = containerModifier.padding(
                    start = when {
                        hasAccentBar -> 13.dp
                        framed -> 11.dp
                        else -> 2.dp
                    },
                    end = if (framed) 10.dp else 2.dp,
                    top = if (framed) 9.dp else 3.dp,
                    bottom = if (framed) 9.dp else 3.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = if (collapsible || lineCount > 1) Alignment.Top else Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = if (collapsible || lineCount > 1) 1.dp else 0.dp)
                            .size(19.dp)
                            .clip(CircleShape)
                            .background(iconColor.copy(alpha = if (item.tone == Notice.Tone.Info) 0.11f else 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = iconVector,
                            contentDescription = null,
                            modifier = Modifier.size(11.dp),
                            tint = iconColor,
                        )
                    }

                    ExtensionSpans(
                        spans = spans,
                        defaultColor = textColor,
                        style = PiTheme.text.meta,
                        modifier = Modifier.weight(1f),
                        maxLines = if (collapsible && !expanded) COLLAPSE_LINE_LIMIT else Int.MAX_VALUE,
                        overflow = if (collapsible && !expanded) TextOverflow.Ellipsis else TextOverflow.Clip,
                        richStyle = true,
                    )

                    if (plainText.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .piInteractiveBackground(
                                    color = if (copied) palette.success.copy(alpha = 0.14f) else Color.Transparent,
                                    shape = RoundedCornerShape(6.dp),
                                    role = Role.Button,
                                    onClickLabel = tr("复制通知", "Copy notice"),
                                    pressedScale = PiMotion.pressScaleStrong,
                                    haptic = PiHaptic.Confirm,
                                    onClick = copyPlainText,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (copied) PiIcons.Check else PiIcons.Copy,
                                contentDescription = tr("复制", "Copy"),
                                tint = if (copied) palette.success else palette.muted.copy(alpha = 0.68f),
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }

                    if (showTimestamps) {
                        Text(
                            text = formatClock(item.ts),
                            style = PiTheme.text.monoSmall,
                            color = palette.metaOnCanvas,
                        )
                    }
                }

                if (collapsible) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 27.dp),
                        horizontalArrangement = Arrangement.Start,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ExpandLabel(
                            expanded = expanded,
                            expandText = if (lineCount > COLLAPSE_LINE_LIMIT) {
                                tr("展开全部（共 $lineCount 行）", "Expand all ($lineCount lines)")
                            } else {
                                tr("展开全部", "Expand all")
                            },
                            collapseText = tr("收起", "Collapse"),
                            color = palette.accent,
                        )
                    }
                }
            }
        }
    }
}
