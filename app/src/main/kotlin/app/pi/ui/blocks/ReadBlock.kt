package app.pi.ui.blocks

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.protocol.PiImage
import app.pi.protocol.ToolCall
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * `read` — pi's renderer for the file reader (`core/tools/renderers/read.ts:150-175`).
 *
 * What pi draws, and where each part comes from here:
 *
 *  - the call line `read <path>:<start>-<end>` (`:34-37`; the range is
 *    `formatReadLineRange`, `:28-33`, built from `args.offset`/`args.limit`) —
 *    [ToolHeader] plus [readRange];
 *  - the body, coloured by the path's language (`:126-127`) with trailing blank lines
 *    trimmed (`:38-44`) — [SourceLines], whose line numbers come from that same `offset`;
 *  - pi caps a merely-expanded result at ten lines (`:129`: `maxLines = options.expanded ?
 *    lines.length : 10`) and its second expand shows the rest, with
 *    `... (N more lines, to expand)` in between (`:133-135`);
 *  - pi's own `[Showing lines X-Y of N …]` sentence, which the *tool* appends to its text
 *    (`core/tools/read.ts:64`/`:66`/`:73`), and the truncation report the renderer adds
 *    (`renderers/read.ts:137-146`). Both are printed, in pi's order: the sentence is body
 *    text in pi, the report is its warning line.
 *
 * The body is parsed once per (args, output) — a tool row recomposes on every 200 ms
 * publication while anything streams (`TOOL_UPDATE_THROTTLE_MS` in `protocol/.../Transcript.kt`), so nothing in here may
 * scan a result (F31/F8 in `docs/rendering-review.md`).
 */
@Composable
internal fun ReadBlock(
    item: ToolCall,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    /** A tap on a returned image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val state = toolStateOf(item)
    var expanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    var fullOutput by rememberSaveable { mutableStateOf(false) }
    val body = remember(item.args, item.output) { ToolOutputParse.readBody(item.args, item.output) }
    val range = remember(item.args) { readRange(item.args) }
    val command = remember(item.args) { toolCommandText(item.args) }
    val fullOutputPath = remember(item.details, item.output) { fullOutputPathOf(item.details, item.output) }
    val notice = remember(item.details, fullOutputPath, PiLocale.isZh) {
        truncationNotice(fullOutputPath, truncationOf(item.details))
    }
    // Pi 1.6.0 (#12131)：非视觉模型读取图片时，警告写在 `details.imageUnsupportedByModel`，折叠态也展示。
    val imageUnsupportedBy = remember(item.details) { readImageUnsupportedByModel(item.details) }
    val pending = state == ToolState.Running
    val shown = if (fullOutput) body.lines else body.lines.take(READ_PREVIEW_LINES)
    val hidden = (body.totalLines - shown.size).coerceAtLeast(0)
    val hasBody = body.lines.isNotEmpty() || body.footer != null || body.scanCapped || notice != null
    val footer = remember(item.output, item.outputTruncated, state, PiLocale.isZh) {
        toolFooterText(item, state)
    }
    ToolActionMenu(command, item.output, fullOutputPath) {
        BlockColumn(modifier) {
            ToolCard(
                item,
                expanded,
                { expanded = !expanded },
            ) {
                ToolHeader(
                    item = item,
                    state = state,
                    title = "read",
                    // pi's `formatReadCall` (`renderers/read.js:24-28`):
                    //   `${fg("toolTitle", bold("read"))} ${pathDisplay}${formatReadLineRange(args, theme)}`
                    // `pathDisplay` is `renderToolPath` → `fg("accent", shortenPath(path))`
                    // (`core/tools/render-utils.js:57-63`), and the range is
                    // `fg("warning", ":1-50")` (`renderers/read.js:19-23`). Two tokens on one
                    // line, so the subject is the two runs pi emits — text and order untouched.
                    subject = buildList {
                        add(toolPathPart(body.path, fallback = tr("文件", "file")))
                        if (range.isNotEmpty()) add(ToolCallPart(range, ToolCallToken.Warning))
                    },
                    right = toolHeaderReading(
                        item,
                        state,
                        count = if (range.isNotEmpty()) 0 else body.totalLines,
                        showElapsed = false,
                    ),
                    expanded = expanded,
                    expandable = hasBody,
                )
                if (expanded) {
                    if (body.lines.isEmpty()) {
                        // A settled `read` with no lines is an empty file; while the call is
                        // still running the same state only means "nothing yet".
                        if (!pending) {
                            Text(text = tr("文件为空", "File is empty"), style = PiTheme.text.meta, color = palette.muted)
                        }
                    } else {
                        SourceLines(
                            lines = shown,
                            startLine = body.startLine,
                            path = body.path,
                            color = palette.bodyOnTool,
                            modifier = Modifier.padding(top = PiSpacing.tiny),
                        )
                        if (hidden > 0 && !fullOutput) {
                            ExpandAllLabel(
                                text = tr("展开全部（还有 $hidden 行）", "Show all ($hidden more lines)"),
                                onClick = { fullOutput = true },
                            )
                        } else if (hidden > 0) {
                            Text(
                                text = tr("还有 $hidden 行未显示", "$hidden more lines not shown"),
                                style = PiTheme.text.meta,
                                color = palette.muted,
                                modifier = Modifier.padding(top = PiSpacing.tiny),
                            )
                        }
                    }
                    // pi's own continuation sentence: the tool's text, so it is not coloured
                    // as a warning (pi prints it as body). **Translated**, because it is a
                    // sentence addressed to the reader and the app's own lines beside it are
                    // Chinese — see [readFooterText], which leaves pi's numbers and the
                    // `offset=` spelling alone and hands back anything it does not recognise.
                    // Remembered because the translation runs three regexes, and this row
                    // republishes every 200 ms while anything streams (F31/F8).
                    body.footer?.let { footer ->
                        val sentence = remember(footer, PiLocale.isZh) { readFooterText(footer) }
                        Text(
                            text = sentence,
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            modifier = Modifier.padding(top = PiSpacing.tiny),
                        )
                    }
                    if (body.scanCapped) {
                        Text(text = TOOL_SCAN_CAPPED_HINT, style = PiTheme.text.meta, color = palette.muted)
                    }
                    if (notice != null) ToolNotice(text = notice, copyOnTap = fullOutputPath)
                }
                if (imageUnsupportedBy != null) {
                    ToolNotice(
                        text = tr(
                            "$imageUnsupportedBy 不支持图片输入，模型看到的是占位说明",
                            "$imageUnsupportedBy does not support image input; the model sees a placeholder note",
                        ),
                        copyOnTap = null,
                        modifier = Modifier.padding(top = PiSpacing.tiny),
                    )
                }
                ToolImages(item.images, onImageClick)

                ToolFooter(text = footer)
            }
        }
    }
}

/** How long a `read` body may be when the card is merely expanded (pi's ten, `dist/core/tools/renderers/read.js:95`). */
private const val READ_PREVIEW_LINES = 10
