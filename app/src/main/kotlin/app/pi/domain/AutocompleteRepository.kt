package app.pi.domain

import android.app.Application
import app.pi.runtime.PtyLauncher
import app.pi.ui.chat.PiMentionSource

/**
 * Domain repository owning workspace-scoped `@mention` candidate source caching
 * and monotonic request-sequence tracking for `@mention`, `/command` arguments,
 * and extension autocomplete providers.
 */
class AutocompleteRepository(private val app: Application) {

    @Volatile
    private var mentionSourceCache: PiMentionSource? = null

    @Volatile
    private var mentionSeq: Int = 0

    @Volatile
    private var argSeq: Int = 0

    @Volatile
    private var extSeq: Int = 0

    var lastMentionFailure: String? = null

    fun mentionSource(): PiMentionSource =
        mentionSourceCache ?: PiMentionSource(
            app,
            PtyLauncher.workspaceHost(app),
        ).also { mentionSourceCache = it }

    fun invalidateCache() {
        mentionSourceCache = null
    }

    fun nextMentionSeq(): Int = ++mentionSeq
    fun currentMentionSeq(): Int = mentionSeq

    fun nextArgSeq(): Int = ++argSeq
    fun currentArgSeq(): Int = argSeq

    fun nextExtSeq(): Int = ++extSeq
    fun currentExtSeq(): Int = extSeq

    fun lineColOf(text: String, rawOffset: Int): Triple<List<String>, Int, Int> {
        val lines = text.split('\n')
        val offset = rawOffset.coerceIn(0, text.length)
        var acc = 0
        for (i in lines.indices) {
            val len = lines[i].length
            if (offset <= acc + len) return Triple(lines, i, (offset - acc).coerceIn(0, len))
            acc += len + 1
        }
        val last = (lines.size - 1).coerceAtLeast(0)
        return Triple(lines, last, lines.getOrNull(last)?.length ?: 0)
    }

    fun offsetOfLineCol(lines: List<String>, line: Int, col: Int): Int {
        if (lines.isEmpty()) return 0
        val targetLine = line.coerceIn(0, lines.lastIndex)
        var acc = 0
        for (i in 0 until targetLine) {
            acc += lines[i].length + 1
        }
        return acc + col.coerceIn(0, lines[targetLine].length)
    }

    fun applyFallbackCompletion(
        draft: String,
        cursorOffset: Int,
        prefix: String,
        value: String,
    ): Pair<String, Int> {
        val clamped = cursorOffset.coerceIn(0, draft.length)
        val before = draft.substring(0, clamped)
        val after = draft.substring(clamped)
        val replacedBefore = if (prefix.isNotEmpty() && before.endsWith(prefix)) {
            before.removeSuffix(prefix) + value
        } else {
            before + value
        }
        return (replacedBefore + after) to replacedBefore.length
    }
}
