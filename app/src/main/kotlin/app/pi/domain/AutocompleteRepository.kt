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
}
