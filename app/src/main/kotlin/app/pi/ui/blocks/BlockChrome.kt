package app.pi.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Shared chrome for the 14 conversation blocks.
 *
 * The page margin and the block rhythm belong to the `LazyColumn` that renders
 * the stream (spec §7.4: `assistant-text` 左右内边距 0): it supplies both the
 * horizontal content padding and the vertical arrangement, so a block that
 * padded itself as well doubled the margin (F11 in `docs/rendering-review.md`).
 * Colour always comes from [PiTheme.palette].
 *
 * v2's rhythm is **8**, not 16 (`06 §2`「块间距 8」, decision D1), and that number
 * lives at the one call site that owns it — the `LazyColumn`'s `spacedBy`
 * (`screens/ChatScreen.kt`). [BlockColumn]'s own `Arrangement` is the *inside* of
 * one block and stays on `PiSpacing.gutter` (6dp), exactly as spec §7.4 has it.
 */

/** The wrapper every block uses. Margins come from the list, not from here (F11). */
@Composable
internal fun BlockColumn(
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PiSpacing.gutter),
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

/** Machine output: always monospace (design rule 7 — "two voices"). */
@Composable
internal fun MonoText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        modifier = modifier,
        style = PiTheme.text.mono,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Human prose at the chat-text step, in the reading serif (all tiers) — the same face as the
 * expanded Markdown body: 这四个块（压缩摘要 / 钩子 / 分支摘要 / 错误）折叠时是这里、
 * 展开时是 `PiMarkdownText`，两边字族不同，点一下字体就换，所以统一。
 */
@Composable
internal fun ProseText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color? = null,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        modifier = modifier,
        // 跟随当前用户所选的阅读字体（Sans / Serif / Mono），避免折叠预览与展开后 Markdown 字体跳变。
        style = PiTheme.text.prose.copy(
            fontFamily = PiTheme.typography.proseFontFamily(),
            fontWeight = FontWeight.Normal,
        ),
        color = color ?: MaterialTheme.colorScheme.onSurface,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}


/** One action of a block's long-press menu. */
internal data class BlockAction(val label: String, val onSelect: () -> Unit)

/**
 * Makes everything below it a **system text-selection scope**.
 *
 * ## Why this exists, and why it is here
 *
 * Until this was added the app had no `SelectionContainer` at all
 * (`grep -rn "SelectionContainer" --include=*.kt app/src/main/kotlin` was 0 hits),
 * so *no* text on *any* screen could be selected: a long press anywhere in the
 * transcript opened the block-action menu and nothing else. The user's report was
 * exact — 「长按只能出现一个特别丑的框，是复制全部，没法用系统的自由复制呀」.
 *
 * The gesture cannot be shared. Compose detects selection inside the **text node**
 * (each `BasicText` below the registrar this container provides attaches its own
 * long-press/drag recogniser and consumes the pointer), while the block menu is a
 * `combinedClickable` on the *ancestor* box. Pointer events reach the deepest hit
 * node first, so text wins a long press that lands on text, and the ancestor still
 * wins one that lands on the card's own chrome. That split is not a workaround: it
 * is the split [BlockActionMenu]'s own design note already intended ("text keeps
 * the platform's selection … the *card* … carries the block actions") — it had
 * simply never been wired up.
 *
 * ## The trade-offs, stated rather than discovered later
 *
 *  - **Selection is per container.** Dragging a handle across two *different*
 *    scopes does not extend one selection into the other; the second scope starts
 *    its own. That is why the scope sits at the **block** rather than around each
 *    `Text`: one card is one scope, so a tool card's command line, its body and its
 *    footer can be selected in a single gesture. Cross-*row* selection (from one
 *    transcript item into the next) stays impossible — that is the `LazyColumn`'s
 *    per-item composition limit, and moving the scope would not fix it.
 *  - **A long press on selectable text does not open the block menu.** The two live on
 *    different targets and that is final: text keeps the platform's selection, and the
 *    card's own chrome (padding, margins) keeps the block menu. There used to be a
 *    ⋮ button beside every scoped block so the menu could not be missed; it is gone — see
 *    [BlockActionMenu] for the reason (it cost 32 dp of width on every row, which on a
 *    phone is width the transcript does not have).
 *  - **No nesting.** The scope is applied once per block, at the highest point that
 *    still excludes the other blocks, and [MonoText] / [ProseText] deliberately do
 *    *not* wrap themselves: an inner registrar silently shadows the outer one for
 *    its own node, which would fragment one card into several scopes.
 */
