package app.pi.ui.blocks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import app.pi.ui.theme.numeric

/**
 * `find` — pi's renderer for the filename search (`core/tools/renderers/find.ts`).
 *
 * pi's call line is `find <pattern> in <path> (limit N)` (`:17-32`) and its result is the
 * paths `fd` returned, relativised to the search root (`core/tools/find.ts:268-273`),
 * printed one per line and cut at twenty with `... (N more lines, to expand)` (`:42-53`);
 * the result limit and byte truncation get a warning line (`:55-62`).
 *
 * **This block groups the paths by directory.** pi prints one path per row; grouping is the
 * app's arrangement of the same rows, and the argument for it is the screen: twenty full
 * paths (`app/src/main/kotlin/app/pi/ui/blocks/Foo.kt` …) spend most of their width repeating
 * a prefix, so the heading carries the directory once and each row shows the file name. pi's
 * `fd` output carries no file/directory marker, so no row claims to be one.
 */
@Composable
internal fun FindBlock(
    item: ToolCall,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    /** A tap on a returned image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) = PathListBlock(
    item = item,
    title = "find",
    subject = findSubject(item.args),
    emptyText = tr("没有找到匹配的文件", "No files found matching pattern"),
    preview = FIND_PREVIEW_ENTRIES,
    parse = { ToolOutputParse.findBody(it) },
    modifier = modifier,
    defaultExpanded = defaultExpanded,
    onImageClick = onImageClick,
)

/**
 * `ls` — pi's renderer for the directory listing (`core/tools/renderers/ls.ts`).
 *
 * pi's call line is `ls <path> (limit N)` (`:17-25`), with `"."` for an absent path; the
 * result is the entries `readdir` returned, sorted case-insensitively, with a `"/"` suffix on
 * directories and dotfiles included (`core/tools/ls.ts:108-129`), cut at twenty with
 * `... (N more lines, to expand)` (`renderers/ls.ts:37-45`).
 *
 * **This block splits the entries by that `"/"` suffix** into directories and files. The
 * suffix is pi's own
 * (`if (entryStat.isDirectory()) suffix = "/"`, `core/tools/ls.ts:124`), so the split is a
 * reading of pi's data, not a second lookup — which is why the directory glyph is not
 * invented from anything else.
 */
@Composable
internal fun LsBlock(
    item: ToolCall,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    /** A tap on a returned image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) = PathListBlock(
    item = item,
    title = "ls",
    subject = lsSubject(item.args),
    emptyText = tr("空目录", "(empty directory)"),
    preview = LS_PREVIEW_ENTRIES,
    parse = { ToolOutputParse.lsBody(it) },
    modifier = modifier,
    defaultExpanded = defaultExpanded,
    onImageClick = onImageClick,
)

/**
 * The card `find` and `ls` share: pi gives them separate renderers
 * (`renderers/find.ts:66-77`, `renderers/ls.ts:59-70`) whose bodies differ only in what the
 * rows mean — both print one path per line, both cap the list, both report a limit in the
 * same bracket sentence (`core/tools/find.ts:292`, `ls.ts:155`) — so the app draws one card
 * and passes the four things that differ.
 *
 * @param emptyText pi's own empty answer, in this app's words: "No files found matching
 *   pattern" (`find.ts:261`) or "(empty directory)" (`ls.ts:135`).
 * @param preview entries painted before 「展开全部」; pi's number for that tool.
 * @param parse the one thing that is not shared: which tool's parser reads the result
 *   (`ToolOutputParse.findBody` / `lsBody`). A lambda rather than a flag, so the card cannot
 *   be handed the other tool's rows.
 * @param subject the call line's runs in pi's own tokens — `find` paints its pattern `accent`
 *   and everything after it `toolOutput` (`renderers/find.js:18-24`), `ls` paints the path
 *   `accent` and its limit `toolOutput` (`renderers/ls.js:14-17`); [findSubject] and [lsSubject]
 *   build exactly those runs, and nothing about the text changes.
 */
@Composable
private fun PathListBlock(
    item: ToolCall,
    title: String,
    subject: List<ToolCallPart>,
    emptyText: String,
    preview: Int,
    parse: (String) -> PathBody?,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    /** A tap on a returned image opens the gallery ([PiImageViewer]) at the tapped index. */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
) {
    val body = remember(item.output, PiLocale.isZh) { parse(item.output) }
    if (body == null) {
        // 解析不出结果就回退通用卡：在 rememberSaveable 之前分流，避免运行中→结束/失败切换时拆分 saveable 槽位。
        ToolCallBlock(item, modifier, defaultExpanded, onImageClick)
        return
    }
    val palette = PiTheme.palette
    val state = toolStateOf(item)
    var expanded by rememberSaveable(defaultExpanded) { mutableStateOf(defaultExpanded) }
    var fullOutput by rememberSaveable { mutableStateOf(false) }
    val command = remember(item.args) { toolCommandText(item.args) }
    val fullOutputPath = remember(item.details, item.output) { fullOutputPathOf(item.details, item.output) }
    // Expanded-state only (drawn inside the `if (expanded)` body below), so the collapsed
    // card's shape is untouched. `find` and `ls` each have a limit count of their own beside
    // the shared truncation report — `details.resultLimitReached` (`core/tools/find.js:103`)
    // and `details.entryLimitReached` (`core/tools/ls.js:69`) — and neither had a reader here,
    // so a listing pi had cut looked complete.
    val notice = remember(item.details, fullOutputPath, body.kind, PiLocale.isZh) {
        pathListNotice(fullOutputPath, item.details, entries = body.kind == PathBodyKind.Ls)
    }
    val plan = remember(body, expanded, fullOutput) {
        if (!expanded) {
            emptyList()
        } else {
            capPathGroups(body.groups, if (fullOutput) TOOL_LIST_MAX_ENTRIES else preview)
        }
    }
    val shown = remember(plan) { countEntries(plan) }
    val omitted = (body.entryCount - shown).coerceAtLeast(0)
    val hasBody = body.groups.isNotEmpty() || body.notice != null || body.empty
    // One exit point for this row ([toolFooterText]): the card's own count, pi's exit code
    // and the duration are in the header's reading now, so only `已截断` / `无输出` are left.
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
                    title = title,
                    subject = subject,
                    // v2's `find` / `ls` cards read out as a *count* (`right="12 项"`) —
                    // the tool's own `limit` answer is what those two cards say first — and
                    // the reading puts the duration in front of it. `body.entryCount` is the
                    // number the parse above already produced, handed on rather than re-read.
                    right = toolHeaderReading(
                        item,
                        state,
                        count = body.entryCount,
                        unit = tr("项", if (body.entryCount == 1) "item" else "items"),
                        showElapsed = false,
                    ),
                    expanded = expanded,
                    expandable = hasBody,
                )
                if (expanded) {
                    when {
                        body.empty -> Text(text = emptyText, style = PiTheme.text.meta, color = palette.muted)
                        plan.isEmpty() -> Unit
                        else -> Column(modifier = Modifier.padding(top = PiSpacing.tiny)) {
                            plan.forEach { group ->
                                // **`find`'s row is pi's whole relative path**, so the group's
                                // heading would only repeat the prefix every row already
                                // carries; pi's own renderer prints one path per line and no
                                // heading at all (`core/tools/find.js:268-273`). `ls` keeps its
                                // heading, because there the row *is* pi's entry name and the
                                // heading is pi's own entry kind (the `"/"` suffix).
                                if (body.kind != PathBodyKind.Find) PathGroupHeading(group)
                                group.entries.forEach { entry ->
                                    MonoText(
                                        text = when {
                                            body.kind == PathBodyKind.Find -> findRowPath(group.label, entry.name)
                                            // pi marks a directory by suffixing it with "/"
                                            // (`core/tools/ls.ts:124`), and the row keeps pi's
                                            // own marker because that is the character a user
                                            // copies out of the list.
                                            entry.kind == PathKind.Directory -> entry.name + "/"
                                            else -> entry.name
                                        },
                                        color = palette.bodyOnTool,
                                    )
                                }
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
                            text = tr("展开全部（还有 $omitted 项）", "Show all ($omitted more)"),
                            onClick = { fullOutput = true },
                        )
                    } else if (omitted > 0) {
                        Text(
                            text = tr("还有 $omitted 项未显示", "$omitted more not shown"),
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
 * One group's heading: the directory for a `find` (pi's own `"."` fallback from
 * `renderers/ls.ts:19` for the search root itself) or pi's entry kind for an `ls`, each with
 * how many entries sit under it.
 *
 * The count is a quantity rather than a state (`06 §4`), so it is numeric and muted — the
 * same treatment the `grep` card's group headings carry — and it keeps the machine face so
 * the numbers align.
 */
@Composable
private fun PathGroupHeading(group: PathGroup) {
    val palette = PiTheme.palette
    Row(modifier = Modifier.padding(top = PiSpacing.gutter)) {
        MonoText(
            text = group.label?.takeIf { it.isNotEmpty() } ?: ".",
            // `text`: this is a body row naming what the group holds, not the tool's
            // own name (`toolTitle`'s pi meaning), and it keeps the grep card's
            // sibling heading (`GrepBlock.kt`'s `GrepGroupHeading`) on one colour.
            color = palette.text,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        Text(text = tr("${group.entries.size} 项", if (group.entries.size == 1) "1 item" else "${group.entries.size} items"), style = PiTheme.text.numeric, color = palette.muted, maxLines = 1)
    }
}

/** Entries the `find` card paints before 「展开全部」 (pi's twenty, `dist/core/tools/renderers/find.js:32`). */
private const val FIND_PREVIEW_ENTRIES = 20

/**
 * One `find` row: pi's relative path, put back together from the parser's grouping.
 *
 * The parser groups `find`'s paths by directory because that is what the old card's heading
 * needed (`ToolOutputParse.parsePaths`), and it keeps only the file name in each entry. pi
 * prints the **whole relative path** on every row (`core/tools/find.js:268-273`) and has no
 * grouping, so the row rebuilds it: the directory heading is dropped for `find` and the row
 * carries the string pi wrote — which is also the string a reader selects out of the card.
 *
 * `fd` may report a path with no directory at all; the parser's label is `""` for those and
 * the row is the bare name, exactly as pi printed it.
 */
private fun findRowPath(directory: String?, name: String): String =
    if (directory.isNullOrEmpty()) name else "$directory/$name"

/** Entries the `ls` card paints before 「展开全部」 (pi's twenty, `dist/core/tools/renderers/ls.js:89`). */
private const val LS_PREVIEW_ENTRIES = 20
