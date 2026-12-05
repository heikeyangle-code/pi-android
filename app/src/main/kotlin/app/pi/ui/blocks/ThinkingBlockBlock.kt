package app.pi.ui.blocks

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.ThinkingBlock
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiThinkingLevel

/** 扩展给折叠思考块定的标题（已去掉颜色码）；null = 用 App 自己的措辞。 */
val LocalThinkingLabel = staticCompositionLocalOf<String?> { null }

/** 是否正渲染在「专注折叠」展开的时间轴内（外层节点已绘制状态圆点，避免思考行出现双圆点）。 */
internal val LocalInActivitySpine = staticCompositionLocalOf { false }

/**
 * 思考块：一行低调的灰色元信息，不是卡片。
 *
 * 没有底色、没有描边，只有一个小色点（等级色，思考中呼吸）+「思考中… / 已思考 12s」+ 等级 + 箭头，
 * 全部用 muted 色，读正文时几乎感觉不到它。展开后正文缩进一条细竖线，字号略小。
 *
 * 性能：展开/收起用 [AnimatedVisibility]，只在切换的那一下做高度动画；流式期间正文增长
 * **不**触发动画（以前整卡挂 `animateContentSize`，每个 token 都会启动一次 160ms 尺寸动画，
 * 并和列表的贴底跟随互相拉扯）。呼吸点的透明度只在 `graphicsLayer` 里读，不触发重组。
 */
@Composable
fun ThinkingBlockBlock(
    item: ThinkingBlock,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
) {
    val palette = PiTheme.palette
    val inActivitySpine = LocalInActivitySpine.current
    var expanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    val pen = palette.thinking(item.level ?: "medium")
    val levelLabel = item.level?.takeIf { it.isNotBlank() }?.let { PiThinkingLevel.fromWire(it).label }
    val custom = LocalThinkingLabel.current
    val duration = if (item.streaming) null else item.elapsedMs?.let { formatDuration(it) }
    val headline = custom ?: when {
        item.streaming -> tr("思考中…", "Thinking…")
        duration != null -> tr("已思考 $duration", "Thought for $duration")
        else -> tr("已思考", "Thought")
    }

    val pulse: State<Float>? = if (!inActivitySpine && item.streaming && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "think-pulse").animateFloat(
            initialValue = 0.25f,
            targetValue = 0.9f,
            animationSpec = infiniteRepeatable(
                animation = tween(THINK_PULSE_MS, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "think-pulse-alpha",
        )
    } else {
        null
    }
    val turn by animateFloatAsState(if (expanded) 90f else 0f, PiMotion.tweenQuick(), label = "think-chevron")
    val muted = palette.muted

    BlockColumn(modifier) {
        ToggleContent(expanded = expanded, onToggle = { expanded = !expanded }) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        // 层级差就是状态：流式思考是这一屏的焦点（Raised + 思考等级语义色描边/淡底），
                        // 已定稿回落成 Flat 芯片 —— 安静但有形，不再是一行裸字。
                        // 高度守恒：仍是「内容 18dp + 上下各 4dp」，只多了左右内边距。
                        .piSurface(
                            depth = if (item.streaming) PiDepth.Raised else PiDepth.Flat,
                            shape = PiShapes.cardInner,
                            containerColor = if (item.streaming) {
                                lerp(palette.pageBg, pen, 0.10f)
                            } else {
                                lerp(palette.pageBg, palette.cardBg, 0.35f)
                            },
                            borderColor = if (item.streaming) pen.copy(alpha = 0.38f) else null,
                            borderWidth = if (item.streaming) PiSpacing.hairlineThin else 0.dp,
                        )
                        .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!inActivitySpine) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .graphicsLayer { alpha = pulse?.value ?: 0.6f }
                                .clip(CircleShape)
                                .background(pen),
                        )
                    }
                    Text(
                        text = headline,
                        style = PiType.caption,
                        // 焦点靠墨色（流式）而不是加粗：思考等级色只走圆点 / 描边 / 淡底。
                        color = if (item.streaming) palette.text else palette.metaOnCanvas,
                        maxLines = 1,
                    )
                    if (levelLabel != null) {
                        Text(
                            text = levelLabel,
                            style = PiType.monoSmall,
                            color = palette.dim,
                            maxLines = 1,
                        )
                    }
                    Icon(
                        imageVector = PiIcons.ChevronRight,
                        contentDescription = if (expanded) tr("收起思考", "Collapse thinking") else tr("展开思考", "Expand thinking"),
                        modifier = Modifier
                            .size(14.dp)
                            .graphicsLayer { rotationZ = turn },
                        tint = palette.dim,
                    )
                }
                // LazyColumn 内不做多帧高度缩展动画（与 ToolCard 一致）：
                // 避免 150ms shrinkVertically 与收起锚点（TranscriptRowAnchor.onCollapse）及
                // 触底跟随（TailFollow）互相拉扯，确保展开/收起与流式增长同时进行时零跳动、零闪烁。
                if (expanded) {
                    val transform = app.pi.ui.extension.LocalMarkdownTransform.current
                    val transformed by androidx.compose.runtime.produceState(item.text, item.key, item.text, item.streaming, transform) {
                        value = if (item.streaming || item.text.isEmpty() || transform == null) {
                            item.text
                        } else {
                            transform.transform(item.text, "assistant-thinking", item.key)
                        }
                    }
                    val bodyText = transformed.ifEmpty {
                        if (item.streaming) tr("正在思考…", "Thinking…") else tr("（无思考内容）", "(No thinking content)")
                    }
                    val baseProfile = PiTheme.typography
                    val thinkingProfile = androidx.compose.runtime.remember(baseProfile) { baseProfile.forThinking() }
                    val bodyColor = palette.thinkingBodyOnCanvas.copy(alpha = 0.84f)
                    val bodyContent: @Composable () -> Unit = {
                        androidx.compose.runtime.CompositionLocalProvider(
                            app.pi.ui.theme.LocalPiTypographyProfile provides thinkingProfile,
                            app.pi.ui.theme.LocalPiTextStyles provides thinkingProfile.styles,
                        ) {
                            app.pi.ui.render.PiMarkdownText(
                                markdown = bodyText,
                                textColor = bodyColor,
                                streaming = item.streaming,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp, bottom = 2.dp)
                                    .drawBehind {
                                        drawRoundRect(
                                            color = muted.copy(alpha = 0.28f),
                                            topLeft = Offset(0f, 0f),
                                            size = Size(THINK_STRIPE_WIDTH.toPx(), size.height),
                                            cornerRadius = CornerRadius(THINK_STRIPE_WIDTH.toPx() / 2f),
                                        )
                                    }
                                    .padding(start = THINK_BODY_INDENT),
                            )
                        }
                    }
                    // 流式期间不包裹 SelectionContainer，避免每个思考 token 都触发选择注册表重算与闪烁。
                    if (item.streaming) {
                        bodyContent()
                    } else {
                        SelectableContent { bodyContent() }
                    }
                }
            }
        }
    }
}

private val THINK_STRIPE_WIDTH = 2.dp

/** 思考圆点的呼吸周期：一次状态动画的时长，不是手势曲线，保留原值。 */
private const val THINK_PULSE_MS = 900

internal val THINK_BODY_INDENT = 11.dp