@Composable
internal fun SelectableContent(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    SelectionContainer(modifier = modifier, content = content)
}

/**
 * The card-level actions of `docs/pi-android-ui-spec.md` §4.8.
 *
 * Why a card long press rather than the spec's "long press on any text selects and
 * copies": on Android, long press *inside* selectable text already belongs to the
 * system selection handles + the floating Copy/Share bar, and stacking our own
 * recogniser on the same gesture makes both unreliable. So the two are split by
 * target: text keeps the platform's selection (now actually wired up, see
 * [SelectableContent]), and whatever is left of the *card* carries the block
 * actions.
 *
 * ## Why there is no ⋮ trigger
 *
 * There used to be one: because text takes the long press once a scope is in play, a
 * scoped block also drew a 32 dp ⋮ beside its content so the menu could not be missed.
 * It was removed on the user's own report — 「那三个点好像占了我的显示面积了…彻底删掉，
 * 恢复原来的显示面积。那些功能我试了，长按都能出来。大不了就是点空白的地方呗」 — and
 * that report was right on both counts: the button was a `Row { Box(weight 1f); button }`,
 * so **every** user message, assistant paragraph and tool card lost 32 dp of width, and
 * the long press on the card's chrome does still open the same menu (the user verified it
 * on the device). On a phone the width is worth more than the discoverability.
 *
 * So a block's actions are reachable exactly two ways: long-press the card's chrome, or
 * long-press a block that owns no selectable content (those never had a button).
 *
 * The menu is a plain drop-down: no animation, no scrim, no ripple, per the
 * project's no-decoration rule.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BlockActionMenu(
    actions: List<BlockAction>,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (actions.isEmpty()) {
        content()
        return
    }
    var open by remember { mutableStateOf(false) }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val view = LocalView.current
    Box(
        modifier.combinedClickable(
            onClickLabel = null,
            onLongClickLabel = tr("更多操作", "More actions"),
            onLongClick = {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                open = true
            },
            onClick = {},
        ),
    ) {
        content()
    }
    // 和消息的长按面同一个形态（底部面板 + 触感），而不是一个没有触感、锚点会跳的下拉菜单。
    if (open) {
        app.pi.ui.components.PiSheet(onDismiss = { open = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSpacing.pageHorizontal)
                    .padding(bottom = 18.dp),
            ) {
                Surface(
                    color = Color.Transparent,
                    contentColor = contentColorFor(app.pi.ui.components.PiSheetChromeMetrics.sheetCardBg),
                    shape = PiShapes.card,
                    modifier = Modifier
                        .fillMaxWidth()
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = PiShapes.card,
                            containerColor = app.pi.ui.components.PiSheetChromeMetrics.sheetCardBg,
                            borderColor = PiTheme.palette.borderMuted.copy(alpha = 0.48f),
                            borderWidth = PiSpacing.hairlineThin,
                        ),
                ) {
                    Column {
                        actions.forEachIndexed { index, action ->
                            if (index > 0) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp)
                                        .height(0.5.dp)
                                        .background(PiTheme.palette.borderMuted.copy(alpha = 0.45f)),
                                )
                            }
                            Text(
                                action.label,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        PiTactile.tick(view)
                                        open = false
                                        action.onSelect()
                                    }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                style = app.pi.ui.components.PiType.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The transcript card's corner radius.
 *
 * It used to be a private 14 dp, on the reasoning that the transcript's cards
 * "tighten" relative to the app's 16 dp card and that the two are not the same
 * component. That reasoning is what produced a chat transcript whose cards have a
 * visibly different corner from every other card in the app — the user reads that
 * as "the chat is a different product", not as "the chat is tighter".
 *
 * The transcript now shares the app's card radius ([PiShapes.card]) and the app's
 * material ([piSurface]). The tool card keeps its own tighter
 * [app.pi.ui.blocks.TOOL_CARD_SHAPE] because it is an *inner* surface, the way
 * [PiShapes.cardInner] is inner everywhere else.
 */
