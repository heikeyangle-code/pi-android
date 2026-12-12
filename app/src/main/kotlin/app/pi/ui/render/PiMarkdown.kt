package app.pi.ui.render

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import app.pi.bridge.rememberPiGuestImageTransformer
import app.pi.protocol.PiImage
import app.pi.ui.render.rich.PiFootnoteMarkdown
import app.pi.ui.theme.PiContrast
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

private class ParsedMarkdownDoc(
    val rawMarkdown: String,
    val streaming: Boolean,
    val content: String,
    val root: ASTNode,
    val referenceLinks: Map<String, String>,
    val inlineMath: PiInlineMath.Extracted?,
    val hasDisplayGrid: Boolean,
)

private data class MarkdownParseRequest(
    val markdown: String,
    val streaming: Boolean,
)

/**
 * Shared stateless GFM flavour & parser instance.
 * `MarkdownParser.doParse` keeps all parse state in call-local variables, so sharing one instance
 * across every chat message avoids allocating fresh lexer tables and marker-block factories per row.
 */
internal val PiSharedGfmFlavour: GFMFlavourDescriptor = GFMFlavourDescriptor()
internal val PiSharedMarkdownParser: MarkdownParser = MarkdownParser(
    flavour = PiSharedGfmFlavour,
    assertionsEnabled = false,
    cancellationToken = CancellationToken.NonCancellable,
)

/**
 * Thresholds for synchronous frame-0 AST parsing:
 *  - Settled messages (`!streaming`): <= 2 KiB parses in <0.4 ms on ARM64, avoiding async latency.
 *  - Streaming messages (`streaming`): <= 1.5 KiB parses synchronously so initial tokens render on
 *    frame 0; longer streaming messages switch seamlessly to a conflated `Dispatchers.Default`
 *    worker while retaining [retainedDoc] on screen (zero raw-markdown flash, zero starvation).
 */
internal const val PI_MARKDOWN_SYNC_SETTLED_LIMIT = 2048
private const val SYNC_PARSE_STREAMING_LIMIT = 800
private const val STREAMING_ASYNC_PARSE_PACE_MS = 50L

/**
 * Bounded cross-scroll LRU cache of settled (`!streaming`) GFM AST + math/footnote parses.
 * Scrolling back over long settled replies hits frame 0 synchronously with zero re-parse and zero blank flash.
 */
private object PiMarkdownDocCache {
    private const val MAX_ENTRIES = 128
    private const val MAX_CHARS = 1024 * 1024
    private val map = LinkedHashMap<String, ParsedMarkdownDoc>(MAX_ENTRIES, 0.75f, true)
    private var totalChars = 0

    @Synchronized
    fun get(markdown: String): ParsedMarkdownDoc? = map[markdown]

    @Synchronized
    fun contains(markdown: String): Boolean = map.containsKey(markdown)

