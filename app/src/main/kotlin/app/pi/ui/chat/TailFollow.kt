package app.pi.ui.chat

/**
 * Transcript "follow the newest row" state machine.
 *
 * Rules (matching Pi's ScrollView `follow: "end"` semantics):
 *  1. A rebuilt transcript (fewer rows than before) re-arms follow.
 *  2. A user drag/flick backwards pauses follow immediately; dragging back to the bottom re-arms it.
 *  3. Reaching the bottom (`atBottom`) re-arms unless paused explicitly by programmatic navigation (`pausedByNavigation`).
 *  4. Content growth, async markdown height settle, keyboard resize, or extension dock resize NEVER pause follow —
 *     they always issue a fresh pin to the true bottom.
 */
internal class TailFollow(initiallyFollowing: Boolean = true) {

    var following: Boolean = initiallyFollowing
        private set

    var unseenRows: Int = 0
        private set

    private var pausedByNavigation = false
    private var holdPositionUntilGrowth = false
    private var heldAtRows: Int = -1
    private var heldAtRevision: Long = -1L
    private var previousRows: Int = -1
    private var previousRevision: Long = -1L
    private var previousViewportEndPx: Int = -1
    private var previousAtBottom: Boolean = false
    private var previousAnchor: TailAnchor? = null
    private var previousScrolling: Boolean = false

    /**
     * Tracks the last pin together with the geometry it was issued against.
     * Comparing the pin + geometry signature prevents infinite per-frame remeasure loops
     * while GUARANTEEING that a growing tall tail item or shrinking viewport (IME / dock)
     * always re-pins to the new bottom instead of being swallowed as a "repeated" PIN_TO_END_PX.
     */
    private var lastPinKey: PinGuardKey? = null

    fun reArm() {
        following = true
        unseenRows = 0
        pausedByNavigation = false
        holdPositionUntilGrowth = false
        lastPinKey = null
    }

    fun pause() {
        following = false
        unseenRows = 0
        pausedByNavigation = true
        holdPositionUntilGrowth = false
        lastPinKey = null
    }

    /**
     * Called right before a user expands or collapses a card (thinking/tool/diff) in place.
     * Preserves `following = true` so tail-follow never breaks when new output arrives,
     * while holding the viewport steady so local expand/collapse height changes (and async
     * Markdown re-measures inside the newly expanded card) never yank or jitter the list.
     */
    fun holdOnLocalLayoutToggle() {
        holdPositionUntilGrowth = true
        heldAtRows = previousRows
        heldAtRevision = previousRevision
        lastPinKey = null
    }

    fun onSnapshot(snapshot: TailSnapshot): TailDecision {
        val viewport = snapshot.viewport
        val rows = snapshot.transcriptRows

        if (previousRows >= 0 && rows < previousRows) {
            reArm()
        }

        val anchor = viewport.anchor
        val previous = previousAnchor
        val movedBackwards = previous != null && anchor.isBefore(previous)
        val gesture = viewport.isScrollInProgress && anchor != previous
        val releasedBackwards = previousScrolling && !viewport.isScrollInProgress && movedBackwards

        if (holdPositionUntilGrowth) {
            val rowsGrew = heldAtRows >= 0 && rows > heldAtRows
            val revisionGrew = heldAtRevision >= 0L && snapshot.contentRevision > heldAtRevision
            val imeShrankAtBottom = previousAtBottom &&
                previousViewportEndPx > 0 &&
                viewport.viewportEndOffsetPx < previousViewportEndPx
            if (rowsGrew || revisionGrew || gesture || releasedBackwards || imeShrankAtBottom) {
                holdPositionUntilGrowth = false
            }
        }

        if (viewport.atBottom) {
            val userScrolledToBottom = gesture || previousScrolling
            if ((following && !pausedByNavigation) || userScrolledToBottom) {
                following = true
                pausedByNavigation = false
            }
        } else if (releasedBackwards) {
            following = false
            pausedByNavigation = false
            holdPositionUntilGrowth = false
        } else if (gesture) {
            pausedByNavigation = false
            if (movedBackwards) {
                following = false
                holdPositionUntilGrowth = false
            }
        }

        unseenRows = when {
            following -> 0
            previousRows < 0 -> unseenRows
            else -> unseenRows + (rows - previousRows).coerceAtLeast(0)
        }

        val pin = when {
            !following -> null
            holdPositionUntilGrowth -> null
            viewport.isScrollInProgress -> null
            viewport.totalItems <= 0 -> null
            viewport.atBottom -> null
            else -> viewport.pinToTail()
        }

        val pinKey = pin?.let {
            PinGuardKey(
                totalItems = viewport.totalItems,
                lastVisibleIndex = viewport.lastVisibleIndex,
                lastVisibleOffsetPx = viewport.lastVisibleOffsetPx,
                lastVisibleSizePx = viewport.lastVisibleSizePx,
                viewportEndOffsetPx = viewport.viewportEndOffsetPx,
                bottomContentPaddingPx = viewport.bottomContentPaddingPx,
                poke = snapshot.poke,
            )
        }
        val repeated = pinKey != null && pinKey == lastPinKey
        val issued = if (repeated) null else pin
        lastPinKey = pinKey

        previousRows = rows
        previousRevision = snapshot.contentRevision
        previousViewportEndPx = viewport.viewportEndOffsetPx
        previousAtBottom = viewport.atBottom
        previousAnchor = anchor
        previousScrolling = viewport.isScrollInProgress
        return TailDecision(following = following, unseenRows = unseenRows, pin = issued)
    }

