package app.pi.ui.screens

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import app.pi.i18n.tr
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import app.pi.protocol.TranscriptItem
import app.pi.protocol.UserMessage
import app.pi.ui.chat.TailFollow
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.PiTactile
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import androidx.compose.ui.platform.LocalView

/**
 * Unobtrusive floating capsule shown near the top edge ONLY while an older active-branch SDK page
 * is actively loading or when a page fetch failed and needs a manual retry. Never occupies a
 * `LazyColumn` slot, so item indices and key anchoring remain completely undisturbed.
 */
@Composable
internal fun HistoryLoadStatusPill(
    loading: Boolean,
    errorReason: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val shape = RoundedCornerShape(999.dp)
    val isError = !loading && errorReason != null
    val bg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f)
    val borderColor = if (isError) palette.error.copy(alpha = 0.45f) else palette.borderMuted.copy(alpha = 0.65f)
    Row(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(PiSpacing.hairlineThin, borderColor, shape)
            .then(
                if (isError) {
                    Modifier.clickable(
                        onClickLabel = tr("重试加载更早记录", "Retry loading earlier history"),
                        onClick = onRetry,
                    )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loading) {
            PiSpinner(size = 13.dp, strokeWidth = 1.6.dp, color = palette.muted)
            Text(
                text = tr("正在加载更早记录…", "Loading earlier…"),
                style = PiTheme.text.meta,
                color = palette.muted,
                maxLines = 1,
            )
        } else if (errorReason != null) {
            Text(
                text = errorReason,
                style = PiTheme.text.meta,
                color = palette.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = tr("重试", "Retry"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                color = palette.accent,
                maxLines = 1,
            )
        }
    }
}

/**
 * The palette is open exactly while the first token is still being typed: the
 * draft starts with `/` and no whitespace has been typed yet. Returns the query, or
 * null when the palette should be hidden.
 */
internal fun paletteQueryOf(draft: String): String? {
    val trimmed = draft.trimStart()
    if (!trimmed.startsWith("/")) return null
    if (trimmed.any { it.isWhitespace() }) return null
    return trimmed.removePrefix("/")
}


/**
 * The 0-based index of the user-message row [key] among the list's user-message
 * rows, or -1 when the list does not hold it.
 *
 * This is the app-side half of pi's fork list order: `getUserMessagesForForking`
 * walks the session's entries in file order and keeps every user message with
 * text (`core/agent-session.ts:3309-3327`), and a transcript row is projected
 * from one of those same entries, so the two orders agree. It is derived on
 * demand — the callback runs once per long press — rather than kept as a map
 * that a streaming publication would rebuild on every chunk (the append-only
 * cost this screen already went out of its way to avoid, see `userRowIndices`).
 *
 * The caller in the ViewModel trusts the value only together with the row's own
 * text, because one entry can project no user row at all (`Transcript.kt:2353-2368`).
 */
internal fun userMessageOrdinal(items: List<TranscriptItem>, key: String): Int {
    var ordinal = 0
    for (item in items) {
        if (item !is UserMessage) continue
        if (item.key == key) return ordinal
        ordinal++
    }
    return -1
}


/**
 * How long the composer waits before asking for `@` mention candidates.
 *
 * pi debounces this trigger by 20 ms and then spawns `fd` in its own process
 * (`packages/tui/src/components/editor.ts:251`, `:2362-2385`). Here the lookup is a
 * whole guest process (`ui/chat/PiMentionSource.kt`), so the wait is longer on
 * purpose. It is a delay, not a different answer: the debounce only decides *when*
 * the query runs, and a superseded query's result is dropped rather than shown.
 * No measured latency is claimed for that guest process - there is no device here.
 */
internal const val MENTION_DEBOUNCE_MS: Long = 150L

/** 参数补全的防抖：每个按键都去问扩展太吵，停 120 ms 再问；旧应答由 ViewModel 丢弃。 */
internal const val ARG_COMPLETION_DEBOUNCE_MS: Long = 120L

/**
 * How many row keys are remembered as "an older history page has just prepended this row, and
 * it has never been measured" — the gate for the one synchronous markdown parse a row may pay for
 * (`LocalPiMarkdownImmediate`). Bounded so the set never grows with the session.
 */
internal const val FRESH_ROW_KEYS_MAX = 200


internal data class TailObservation(
    val revision: Int,
    val renderedCount: Int,
    val poke: Long,
    val totalItems: Int,
    val firstVisibleIndex: Int,
    val firstVisibleOffsetPx: Int,
    val lastVisibleIndex: Int,
    val lastVisibleOffsetPx: Int,
    val lastVisibleSizePx: Int,
    val viewportEndOffsetPx: Int,
    val afterContentPaddingPx: Int,
    val isScrollInProgress: Boolean,
    val atBottom: Boolean,
)

/**
 * 极简空对话欢迎画布（纯静态无状态组件，零修改官方 Pi SDK）：
 *  - `80dp` 双层纸面留白框承载自定义 Pi 形象徽标，在深/浅主题下立体克制；
 *  - 一行按本地时段自然问候（工作区、模型与引擎状态均由顶栏/底栏承载，零冗余动画与重组）。
 */
private val WELCOME_EMBLEM_OUTER_SHAPE = RoundedCornerShape(24.dp)
private val WELCOME_EMBLEM_INNER_SHAPE = RoundedCornerShape(21.dp)

@Composable
internal fun ChatEmptyWelcome(
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val emblemOuterShape = WELCOME_EMBLEM_OUTER_SHAPE
    val emblemInnerShape = WELCOME_EMBLEM_INNER_SHAPE
    val cardBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerLow else palette.cardBg
    val hairline = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.80f)
    val hour = remember { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) }
    val greeting = when (hour) {
        in 5..11 -> tr("早上好，想从哪开始？", "Good morning. Where shall we start?")
        in 12..13 -> tr("中午好，想聊点什么？", "Good afternoon. What's on your mind?")
        in 14..17 -> tr("下午好，想聊点什么？", "Good afternoon. What's on your mind?")
        in 18..22 -> tr("晚上好，想聊点什么？", "Good evening. What's on your mind?")
        else -> tr("夜深了，想聊点什么？", "Up late. What's on your mind?")
    }

    Column(
        modifier = modifier
            .padding(horizontal = 32.dp)
            .padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.drawBehind {
                val auraRadius = size.maxDimension * 1.18f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            palette.accent.copy(alpha = if (isDark) 0.08f else 0.055f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = auraRadius,
                    ),
                    radius = auraRadius,
                )
            },
        ) {
            androidx.compose.material3.Surface(
                shape = emblemOuterShape,
                color = cardBg,
                shadowElevation = if (isDark) 0.dp else 6.dp,
                border = androidx.compose.foundation.BorderStroke(PiSpacing.hairlineThin, hairline),
            ) {
                androidx.compose.foundation.Image(
                    painter = androidx.compose.ui.res.painterResource(id = app.pi.R.drawable.pi_welcome_emblem),
                    contentDescription = tr("Pi 形象图标", "Pi emblem"),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier
                        .padding(3.dp)
                        .size(80.dp)
                        .clip(emblemInnerShape),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = greeting,
            style = app.pi.ui.components.PiType.title.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.25).sp,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ScrollArrowButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    unreadCount: Int = 0,
    dimmed: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh),
        label = "scrollBtnScale",
    )
    val hasUnread = unreadCount > 0
    val targetAlpha = when {
        pressed || hasUnread -> 1f
        dimmed -> 0.36f
        else -> 0.92f
    }
    val smoothAlpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = androidx.compose.animation.core.tween(240),
        label = "scrollBtnAlpha",
    )
    val shape = RoundedCornerShape(999.dp)
    val containerBg = if (hasUnread) palette.accent else palette.cardBg.copy(alpha = 0.94f)
    val borderColor = if (hasUnread) palette.accent else palette.borderMuted.copy(alpha = 0.72f)
    val fg = if (hasUnread) palette.contrastOn(palette.accent) else palette.text.copy(alpha = 0.85f)
    Row(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = smoothAlpha
            }
            .clip(shape)
            .background(containerBg)
            .border(
                width = PiSpacing.hairlineThin,
                color = borderColor,
                shape = shape,
            )
            .clickable(
                interactionSource = interaction,
                indication = ripple(color = palette.accent),
                onClickLabel = label,
                onClick = {
                    PiTactile.tick(view)
                    onClick()
                },
            )
            .padding(
                horizontal = if (hasUnread) 11.dp else 8.dp,
                vertical = 7.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(16.dp),
            tint = fg,
        )
        if (hasUnread) {
            Text(
                text = if (unreadCount > 99) "99+" else "$unreadCount",
                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = fg,
                maxLines = 1,
            )
        }
    }
}

internal val TailFollowSaver: Saver<TailFollow, Any> = listSaver(
    save = { it.savedState() },
    restore = { saved -> TailFollow.fromSavedState(saved) },
)
