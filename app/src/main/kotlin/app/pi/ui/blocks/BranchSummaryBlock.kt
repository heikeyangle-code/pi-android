package app.pi.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.BranchSummary
import app.pi.ui.components.PiBilledCostLine
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piSurface
import app.pi.ui.render.PiMarkdownText
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * `branch-summary` 分支摘要卡：
 * 一体化 12dp 陶瓷卡片（淡紫语义顶栏 + 分支树图标 + 跳转指示 / 独立展开控制 + 细分割线 + 摘要正文）。
 * 点顶栏跳转分支（当宿主提供 [onClick] 时），点右侧「展开/收起」在原地阅读完整摘要。
 */
@Composable
fun BranchSummaryBlock(
    item: BranchSummary,
    modifier: Modifier = Modifier,
    onClick: ((BranchSummary) -> Unit)? = null,
    showBilledCost: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }

    val bodyBg = remember(palette) { lerp(palette.cardBg, palette.customMessageBg, 0.28f) }
    val headerBg = remember(palette) { lerp(palette.cardBg, palette.customMessageBg, 0.52f) }
    val borderColor = remember(palette) {
        lerp(palette.borderMuted, palette.customMessageLabel, 0.22f).copy(alpha = 0.54f)
    }
    val dividerColor = remember(palette) {
        lerp(palette.borderMuted, palette.customMessageLabel, 0.16f).copy(alpha = 0.34f)
    }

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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(headerBg)
                        .clickable(
                            onClickLabel = if (onClick != null) tr("跳转分支", "Jump to branch") else tr("展开摘要", "Expand summary"),
                        ) {
                            PiTactile.tick(view)
                            if (onClick != null) onClick(item) else expanded = !expanded
                        }
                        .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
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
                            imageVector = PiIcons.Tree,
                            contentDescription = null,
                            modifier = Modifier.size(11.dp),
                            tint = palette.customMessageLabel,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CardChip(
                                text = tr("分支摘要", "Branch Summary"),
                                color = palette.customMessageLabel,
                            )
                            val branchId = item.branchId
                            if (!branchId.isNullOrBlank()) {
                                Text(
                                    text = branchId,
                                    style = PiTheme.text.monoSmall,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                        }
                    }
                    ExpandLabel(
                        expanded = expanded,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .toggleContent(expanded, {
                                PiTactile.tick(view)
                                expanded = !expanded
                            })
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }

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
                    if (expanded) {
                        val transform = app.pi.ui.extension.LocalMarkdownTransform.current
                        val transformedSummary by produceState(item.summary, item.key, item.summary, transform) {
                            value = if (item.summary.isEmpty() || transform == null) {
                                item.summary
                            } else {
                                transform.transform(item.summary, "summary", item.key)
                            }
                        }
                        PiMarkdownText(
                            markdown = transformedSummary.ifEmpty { tr("（无摘要）", "(No summary)") },
                            modifier = Modifier.fillMaxWidth(),
                            textColor = palette.customMessageText,
                            immediate = true,
                        )
                    } else {
                        ProseText(
                            text = item.summary.ifEmpty { tr("（无摘要）", "(No summary)") },
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.customMessageText,
                            maxLines = COLLAPSED_SUMMARY_LINES,
                        )
                    }
                }
            }
        }
        if (showBilledCost) {
            PiBilledCostLine(
                label = "Branch summary",
                usage = item.usage,
                modifier = Modifier.fillMaxWidth().padding(top = PiSpacing.tiny),
            )
        }
    }
}

private const val COLLAPSED_SUMMARY_LINES = 2