    @Synchronized
    fun put(markdown: String, doc: ParsedMarkdownDoc) {
        if (markdown.length > 128 * 1024) return
        val prev = map.put(markdown, doc)
        if (prev == null) totalChars += markdown.length
        val it = map.entries.iterator()
        while ((map.size > MAX_ENTRIES || totalChars > MAX_CHARS) && it.hasNext()) {
            val evicted = it.next()
            totalChars = (totalChars - evicted.key.length).coerceAtLeast(0)
            it.remove()
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        totalChars = 0
    }
}

internal fun hasPiMarkdownDocCached(markdown: String): Boolean = PiMarkdownDocCache.contains(markdown)

/**
 * Pre-parses a settled Markdown message on a background thread (`Dispatchers.Default`) into
 * [PiMarkdownDocCache] before it enters the viewport, eliminating frame-0 main-thread parse spikes
 * when scrolling back over long messages or large tables.
 */
internal const val PI_MARKDOWN_PREWARM_MIN_CHARS = 513
internal const val PI_MARKDOWN_PREWARM_MAX_CHARS = 65_536

internal fun prewarmPiMarkdownDoc(markdown: String) {
    if (markdown.length < PI_MARKDOWN_PREWARM_MIN_CHARS || markdown.length > PI_MARKDOWN_PREWARM_MAX_CHARS) return
    if (PiMarkdownDocCache.contains(markdown)) return
    prepareAndParseDocument(markdown, streaming = false)
}

internal fun clearPiMarkdownDocCache() {
    PiMarkdownDocCache.clear()
}

/**
 * Pi's native Compose Markdown entry point, backed directly by JetBrains `org.jetbrains:markdown`
 * GFM AST with zero third-party Compose renderer wrappers.
 *
 * Features:
 *  - Zero-flash dual-path parsing: synchronous on frame 0 when [immediate] or under threshold
 *    (billed to [piMarkdownParseBudget]); conflated off-main-thread worker on `Dispatchers.Default`
 *    for large/streaming documents so rapid tokens never starve or cancel in-flight parses.
 *  - First-class inline & display LaTeX (`$...$`, `\(...\)`, `$$...$$`, `\[...\]`, `\begin{...}`)
 *    across paragraphs, lists, blockquotes, GFM callout alerts, headings, and table cells.
 *  - Full rich fence rendering (Chromium Skia Mermaid diagrams, SVG, MathJax, CSV/TSV tables,
 *    JSON/YAML/XML trees, stack traces, safe HTML previews, diffs, and 35+ language native
 *    syntax highlighting).
 *  - 100% theme-driven via [PiTheme.palette] and [PiTheme.typography].
 */
@Composable
internal fun PiMarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
    immediate: Boolean = LocalPiMarkdownImmediate.current,
    onImageClick: ((PiImage) -> Unit)? = null,
    streaming: Boolean = false,
) {

    // Synchronous fast path for immediate rows or short content; conflated async worker for
    // large/long streams so BOTH math/footnote preprocessing (PiInlineMath/PiLatex/PiFootnoteMarkdown)
    // and GFM AST parsing run completely off the main thread without cancelling in-flight work.
    val cachedDoc = remember(markdown, streaming) {
        if (!streaming) PiMarkdownDocCache.get(markdown) else null
    }
    val syncParse = cachedDoc != null || if (streaming) {
        markdown.length <= SYNC_PARSE_STREAMING_LIMIT
    } else {
        immediate || markdown.length <= PI_MARKDOWN_SYNC_SETTLED_LIMIT
    }
    val syncDoc = remember(markdown, streaming, syncParse, cachedDoc) {
        if (cachedDoc != null) {
            cachedDoc
        } else if (!syncParse) {
            null
        } else {
            val startedNanos = System.nanoTime()
            val parsed = prepareAndParseDocument(markdown, streaming)
            val nowNanos = System.nanoTime()
            piMarkdownParseBudget.chargeNanos(
                nowNanos = nowNanos,
                costNanos = nowNanos - startedNanos,
            )
            parsed
        }
    }

    // Always retain the most recent valid AST across sync -> async transitions (e.g. a streaming
    // reply crossing 1.5 KiB) so the row never flashes raw Markdown or collapses to zero height.
    var retainedDoc by remember { mutableStateOf<ParsedMarkdownDoc?>(null) }
    var parseFailed by remember { mutableStateOf(false) }

    if (streaming && syncDoc != null) {
        SideEffect {
            if (retainedDoc !== syncDoc) {
                retainedDoc = syncDoc
                parseFailed = false
            }
        }
    }

    // Only allocate the conflated Channel and background worker coroutine when this row actually
    // needs off-main parsing; cached, prewarmed, short, and immediate settled rows pay zero coroutine
    // or Channel allocation overhead.
    if (!syncParse) {
        val asyncQueue = remember { Channel<MarkdownParseRequest>(Channel.CONFLATED) }
        SideEffect {
            val current = retainedDoc
            if (current == null || current.rawMarkdown != markdown || current.streaming != streaming) {
                asyncQueue.trySend(MarkdownParseRequest(markdown = markdown, streaming = streaming))
            }
        }
        LaunchedEffect(asyncQueue) {
            for (req in asyncQueue) {
                val current = retainedDoc
                if (current != null && current.rawMarkdown == req.markdown && current.streaming == req.streaming) {
                    continue
                }
                val parsed = withContext(Dispatchers.Default) {
                    prepareAndParseDocument(req.markdown, req.streaming)
                }
                if (parsed != null) {
                    retainedDoc = parsed
                    parseFailed = false
                } else {
                    parseFailed = true
                }
                // Pace rapid streaming AST refreshes (~20 Hz) so conflated tokens coalesce on
                // Dispatchers.Default instead of saturating the main thread during long replies.
                if (req.streaming) {
                    delay(STREAMING_ASYNC_PARSE_PACE_MS)
                }
            }
        }
    }

    val activeDoc = syncDoc ?: retainedDoc
    val isFailed = (syncParse && syncDoc == null) || (!syncParse && parseFailed)
    val hasGrid = activeDoc?.hasDisplayGrid == true
    val activeInlineMath = activeDoc?.inlineMath

    val palette = PiTheme.palette
    val darkTheme = PiContrast.luminance(palette.pageBg) < 0.5
    val profile = PiTheme.typography
    val colors = remember(palette, darkTheme, textColor) {
        piMarkdownColors(palette, darkTheme, textColor)
    }
    val typography = remember(palette, profile, textColor, hasGrid) {
        piMarkdownTypography(
            palette = palette,
            profile = profile,
            textColor = textColor,
            monoParagraph = hasGrid,
        )
    }
    val spacing = remember(profile) { piMarkdownSpacing(profile) }
    val imageLoader = rememberPiGuestImageTransformer()

    val isCurrentParsed = activeDoc != null &&
        activeDoc.rawMarkdown == markdown &&
        activeDoc.streaming == streaming
    val onParsed = LocalPiMarkdownParsed.current
    if (onParsed != null && isCurrentParsed) {
        LaunchedEffect(markdown, streaming, onParsed) {
            onParsed()
        }
    }

    CompositionLocalProvider(
        LocalPiImageTransformer provides imageLoader,
        LocalPiImageClick provides onImageClick,
        LocalPiMarkdownStreaming provides streaming,
        LocalPiInlineMathTable provides activeInlineMath,
    ) {
        when {
            activeDoc != null -> {
                PiMarkdownDocument(
                    content = activeDoc.content,
                    root = activeDoc.root,
                    colors = colors,
                    typography = typography,
                    spacing = spacing,
                    referenceLinks = activeDoc.referenceLinks,
                    eolAsNewLine = hasGrid,
                    modifier = modifier,
                )
            }
            isFailed -> {
                Text(
                    text = markdown,
                    style = typography.text,
                    color = colors.text,
                    modifier = modifier,
                )
            }
            else -> {
                // First frame of a large non-immediate row (protected by ChatScreen's
                // rememberedRowHeight floor while Dispatchers.Default finishes in ~3-8 ms):
                // avoid flashing unformatted raw `**markdown**` syntax.
                Box(modifier)
            }
        }
    }
}