internal val BlockCardShape = PiShapes.card

/**
 * A tonal container card: v2's 10dp radius, no elevation, palette colour.
 *
 * **The card body is one text-selection scope** ([SelectableContent]). Every card
 * block — tool cards, the diff card, the error card, compaction, branch summaries,
 * hook messages, skills, the path list — gets selection from this one place, which
 * is also why the scope is here and not in [MonoText]/[ProseText]: one card must
 * stay one scope, or a drag that starts on the command line could not reach the
 * body below it. The card's own tap gesture (`Modifier.toggleContent`) is on the
 * `Surface` *outside* the scope and is unaffected — a tap is not consumed by a
 * selection, only a long press is.
 *
 * @param shape the container's corner radius. Defaults to [BlockCardShape] (`06 §2`'s
 *   10 dp); the tool card passes its own 8 dp because v2 tightens *that* card, and the
 *   diff card now passes the same 8 dp (it sits beside the `edit` card it came from).
 *   The 10 dp default is shared by the error and custom cards.
 * @param depth the material level. [PiDepth.Flat] stays the default — the transcript's
 *   cards are content inside a conversation, so a settled row casts nothing — and a card
 *   whose *state* is the focus (a running tool call) passes [PiDepth.Raised] to float
 *   above the rows it sits between. That difference is the whole hierarchy: Flat content,
 *   Raised focus.
 */
@Composable
internal fun BlockCard(
    color: Color,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    /**
     * The card's interior padding. The default is `06 §2`「卡片内 12px」; the tool
     * card and the diff card pass their own `PaddingValues(horizontal = 10.dp)`
     * because v2 gives their rows `padding:7px 10px` / `0 10px 8px` — a 10 dp
     * horizontal inset, not the default card's 12.
     */
    padding: PaddingValues = PaddingValues(PiSpacing.cardPadding),
    shape: Shape = BlockCardShape,
    depth: PiDepth = PiDepth.Flat,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .piSurface(
                // The transcript's cards are content inside a conversation, not
                // surfaces floating over it: Flat means "no shadow", so a row that
                // scrolls under another never casts onto it and no extra render
                // layer is spent on a card that fills the width.
                depth = depth,
                shape = shape,
                containerColor = color,
                borderColor = borderColor,
                borderWidth = PiSpacing.hairline,
            ),
        shape = shape,
        // The material is drawn by `piSurface`; the Surface is kept for the two
        // jobs it does that are not drawing — the shape clip and the content-colour
        // / text-style locals its children read.
        color = Color.Transparent,
        contentColor = contentColorFor(color),
    ) {
        SelectableContent {
            Column(
                modifier = Modifier.padding(padding),
                verticalArrangement = Arrangement.spacedBy(PiSpacing.gutter),
                content = content,
            )
        }
    }
}

/** `06 §2` 工具卡 / diff 卡: their rows inset 10 horizontally (`padding:7px 10px`). */
internal val BlockCardRowPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)

/**
 * The **tool** card's own row inset: `06 §2` 工具卡's `padding:7px 10px` verbatim — one
 * vertical dp taller than [BlockCardRowPadding].
 *
 * It is a second constant rather than a change to [BlockCardRowPadding] because that one is
 * shared with the diff card and the two extension sub-page cards
 * (`ui/extension/ExtensionPanels.kt`), and this
 * decision is about the tool card's own geometry: v2 gives its rows `7px 10px` and the app
 * had 6, which on a one-row card is 2 dp of the height this pass buys back. The horizontal
 * number is v2's own and is the same in both constants.
 */
internal val ToolCardRowPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)

/**
 * The 3dp state stripe. Height is explicit on purpose: filling a Row's height
 * would need intrinsic measurement, and a fixed bar is enough of an accent.
 *
 * `06 §2`'s stripe is `3px` wide with a `2px` radius — the values this already had,
 * which is why v2 changed nothing here beyond naming it.
 */
@Composable
internal fun AccentStripe(
    color: Color,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .width(PiSpacing.stripe)
            .height(height)
            .clip(RoundedCornerShape(2.dp))
            .background(color),
    )
}

