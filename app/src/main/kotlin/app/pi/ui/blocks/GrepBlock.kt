package app.pi.ui.blocks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.protocol.PiImage
import app.pi.protocol.ToolCall
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.numeric

/**
 * `grep` — pi's renderer for the content search (`core/tools/renderers/grep.ts`).
 *
 * pi's call line is `grep /pattern/ in <path> (glob) limit N` (`:17-35`) and its result is
 * the tool's own rows, printed in order and cut at fifteen lines with
 * `... (N more lines, to expand)` (`:36-56`); truncation and the match limit are reported in
 * a warning line (`:58-67`). Every row keeps its line number and file, because the tool
 * prints them (`core/tools/grep.ts:211`: `${relativePath}:${line}: ${text}`, and
 * `${relativePath}-${line}- ${text}` for the context lines a `context` argument asks for,
 * `:212`).
 *
 * **This block groups those rows by file**, which pi's terminal renderer does not do — it
 * prints one line per match. Grouping is the app's arrangement of the same rows, and the
 * reason is the phone: a hundred matches over a dozen files read as a list of files with
 * counts, not as a hundred undifferentiated lines. No row is dropped, reordered or invented;
 * the group heading is the path pi printed and the number beside it is a count of pi's rows.
 * A row that matches neither shape is kept as-is, and a result with no recognised row at all
 * answers `null` so the caller draws the generic card instead.
 *
 * Parsed once per result (`remember`), because a tool row recomposes every 200 ms while
 * anything streams (`TOOL_UPDATE_THROTTLE_MS` in `protocol/.../Transcript.kt`); the painted list is capped at
 * [TOOL_LIST_MAX_ENTRIES] and says how many matches it left out.
 */