private fun prepareAndParseDocument(markdown: String, streaming: Boolean): ParsedMarkdownDoc? =
    runCatching {
        val hasMathSyntax = markdown.contains('$') ||
            markdown.contains("\\(") ||
            markdown.contains("\\[") ||
            markdown.contains("\\begin{")
        val inlineExtracted = if (streaming || !hasMathSyntax) {
            null
        } else {
            runCatching { PiInlineMath.extract(markdown) }.getOrNull()
        }
        val activeInlineMath = inlineExtracted?.takeIf { it.hasInlineMath }
        val prepared = when {
            !hasMathSyntax -> PiLatex.PreparedMath(markdown, false)
            inlineExtracted != null && (inlineExtracted.hasInlineMath || inlineExtracted.hasBlockMath) ->
                PiLatex.PreparedMath(inlineExtracted.markdown, false)
            else -> {
                val keepBlockMath = !streaming && piDisplayMathIsStandalone(markdown)
                runCatching { PiLatex.prepare(markdown, keepBlockMath = keepBlockMath) }
                    .getOrElse { PiLatex.PreparedMath(markdown, false) }
            }
        }
        val content = if (!streaming && prepared.text.contains("[^")) {
            runCatching { PiFootnoteMarkdown.rewrite(prepared.text) }.getOrNull() ?: prepared.text
        } else {
            prepared.text
        }
        val root = PiSharedMarkdownParser.buildMarkdownTreeFromString(content as CharSequence)
        val refs = extractPiReferenceLinks(content, root)
        ParsedMarkdownDoc(
            rawMarkdown = markdown,
            streaming = streaming,
            content = content,
            root = root,
            referenceLinks = refs,
            inlineMath = activeInlineMath,
            hasDisplayGrid = prepared.hasDisplayGrid,
        ).also { doc ->
            if (!streaming) PiMarkdownDocCache.put(markdown, doc)
        }
    }.getOrNull()

internal fun piDisplayMathIsStandalone(markdown: String): Boolean {
    if (!markdown.contains("$$")) return false
    var seen = false
    for (line in markdown.lineSequence()) {
        if (!line.contains("$$")) continue
        seen = true
        val trimmed = line.trim()
        if (trimmed == "$$") continue
        val occurrences = countOccurrences(trimmed, "$$")
        if (occurrences != 2) return false
        if (!trimmed.startsWith("$$") || !trimmed.endsWith("$$") || trimmed.length <= 4) return false
    }
    return seen
}

private fun countOccurrences(text: String, needle: String): Int {
    var count = 0
    var index = text.indexOf(needle)
    while (index >= 0) {
        count++
        index = text.indexOf(needle, index + needle.length)
    }
    return count
}