/**
 * The one expand affordance: a word plus a state glyph. Text is required —
 * colour alone never carries the state.
 *
 * This is a **label**, not a hit target: pi's toggle is the content region (see
 * [ToggleContent]), so leaving this inert keeps one gesture per block instead of
 * a label-sized second one.
 *
 * v2 draws every `展开 / 收起` label in `muted` (`06 §3`: the thinking row, the diff
 * card, the custom card's head), not in the accent — the accent is not a
 * decoration, and an affordance that is always on screen should not compete with the
 * card's state colour. [color] exists for the one card whose label belongs to its
 * own tone: the error card's `详情`, which v2 paints `error`.
 *
 * @param color the label and chevron colour; `muted` by default, as v2 draws it.
 */
/**
 * 标题小药丸：一张「消息类」卡（扩展消息 / 技能 / 压缩 / 分支摘要）的身份。
 *
 * 以前这四张卡都是「竖条 + 一行等宽小字」，竖条在卡左边缘细细一道，和工具卡、思考卡的
 * 竖条混在一起，一眼分不出「这是哪一类」。现在身份写进一枚淡底药丸里（同色 16% 底 +
 * 同色字），和文字内容一起被读到；竖条留给真正需要拉警觉的卡（错误、警告）。
 */
@Composable
internal fun CardChip(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val shape = RoundedCornerShape(6.dp)
    Row(
        modifier = modifier
            .piSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = color.copy(alpha = 0.10f),
                borderColor = color.copy(alpha = 0.24f),
                borderWidth = 0.5.dp,
            )
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.5.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = color.copy(alpha = 0.90f),
            )
        } else {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(10.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(color.copy(alpha = 0.84f)),
            )
        }
        Text(
            text = text,
            style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ExpandLabel(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    expandText: String = tr("展开", "Expand"),
    collapseText: String = tr("收起", "Collapse"),
    color: Color? = null,
) {
    val tint = color ?: PiTheme.palette.muted
    val chevronAngle by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = PiMotion.tweenQuick(),
        label = "expand-label-chevron",
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = if (expanded) collapseText else expandText,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            maxLines = 1,
            softWrap = false,
        )
        Icon(
            imageVector = PiIcons.ChevronRight,
            contentDescription = null,
            modifier = Modifier
                .size(EXPAND_CHEVRON_SIZE)
                .graphicsLayer { rotationZ = chevronAngle },
            tint = tint,
        )
    }
}

/** v2's `展开 / 收起` chevron: `s={13}` (`direction-b-v2.html:911`, `:951`). */
private val EXPAND_CHEVRON_SIZE = 13.dp

/**
 * Where the row being composed sits in the transcript's list, handed down to the blocks
 * inside it.
 *
 * **What goes wrong without it.** A `LazyColumn` is anchored by `firstVisibleItemIndex`
 * plus `firstVisibleItemScrollOffset` — pixels *into* the first visible row — and by
 * nothing else. When that row shrinks on its own (the reader taps a tool card or a
 * thinking block to collapse it), the offset is not re-interpreted against the new
 * height: the measure pass consumes it against the rows that follow and advances the
 * first visible item past the card
 * (`LazyListMeasure.kt:232-247`: `currentMainAxisOffset <= minOffset` ⇒
 * `currentFirstItemIndex = index + 1`), and when the content no longer fills the
 * viewport it composes *backwards* instead (`:250-272`). So the reader lands wherever
 * their old pixel offset happens to fall in the **new** geometry: the card they had
 * scrolled into disappears above the fold and its own collapse is not what they see.
 * That is the reported 「收回之后停在最后滑动到的位置，不是工具卡原来的位置」.
 *
 * **Why asking for the row again is the fix.** `requestScrollToItem(index, 0)` asks
 * for the row whose height is about to change to keep its **start** at the viewport's
 * start: the row's top stays put (at most a jump upward of the pixels already scrolled
 * past it), the collapse happens under it, and the rows after it land where they now
 * belong. It is applied by the next measure pass, and that pass is the same one that
 * measures the collapsed card, so nothing is drawn twice: no extra frame, no animation,
 * no scroll session (`requestScrollToItem` starts none by design).
 *
 * Only a **collapse** can need this: expanding does not move the row's top, so an
 * expanded row's start is already where it was.
 *
 * **While the follow is armed it is the follow's call, not this one.** pi re-pins to the
 * end whenever the content's height changes under an armed follow
 * (`scroll-view.ts:189-201`, `updateLayout`), so a collapse there keeps the newest row in
 * view — that is the position the reader chose, and a second owner asking for this row's
 * top would be the two-effects-fighting bug the follow's own KDoc is about. The anchor
 * therefore stands down while [isFollowing] answers true: it owns the case the follow
 * cannot (a paused reader who scrolled into a row and collapsed it).
 *
 * @param index the row's index **in the list** (`itemsIndexed`'s index), not in the
 *   transcript, because that is the coordinate `requestScrollToItem` takes.
 * @param isFollowing the transcript's live follow state (`ChatScreen`'s `following`).
 *   A lambda, not a value, because the click handler runs long after this object was
 *   built and the follow is re-armed and paused by the user's own scrolling.
 */
