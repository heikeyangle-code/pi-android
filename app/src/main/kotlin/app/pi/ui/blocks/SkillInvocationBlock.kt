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
import app.pi.protocol.SkillInvocation
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piSurface
import app.pi.ui.render.PiMarkdownText
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * `skill-invocation` 技能调用卡：
 * 一体化 12dp 陶瓷卡片（淡紫语义顶栏 + 图标徽章 + `/skill:name` + 细分割线 + Markdown 正文区），
 * 折叠态轻盈收束为单行头栏，长按可复制完整技能正文。
 */
@Composable
fun SkillInvocationBlock(
    item: SkillInvocation,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    var expanded by rememberSaveable(item.key, defaultExpanded) { mutableStateOf(defaultExpanded) }
    val skillTitle = "/skill:" + item.skillName.ifEmpty { tr("未知技能", "unknown") }
    val bodyBg = remember(palette) { lerp(palette.cardBg, palette.customMessageBg, 0.28f) }
    val headerBg = remember(palette) { lerp(palette.cardBg, palette.customMessageBg, 0.52f) }
    val borderColor = remember(palette) {
        lerp(palette.borderMuted, palette.customMessageLabel, 0.22f).copy(alpha = 0.54f)
    }
    val dividerColor = remember(palette) {
        lerp(palette.borderMuted, palette.customMessageLabel, 0.16f).copy(alpha = 0.34f)
    }

    ToolActionMenu(command = skillTitle, output = item.body, fullOutputPath = null) {
        BlockColumn(modifier) {
            SelectableContent {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = PiShapes.cardInner,
                            containerColor = bodyBg,
                            borderColor = borderColor,
                            borderWidth = PiSpacing.hairlineThin,
                        ),
                ) {
                    ToggleContent(
                        expanded = expanded,
                        onToggle = {
                            PiTactile.tick(view)
                            expanded = !expanded
                        },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(headerBg)
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(palette.customMessageLabel.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = PiIcons.Sparkles,
                                    contentDescription = null,
                                    modifier = Modifier.size(11.dp),
                                    tint = palette.customMessageLabel,
                                )
                            }
                            CardChip(
                                text = tr("技能", "Skill"),
                                color = palette.customMessageLabel,
                            )
                            Text(
                                text = skillTitle,
                                modifier = Modifier.weight(1f),
                                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                                color = palette.customMessageText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            ExpandLabel(expanded)
                        }
                        if (expanded) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(PiSpacing.hairlineThin)
                                    .background(dividerColor),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                PiMarkdownText(
                                    markdown = item.body.ifEmpty { tr("（技能没有正文）", "(Empty skill body)") },
                                    modifier = Modifier.fillMaxWidth(),
                                    textColor = palette.customMessageText,
                                    immediate = true,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
