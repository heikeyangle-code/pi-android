package app.pi.domain

import app.pi.host.HostCommands
import app.pi.protocol.ExtensionEntry
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.ui.extension.EntryRenderer
import app.pi.ui.extension.EntryRendererCache
import app.pi.ui.extension.MarkdownTransform
import app.pi.ui.extension.MarkdownTransformCache
import app.pi.ui.extension.MessageRenderer
import app.pi.ui.extension.MessageRendererCache
import app.pi.ui.extension.ToolRenderer
import app.pi.ui.extension.ToolRendererCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Domain repository owning extension custom-rendering caches (`ToolRendererCache`,
 * `MessageRendererCache`, `EntryRendererCache`, `MarkdownTransformCache`),
 * render revision counters, and lazy entry-type probing.
 */
class ExtensionRenderRepository {

    @Volatile
    private var commandsProvider: () -> HostCommands? = { null }

    @Volatile
    private var columnsProvider: () -> Int = { 80 }

    fun bind(
        commands: () -> HostCommands?,
        columns: () -> Int,
    ) {
        commandsProvider = commands
        columnsProvider = columns
    }

    fun unbind() {
        commandsProvider = { null }
        columnsProvider = { 80 }
    }

    internal val _renderRev = MutableStateFlow(0)
    val renderRev: StateFlow<Int> = _renderRev.asStateFlow()

    internal val _entryRenderable = MutableStateFlow<Set<String>>(emptySet())
    val entryRenderable: StateFlow<Set<String>> = _entryRenderable.asStateFlow()

    internal val toolRenderCache = ToolRendererCache { item, expanded, width ->
        val commands = commandsProvider() ?: throw IllegalStateException("no session")
        commands.renderTool(
            toolName = item.toolName,
            toolCallId = item.toolCallId,
            args = item.args,
            resultText = if (item.status == ToolStatus.Pending && item.output.isEmpty()) null else item.output,
            details = item.details ?: item.liveDetails,
            images = item.images,
            argsComplete = item.args != null,
            isError = item.isError,
            expanded = expanded,
            isPartial = item.status == ToolStatus.Pending,
            durationMs = item.durationMs,
            width = width,
        )
    }

    internal val messageRenderCache = MessageRendererCache { item, expanded, width ->
        val commands = commandsProvider() ?: throw IllegalStateException("no session")
        commands.renderMessage(item.customType, item.markdown, item.details, expanded, width)
    }

    internal val entryRenderCache = EntryRendererCache { item, expanded, width ->
        val commands = commandsProvider() ?: throw IllegalStateException("no session")
        commands.renderEntry(item.customType, item.key, item.data, expanded, width)
    }

    internal val markdownTransformCache = MarkdownTransformCache { text, type, id, width ->
        val commands = commandsProvider() ?: throw IllegalStateException("no session")
        commands.renderMarkdown(text, type, isStreaming = false, width = width, messageId = id)
    }

    val toolRenderer = ToolRenderer { item, expanded ->
        runCatching { toolRenderCache.render(item, expanded, columnsProvider()) }.getOrNull()
    }

    val messageRenderer = MessageRenderer { item, expanded ->
        runCatching { messageRenderCache.render(item, expanded, columnsProvider()) }.getOrNull()
    }

    val entryRenderer = EntryRenderer { item, expanded ->
        runCatching { entryRenderCache.render(item, expanded, columnsProvider()) }.getOrNull()
    }

    val markdownTransform = MarkdownTransform { text, type, id ->
        runCatching { markdownTransformCache.transform(text, type, id, columnsProvider()) }.getOrDefault(text)
    }

    fun probeEntryTypes(
        scope: CoroutineScope,
        transcript: List<TranscriptItem>,
        changedIndices: List<Int>? = null,
    ) {
        val fresh = if (changedIndices != null) {
            var list: MutableList<ExtensionEntry>? = null
            var seen: HashSet<String>? = null
            for (idx in changedIndices) {
                val entry = transcript.getOrNull(idx) as? ExtensionEntry ?: continue
                if (entryRenderCache.known(entry.customType)) continue
                val set = seen ?: HashSet<String>().also { seen = it }
                if (set.add(entry.customType)) {
                    (list ?: mutableListOf<ExtensionEntry>().also { list = it }).add(entry)
                }
            }
            list ?: return
        } else {
            transcript.filterIsInstance<ExtensionEntry>()
                .filter { !entryRenderCache.known(it.customType) }
                .distinctBy { it.customType }
        }
        if (fresh.isEmpty()) return
        val width = columnsProvider()
        scope.launch {
            for (item in fresh) runCatching { entryRenderCache.render(item, false, width) }
            val newlyRenderable = fresh.map { it.customType }.filter(entryRenderCache::hasRenderer)
            if (newlyRenderable.isNotEmpty()) {
                _entryRenderable.update { it + newlyRenderable }
            }
        }
    }

    fun resetAll(clearEntryRenderable: Boolean = false, bumpRevision: Boolean = false) {
        toolRenderCache.reset()
        messageRenderCache.reset()
        entryRenderCache.reset()
        markdownTransformCache.reset()
        if (clearEntryRenderable) {
            _entryRenderable.value = emptySet()
        }
        if (bumpRevision) {
            _renderRev.value += 1
        }
    }

    fun bumpRenderRev() {
        _renderRev.value += 1
    }
}