internal class TranscriptRowAnchor(
    private val listState: LazyListState,
    private val index: Int,
    private val isFollowing: () -> Boolean,
    private val onLocalLayoutToggle: () -> Unit = {},
    private val onEvictHeight: () -> Unit = {},
) {
    /**
     * Called by [toggleContent] right before a row expands or collapses.
     *
     * - Always evicts the cached row height so a recycled row never inherits a stale floor.
     * - While tail-follow is active (`isFollowing()`), notifies [onLocalLayoutToggle] so
     *   `TailFollow` keeps `following == true` (subsequent output still auto-follows) while
     *   suppressing layout-resize pinning — preventing the list from yanking or jittering when
     *   the user expands/collapses a card in place.
     * - On **collapse**, if the row's top was scrolled above the viewport (`offset < 0`), always
     *   anchors this row's top at `offset = 0` in the same measure pass so `LazyColumn` never
     *   skips past or flashes the collapsed card (safe even when `isFollowing()` because
     *   [onLocalLayoutToggle] ensures `TailFollow` does not fight the anchor).
     */
    fun onBeforeToggle(expanding: Boolean) {
        onEvictHeight()
        onLocalLayoutToggle()
        if (expanding) return
        val info = listState.layoutInfo
        val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        if (shouldAnchorCollapsedRow(row.offset, info.viewportStartOffset)) {
            listState.requestScrollToItem(index, 0)
        }
    }

    /**
     * Called right before a nested collapsible block (e.g. a Markdown/HTML `<details>` card)
     * inside a larger transcript row expands or collapses.
     *
     * Unlike [onBeforeToggle] (which is for whole-row collapsible cards like Tool/Thinking where
     * tapping deep inside the body can happen while the row's top is off-screen), a nested
     * `<details>` card toggles from its own visible header inside a potentially multi-screen
     * message row. Calling `requestScrollToItem(index, 0)` here would yank the viewport back to
     * the top of the enclosing message (jumping up several screens). Evicting the cached row
     * height and holding tail-follow in place keeps the viewport anchored right where the user
     * tapped.
     */
    fun onBeforeNestedToggle() {
        onEvictHeight()
        onLocalLayoutToggle()
    }
}

/**
 * Only anchor a collapsing row to top when its top edge is genuinely scrolled ABOVE the
 * visible viewport (`rowOffset < viewportStartOffset`). Rows resting inside `beforeContentPadding`
 * (`viewportStartOffset <= rowOffset < 0`) still have their top on screen and must NOT be nudged.
 */
internal fun shouldAnchorCollapsedRow(rowOffset: Int, viewportStartOffset: Int): Boolean =
    rowOffset < viewportStartOffset

/**
 * The transcript row a block is being composed inside, or null when the block is composed
 * anywhere else (the extension pages use [toggleContent] too and have no transcript list).
 */
internal val LocalTranscriptRowAnchor = compositionLocalOf<TranscriptRowAnchor?> { null }

