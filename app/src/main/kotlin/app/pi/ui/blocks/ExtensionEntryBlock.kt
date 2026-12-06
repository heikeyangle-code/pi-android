package app.pi.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.ExtensionEntry
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piSurface
import app.pi.ui.extension.LocalEntryRenderer
import app.pi.ui.extension.RenderedAnsiBlock
import app.pi.ui.extension.chromeText
import app.pi.ui.extension.panelRows
import app.pi.ui.extension.trimEmptyEdgeLines
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * 扩展自己的 `custom` 会话条目：按扩展通过 `registerEntryRenderer` 注册的渲染器呈现，
 * 与 `HookMessageBlock` 共用 12dp 一体化陶瓷卡片、扩展图标徽章与清晰正文区的统一视觉语言。
 */
@Composable
fun ExtensionEntryBlock(
    item: ExtensionEntry,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
) {
    val renderer = LocalEntryRenderer.current
    val view = LocalView.current
    var expanded by rememberSaveable(item.key, defaultExpanded) { mutableStateOf(defaultExpanded) }
    val lines by produceState<List<String>?>(null, item.key, item.data, expanded, renderer) {
        value = renderer?.render(item, expanded) ?: value
    }
    val shown = lines ?: return
    val cleaned = remember(shown) { trimEmptyEdgeLines(panelRows(shown)) }
    if (cleaned.isEmpty()) return
    val plainCopy = remember(cleaned) { cleaned.joinToString("\n") { chromeText(it) } }
    val collapsible = cleaned.size > COLLAPSED_ENTRY_LINES
    val palette = PiTheme.palette
    val headerBg = remember(palette) { lerp(palette.cardBg, palette.text, 0.032f) }

    ToolActionMenu(command = null, output = plainCopy, fullOutputPath = null) {
        BlockColumn(modifier) {
            SelectableContent {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = PiShapes.cardInner,
                            containerColor = palette.cardBg,
                            borderColor = palette.borderMuted.copy(alpha = 0.52f),
                            borderWidth = PiSpacing.hairlineThin,
                        ),
                ) {
                    ToggleContent(
                        expanded = expanded,
                        onToggle = {
                            PiTactile.tick(view)
                            expanded = !expanded
                        },
                        enabled = collapsible,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(headerBg)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(palette.customMessageLabel.copy(alpha = 0.13f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = PiIcons.Extension,
                                    contentDescription = null,
                                    modifier = Modifier.size(11.dp),
                                    tint = palette.customMessageLabel,
                                )
                            }
                            Text(
                                text = item.customType.ifEmpty { "extension" },
                                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                                color = palette.customMessageLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (collapsible) ExpandLabel(expanded)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(PiSpacing.hairlineThin)
                                .background(palette.borderMuted.copy(alpha = 0.34f)),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            RenderedAnsiBlock(
                                lines = shown,
                                expanded = expanded,
                                collapsedLimit = COLLAPSED_ENTRY_LINES,
                                expandHint = { hidden -> tr("还有 $hidden 行，点击展开", "$hidden more lines, tap to expand") },
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val COLLAPSED_ENTRY_LINES = 4