@Composable
internal fun GrepBlock(
    item: ToolCall,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    /** A tap on a returned image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) {
    val body = remember(item.output) { ToolOutputParse.grepBody(item.output) }
    if (body == null) {
        // 解析不出结果就回退通用卡：在 rememberSaveable 之前分流，避免运行中→结束/失败切换时拆分 saveable 槽位。
        ToolCallBlock(item, modifier, defaultExpanded, onImageClick)
        return
    }
    val palette = PiTheme.palette
    val state = toolStateOf(item)
    var expanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    var fullOutput by rememberSaveable { mutableStateOf(false) }
    val subject = remember(item.args) { grepSubject(item.args) }
    val command = remember(item.args) { toolCommandText(item.args) }
    val fullOutputPath = remember(item.details, item.output) { fullOutputPathOf(item.details, item.output) }
    // Expanded-state only (this row is drawn inside the `if (expanded)` body below), so it
    // adds nothing to the collapsed card's shape. It is [grepNotice] rather than
    // [truncationNotice] because pi's grep warning line carries **three** counts
    // (`renderers/grep.js:194-206`) and this app read only one of them: a search cut at pi's
    // 100-match limit, or one whose long lines were dropped, used to report nothing at all.
    val notice = remember(item.details, fullOutputPath, PiLocale.isZh) {
        grepNotice(fullOutputPath, item.details)
    }
    val plan = remember(body, expanded, fullOutput) {
        if (!expanded) {
            emptyList()
        } else {
            capGrepGroups(body.groups, if (fullOutput) TOOL_LIST_MAX_ENTRIES else GREP_PREVIEW_MATCHES)
        }
    }
    val shownMatches = remember(plan) { countMatches(plan) }
    val omitted = (body.matchCount - shownMatches).coerceAtLeast(0)
    val hasBody = body.groups.isNotEmpty() || body.notice != null || body.empty
    // One exit point for this row ([toolFooterText]): only `已截断` / `无输出` are left to it,
    // because the state, the two counts, pi's exit code and the duration all live in the
    // header's reading now.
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
                    title = "grep",
                    subject = subject,
                    // The reading is this card's own two counts, from the parse above —
                    // pi reports matches per file, and the file count is pi's own number
                    // (`core/tools/renderers/grep.ts`), not the capped group list's size.
                    right = toolHeaderReading(
                        item,
                        state,
                        count = body.matchCount,
                        unit = tr("处", if (body.matchCount == 1) "match" else "matches"),
                        extra = if (body.fileCount > 1) tr("${body.fileCount} 文件", "${body.fileCount} files") else null,
                        showElapsed = false,
                    ),
                    expanded = expanded,
                    expandable = hasBody,
                )
                if (expanded) {
                    when {
                        body.empty -> Text(
                            text = tr("没有匹配", "No matches found"),
                            style = PiTheme.text.meta,
                            color = palette.muted,
                        )

                        plan.isEmpty() -> Unit
                        else -> Column(modifier = Modifier.padding(top = PiSpacing.tiny)) {
                            plan.forEach { group ->
                                GrepGroupHeading(group.path, group.matches.size)
                                group.matches.forEach { match -> GrepRow(match) }
                            }
                            body.raw.forEach { raw ->
                                MonoText(
                                    text = raw,
                                    color = palette.muted,
                                    modifier = Modifier.padding(top = PiSpacing.tiny),
                                )
                            }
                        }
                    }
                    if (omitted > 0 && !fullOutput) {
                        ExpandAllLabel(
                            text = tr("展开全部（还有 $omitted 处）", "Show all ($omitted more)"),
                            onClick = { fullOutput = true },
                        )
                    } else if (omitted > 0) {
                        Text(
                            text = tr("还有 $omitted 处未显示", "$omitted more not shown"),
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            modifier = Modifier.padding(top = PiSpacing.tiny),
                        )
                    }
                    if (body.scanCapped) {
                        Text(text = TOOL_SCAN_CAPPED_HINT, style = PiTheme.text.meta, color = palette.muted)
                    }
                    body.notice?.let { ToolNotice(text = it, copyOnTap = null) }
                    if (notice != null) ToolNotice(text = notice, copyOnTap = fullOutputPath)
                }
                ToolImages(item.images, onImageClick)

                ToolFooter(text = footer)
            }
        }
    }
}

/**
 * One file's heading: the path pi printed, plus how many of its rows are below.
 *
 * The count is a **quantity, not a state** (`06 §4`: a number belongs in plain numeric
 * text, `theme/PiStateChip.kt`), so it is mono and muted — v2's own treatment
 * (`mono t12 c-muted`) — rather than a chip. It keeps the machine face so the counts
 * line up down the card and do not jitter as a live search grows.
 */
@Composable
private fun GrepGroupHeading(path: String, matches: Int) {
    val palette = PiTheme.palette
    Row(modifier = Modifier.padding(top = PiSpacing.gutter)) {
        // `text`, which is v2's own colour for this row (`direction-b-v2.html:1664`
        // draws the file name `c-text`). pi's `toolTitle` is the tool *name*'s
        // colour, not a body row's.
        MonoText(text = path, color = palette.text, modifier = Modifier.weight(1f), maxLines = 1)
        Text(text = tr("$matches 处", if (matches == 1) "1 match" else "$matches matches"), style = PiTheme.text.numeric, color = palette.muted, maxLines = 1)
    }
}

/**
 * One match: pi's line number in the gutter, its text beside it.
 *
 * `context` rows — the lines a `context` argument pulled in around a match — are painted
 * exactly like the match rows, and that is deliberate: pi's grep renderer has no context
 * branch at all (`core/tools/renderers/grep.ts:44` paints every line of the result with
 * `toolOutput`). This KDoc used to claim they take a `contextOnTool` colour; **no such
 * token exists in pi's theme** — the diff renderer uses `toolDiffContext`
 * (`modes/interactive/components/diff.ts:89`、`:141`, declared at
 * `modes/interactive/theme/theme.ts:73`) and it is the only consumer. See [GrepRow]'s
 * comment on the `toolOutput` token below.
 */
@Composable
private fun GrepRow(match: GrepMatch) {
    val palette = PiTheme.palette
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = match.line?.toString().orEmpty(),
            modifier = Modifier.width(PiSpacing.lineNumberColumn),
            style = PiTheme.text.monoSmall,
            // `muted`, not `dim`: `dim` is 2.54:1 on `toolPendingBg` and 2.32:1 on
            // `toolSuccessBg`, under spec §9's 3:1 metadata floor — the same defect
            // F12 kept out of the user bubble. v2 draws this column `c-muted`
            // (`direction-b-v2.html:1665`), and the sibling gutter in
            // `ToolBodyText.kt:71` is `muted` too.
            color = palette.muted,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
        MonoText(
            text = match.text,
            // **One token for every match line**, context or not: pi's grep renderer paints the
            // whole result body with `toolOutput` and has no context branch at all —
            //   `text += `\n${displayLines.map((line) => theme.fg("toolOutput", line)).join("\n")}``
            // (`core/tools/renderers/grep.js:30-37`). `toolDiffContext` exists precisely for the
            // diff renderer's unchanged lines (`components/diff.js:78`, `:127`) and nowhere else
            // in pi, so this row was borrowing a diff token for a grep line — and it only showed
            // on a theme where the two differ.
            color = palette.toolOutput,
            modifier = Modifier.weight(1f),
        )
    }
}

/** How many matches the card paints before 「展开全部」 (pi's fifteen, `dist/core/tools/renderers/grep.js:186`). */
private const val GREP_PREVIEW_MATCHES = 15
