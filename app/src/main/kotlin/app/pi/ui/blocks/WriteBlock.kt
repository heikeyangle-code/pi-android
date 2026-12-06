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
 * `write` — pi's renderer for the file writer (`core/tools/renderers/write.ts:145-180`).
 *
 * pi draws the *content it was asked to write*, taken from the arguments, not from the
 * result: `formatWriteCall` prints `write <path>` and then `args.content`, highlighted by the
 * path's language and cut at ten lines with `... (N more lines, N total, to expand)`
 * (`:96-127`). The *result* half prints nothing at all on success (`:128-133`: `if
 * (!result.isError) return undefined`) — the successful text `Successfully wrote to <path>`
 * (`core/tools/write.ts:86`) never reaches the screen, and this block does not print it
 * either. On failure pi prints the error text in the error colour (`:134-142`).
 *
 * The arguments stream, so the body can be absent for a moment; that is the same state pi's
 * renderer treats as `[invalid content arg - expected string]` (`:108-109`), and a settled
 * call in that state says so in this app's words.
 *
 * Everything is parsed once per `args` — a tool row recomposes every 200 ms while anything
 * streams (`TOOL_UPDATE_THROTTLE_MS` in `protocol/.../Transcript.kt`).
 */
@Composable
internal fun WriteBlock(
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
    val body = remember(item.args) { ToolOutputParse.writeBody(item.args) }
    val command = remember(item.args) { toolCommandText(item.args) }
    val pending = state == ToolState.Running
    val shown = if (fullOutput) body.lines else body.lines.take(WRITE_PREVIEW_LINES)
    val hidden = (body.totalLines - shown.size).coerceAtLeast(0)
    val failed = state == ToolState.Failed
    val hasBody = body.lines.isNotEmpty() || failed
    val footer = remember(item.output, item.outputTruncated, state, PiLocale.isZh) {
        toolFooterText(item, state)
    }
    ToolActionMenu(command, item.output, null) {
        BlockColumn(modifier) {
            ToolCard(
                item,
                expanded,
                { expanded = !expanded },
            ) {
                ToolHeader(
                    item = item,
                    state = state,
                    title = "write",
                    // pi's `formatWriteCall` (`renderers/write.js:87-90`):
                    //   `${fg("toolTitle", bold("write"))} ${pathDisplay}`
                    // with `pathDisplay = renderToolPath(...)` → `fg("accent", …)`
                    // (`core/tools/render-utils.js:57-63`).
                    subject = listOf(toolPathPart(body.path, fallback = tr("文件", "file"))),
                    right = toolHeaderReading(item, state, count = body.totalLines, showElapsed = false),
                    expanded = expanded,
                    expandable = hasBody,
                )
                if (expanded) {
                    if (body.lines.isEmpty()) {
                        if (failed) {
                            // pi's result half on an error (`renderers/write.ts:134-142`). The
                            // machine face: it is the tool's own result inside the tool card, and
                            // rule #7 puts tool output in mono (裁决 ②-4). The `ErrorBlock`'s
                            // message is a different thing and stays prose.
                            Text(
                                text = item.output,
                                style = PiTheme.text.monoSmall,
                                color = palette.error,
                            )
                        } else if (!pending) {
                            Text(
                                text = TOOL_INVALID_CONTENT,
                                style = PiTheme.text.meta,
                                color = palette.muted,
                            )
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
                                text = tr(
                                    "展开全部（还有 $hidden 行，共 ${body.totalLines} 行）",
                                    "Show all ($hidden more lines, ${body.totalLines} total)",
                                ),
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
                        if (failed) {
                            // The same tool result on the branch that did render source lines —
                            // machine output inside the tool card (裁决 ②-4), as above.
                            Text(
                                text = item.output,
                                style = PiTheme.text.monoSmall,
                                color = palette.error,
                                modifier = Modifier.padding(top = PiSpacing.tiny),
                            )
                        }
                    }
                    if (body.scanCapped) {
                        Text(text = TOOL_SCAN_CAPPED_HINT, style = PiTheme.text.meta, color = palette.muted)
                    }
                }
                ToolImages(item.images, onImageClick)

                ToolFooter(text = footer)
            }
        }
    }
}

/** How long a `write` body may be when the card is merely expanded (pi's ten, `write.ts:117`). */
private const val WRITE_PREVIEW_LINES = 10