    fun savedState(): List<Int> = listOf(if (following) 1 else 0, unseenRows, previousRows)

    private data class PinGuardKey(
        val totalItems: Int,
        val lastVisibleIndex: Int,
        val lastVisibleOffsetPx: Int,
        val lastVisibleSizePx: Int,
        val viewportEndOffsetPx: Int,
        val bottomContentPaddingPx: Int,
        val poke: Long,
    )

    companion object {
        fun fromSavedState(saved: List<Int>): TailFollow? {
            val following = saved.getOrNull(0) ?: return null
            val unseen = saved.getOrNull(1) ?: return null
            return TailFollow(initiallyFollowing = following != 0).also {
                if (following == 0) it.unseenRows = unseen.coerceAtLeast(0)
                it.previousRows = saved.getOrNull(2) ?: -1
            }
        }
    }
}

internal data class TailAnchor(val itemIndex: Int, val itemOffsetPx: Int) {
    fun isBefore(other: TailAnchor): Boolean =
        itemIndex < other.itemIndex || (itemIndex == other.itemIndex && itemOffsetPx < other.itemOffsetPx)
}

internal data class TailViewport(
    val totalItems: Int,
    val firstVisibleIndex: Int,
    val firstVisibleOffsetPx: Int,
    val lastVisibleIndex: Int,
    val lastVisibleOffsetPx: Int,
    val lastVisibleSizePx: Int,
    val viewportEndOffsetPx: Int,
    val bottomContentPaddingPx: Int,
    val isScrollInProgress: Boolean,
    val atBottom: Boolean,
) {
    val anchor: TailAnchor get() = TailAnchor(firstVisibleIndex, firstVisibleOffsetPx)
    val tailIndex: Int get() = totalItems - 1

    fun pinToTail(): TailPin? {
        if (totalItems <= 0) return null
        val tail = tailIndex
        if (lastVisibleIndex < tail) return TailPin(index = tail, offsetPx = PIN_TO_END_PX)
        if (lastVisibleIndex > tail) return null
        val contentEndPx = viewportEndOffsetPx - bottomContentPaddingPx
        val hidden = lastVisibleOffsetPx + lastVisibleSizePx - contentEndPx
        if (hidden <= 0) return null
        // When the tail item itself is taller than the viewport or near the end,
        // requesting its exact end ensures we never stall a few pixels short.
        return TailPin(index = firstVisibleIndex, offsetPx = firstVisibleOffsetPx + hidden)
    }
}

internal data class TailPin(val index: Int, val offsetPx: Int)

internal const val PIN_TO_END_PX = 1 shl 24

internal data class TailSnapshot(
    val transcriptRows: Int,
    val viewport: TailViewport,
    val poke: Long = 0L,
    val contentRevision: Long = 0L,
)

internal data class TailDecision(
    val following: Boolean,
    val unseenRows: Int,
    val pin: TailPin?,
)

internal fun freshRowKeysAfter(
    previous: Collection<String>,
    added: Collection<String>,
    max: Int,
): Set<String> {
    require(max > 0) { "max must be positive, was $max" }
    if (added.isEmpty()) return LinkedHashSet(previous)
    val next = LinkedHashSet<String>(previous)
    next += added
    while (next.size > max) next.remove(next.first())
    return next
}

/**
 * Counts how many visible display rows were appended strictly AFTER [lastSeenTailKey].
 *
 * Prepending older history pages at the top of [rowKeys] leaves [lastSeenTailKey] at the tail,
 * returning `0` — structurally eliminating false unread badge counts when scrolling up or
 * auto-loading older history, and counting collapsed Focus Mode groups as 1 row rather than
 * inflating by hidden internal tool/diff/model-change items.
 */
internal fun countRowsAfterTailKey(rowKeys: List<String>, lastSeenTailKey: String?): Int {
    if (rowKeys.isEmpty() || lastSeenTailKey.isNullOrEmpty()) return 0
    val idx = rowKeys.lastIndexOf(lastSeenTailKey)
    if (idx < 0) return 0
    return (rowKeys.lastIndex - idx).coerceAtLeast(0)
}

/**
 * Distance-aware hysteresis rule for the floating "Scroll to top" button, independent of how
 * tall or short individual chat rows are (works equally well for a 4-screen-tall code block
 * and 1-line bubbles, and never flickers when streaming changes visible item count).
 */
internal fun shouldShowScrollToTop(
    currentlyShown: Boolean,
    canScrollBackward: Boolean,
    firstVisibleIndex: Int,
    firstVisibleOffsetPx: Int,
    viewportHeightPx: Int,
): Boolean {
    if (!canScrollBackward) return false
    val vh = viewportHeightPx.coerceAtLeast(1)
    return if (currentlyShown) {
        firstVisibleIndex >= 2 ||
            (firstVisibleIndex == 1 && firstVisibleOffsetPx > (vh * 0.35f).toInt()) ||
            (firstVisibleIndex == 0 && firstVisibleOffsetPx > (vh * 0.45f).toInt())
    } else {
        firstVisibleIndex >= 4 ||
            (firstVisibleIndex >= 1 && firstVisibleOffsetPx > (vh * 0.65f).toInt()) ||
            (firstVisibleIndex == 0 && firstVisibleOffsetPx > (vh * 1.1f).toInt())
    }
}