/**
 * The single expand/collapse gesture: **the content is the hit target**.
 *
 * `ToggleRow` — a header-row hit target — was the app's other pattern. It is
 * gone (F28 in `docs/rendering-review.md`), because pi has exactly one and this
 * is it. Every pi component that expands wraps *the thing that expands* in a
 * mouse region and toggles from there:
 *
 *  - a tool card: `modes/interactive/components/tool-execution.ts:172-178`
 *    (`createResultRegion`), applied to the call line and the result alike
 *    (`:315-321`, `:333-336`, `:347-353`);
 *  - a thinking block: `components/assistant-message.ts:160-166` wraps the whole
 *    thinking component in a `MouseRegion` that flips a visibility override;
 *  - a custom entry: `components/custom-entry.ts:59-60` adds the renderer's own
 *    component as the child, region and all.
 *
 * Nothing in pi makes a header row — rather than the content it heads — the
 * target, which is why this wrapper is a `Column` and a block hands it its whole
 * body: the header row *and* the part that appears on expand.
 *
 * The disclosure itself stays whatever the call site already used
 * (`AnimatedVisibility`, or the `if (expanded)` it had); no blur, no glow, no
 * pulse, and §11's "at most two sustained animations on a screen" is respected
 * because this adds no animation of its own.
 *
 * @param enabled false for a block with nothing to disclose (a short hook
 *   message, say): the region then takes no clicks at all rather than toggling
 *   into an empty state.
 *
 * This function is `@Composable` because it reads [LocalTranscriptRowAnchor] — the row's
 * own anchor, which a collapse must ask to stay in view before the height changes (see
 * [TranscriptRowAnchor]). That read is a CompositionLocal lookup, so nothing below adds a
 * recomposition scope: [ToggleContent] is unchanged and still just forwards here.
 *
 * ## Why the expand state behind [expanded] must be `rememberSaveable`, not `remember`
 *
 * Whether a card is expanded or collapsed is **the reader's** state, not something one
 * composition derives from the transcript. The design doc says the same of it directly —
 * `docs/pi-android-app-design.md:1066` lists 折叠状态 beside 滚动位置 as the little state
 * the App itself owns. `remember` means "forget this the moment the call leaves the
 * composition", so it is the wrong lifetime for it: the destination switch that hosts
 * `ChatBody` (`PiRoot`'s `saveableStateHolder.SaveableStateProvider`) drops every plain
 * `remember` inside it, and a card the reader had expanded collapses on its own the
 * moment they come back — its row height then changes a frame later and the list
 * re-anchors by pixel offset, which is the reported 「切回来会抖一下」. `rememberSaveable`
 * is the right lifetime, and it is available here: the framework wraps every lazy item
 * in a `LazySaveableStateHolder` (`androidx.compose.foundation.lazy.layout`), itself a
 * `rememberSaveable`, so a value saved inside an item survives both scrolling past it
 * and the destination switch. The second-level expansion (`fullOutput`, 「展开全部」) is
 * the same reader state and is saved the same way.
 */
// Callers: pass the lambda parenthesised — `Modifier.toggleContent(expanded, { … })`.
// Kotlin binds a *trailing* lambda to the **last** parameter, which here is
// `enabled`, so `toggleContent(expanded) { … }` does not compile.
@Composable
internal fun Modifier.toggleContent(
    expanded: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
): Modifier {
    val anchor = LocalTranscriptRowAnchor.current
    val nestedInRow = LocalInActivitySpine.current
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    return then(
        if (enabled) {
            Modifier.clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClickLabel = if (expanded) tr("收起", "Collapse") else tr("展开", "Expand"),
            ) {
                PiTactile.tick(view)
                if (nestedInRow) {
                    anchor?.onBeforeNestedToggle()
                } else {
                    anchor?.onBeforeToggle(expanding = !expanded)
                }
                onToggle()
            }
        } else {
            Modifier
        },
    )
}

/**
 * [Modifier.toggleContent] for a block whose content is a column: the column —
 * header row and disclosed body alike — becomes the hit target.
 *
 * Both shapes exist because a card's content region is sometimes the card's own
 * `Surface` modifier (a tool card, a diff card) and sometimes a `Column` inside
 * it (a thinking block, a hook card). They are one gesture: the `clickable` lives
 * only in [Modifier.toggleContent].
 */
@Composable
internal fun ToggleContent(
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().toggleContent(expanded, onToggle, enabled),
        content = content,
    )
}

/**
 * One hoisted formatter (F30 in `docs/rendering-review.md`).
 *
 * [formatClock] runs for every timestamped row, and those rows recompose per
 * streamed chunk (F7/F8), so the old `SimpleDateFormat("HH:mm", …)` built inside
 * the function re-parsed a pattern and a locale on each call. `DateTimeFormatter`
 * is immutable and thread-safe (hence no `ThreadLocal`, and nothing to leak), and
 * the zone is still resolved per call, so a device timezone change is reflected
 * immediately exactly as the per-call version did. The one behavioural
 * difference: the pattern's locale is captured once for the process instead of
 * per call — irrelevant for `HH:mm` in this app's locales, but recorded rather
 * than discovered later.
 */
private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

/** Clock shown once per turn. */
internal fun formatClock(ts: Long): String =
    Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(CLOCK_FORMAT)

/** Durations the way pi prints them: ms under a second, then s, then m s. */
internal fun formatDuration(ms: Long): String {
    val safe = ms.coerceAtLeast(0)
    return when {
        safe < 1_000 -> "${safe}ms"
        safe < 60_000 -> "${safe / 1_000}s"
        else -> "${safe / 60_000}m${(safe % 60_000) / 1_000}s"
    }
}

/** Token counts stay compact in an 11.5sp meta line: 42000 becomes 42k. */
internal fun formatTokens(count: Long): String = when {
    count >= 1_000_000 -> "${count / 1_000_000}M"
    count >= 1_000 -> "${count / 1_000}k"
    else -> count.toString()
}

/** Line count of a machine-output blob, for the tool footer. */
internal fun lineCount(text: String): Int =
    if (text.isEmpty()) 0 else text.count { it == '\n' } + 1

/**
 * Whether [text] needs more than [maxBytes] bytes once encoded as UTF-8 —
 * `text.toByteArray(Charsets.UTF_8).size > maxBytes`, without the copy.
 *
 * The allocation is the whole point of this function. [ToolCallBlock] asks that
 * question about a tool result on every composition whose `output` changed, and a
 * `bash` row changes every 200 ms while it streams (`TOOL_UPDATE_THROTTLE_MS` in `protocol/.../Transcript.kt`);
 * the old spelling therefore encoded the whole result — up to pi's own 50 KiB /
 * 2000-line cap, and up to our 200 KiB rendering budget — into a throwaway byte
 * array on the frame thread, once per publication, to answer a boolean.
 *
 * Two steps, both exact:
 *
 *  - `length > maxBytes` is already an answer: every UTF-16 character costs at
 *    least one byte, so a longer string cannot fit. That settles ordinary ASCII
 *    machine output with a field read.
 *  - otherwise walk the characters. The widths are UTF-8's own; a well-formed
 *    surrogate **pair** is four bytes counted once, at its high half, and an
 *    unpaired surrogate counts **one**, which is what `String.getBytes(UTF_8)`
 *    writes for it (Java's encoder replaces a malformed surrogate with a single
 *    `?`). Getting that last case wrong would make this predicate disagree with
 *    the expression it replaces, and the caller uses the answer to decide whether
 *    to paint a body at all.
 *
 * Pure, allocation-free, and it stops as soon as the running total passes
 * [maxBytes]. Pinned against the byte-array spelling (see
 * `docs/scroll-perf-items.md` for the probe and its output).
 */
internal fun utf8ByteSizeExceeds(text: String, maxBytes: Int): Boolean {
    if (maxBytes <= 0) return text.isNotEmpty()
    // One byte per character at the very least, so this settles every large body
    // without reading a character.
    if (text.length > maxBytes) return true
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val code = text[index].code
        val width = when {
            code < 0x80 -> 1
            code < 0x800 -> 2
            code in 0xD800..0xDBFF -> {
                val low = if (index + 1 < text.length) text[index + 1].code else 0
                if (low in 0xDC00..0xDFFF) {
                    // The pair is four bytes; count them here and skip the low half.
                    index++
                    4
                } else {
                    1
                }
            }
            // A lone low surrogate is malformed input and encodes as one byte too.
            code in 0xDC00..0xDFFF -> 1
            else -> 3
        }
        bytes += width
        if (bytes > maxBytes) return true
        index++
    }
    return false
}

/** First [max] lines of a machine-output blob (the collapse rule). */
internal fun headLines(text: String, max: Int): String {
    if (max <= 0) return ""
    val lines = text.split('\n')
    return if (lines.size <= max) text else lines.take(max).joinToString("\n")
}
