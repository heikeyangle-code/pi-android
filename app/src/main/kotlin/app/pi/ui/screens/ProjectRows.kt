package app.pi.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.i18n.tr
import app.pi.protocol.ToolDiff
import app.pi.protocol.TranscriptItem
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiMenu
import app.pi.ui.components.PiMenuItem
import app.pi.ui.components.PiMenuPlacement
import app.pi.ui.components.PiTactile
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.StateTone
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun FolderGlyph() {
    Icon(
        Icons.Rounded.Folder,
        contentDescription = null,
        modifier = Modifier.size(PiSettingsMetrics.searchIconSize),
        tint = PiTheme.palette.muted,
    )
}

internal val WS_EMPTY_DIR_TOP = 24.dp
internal val WS_EMPTY_DIR_BOTTOM = 22.dp
internal val WS_EMPTY_DIR_INSET = 16.dp
internal val WS_EMPTY_DIR_BUTTON_GAP = 14.dp
internal val WS_EMPTY_DIR_HINT_GAP = 10.dp

internal fun diffFor(
    items: List<TranscriptItem>,
    path: String,
    guestWorkspace: String = "",
): ToolDiff? = items.filterIsInstance<ToolDiff>().lastOrNull { item ->
    item.diffText.isNotBlank() && (
        item.path == path ||
            (item.path.isNotEmpty() && WorkspaceFiles.sameFile(item.path, path, guestWorkspace))
        )
}

internal class WorkspaceSessionFile(val file: File, val displayPath: String)

internal val ROOTFS_CRUMB_LABEL: String get() = tr("容器 /", "Root /")

internal enum class WorkspaceSearchScope {
    Folder,
    Names,
    Content;

    val label: String
        get() = when (this) {
            Folder -> tr("当前层", "Folder")
            Names -> tr("文件名", "Names")
            Content -> tr("搜内容", "Content")
        }
}

internal val PI_IGNORED_DIRS: Set<String> = setOf(".git", "node_modules")

internal enum class WorkspaceSort(comparatorOf: () -> Comparator<WorkspaceEntry>) {
    Name({ compareBy<WorkspaceEntry>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }) }),
    Newest({ compareByDescending<WorkspaceEntry> { it.modifiedAt }.thenBy { it.name.lowercase(Locale.ROOT) } }),
    Largest({ compareBy<WorkspaceEntry> { !it.isDirectory }.thenByDescending { it.sizeBytes } }),
    Type({
        compareBy<WorkspaceEntry>(
            { !it.isDirectory },
            { it.name.substringAfterLast('.', "").lowercase(Locale.ROOT) },
            { it.name.lowercase(Locale.ROOT) },
        )
    }),
    ;

    val label: String
        get() = when (this) {
            Name -> tr("名称", "Name")
            Newest -> tr("最近修改", "Modified")
            Largest -> tr("大小", "Size")
            Type -> tr("类型", "Type")
        }

    val comparator: Comparator<WorkspaceEntry> by lazy(comparatorOf)
}

@Composable
internal fun WorkspaceEntryRow(
    entry: WorkspaceEntry,
    sessionChanged: String?,
    diff: ToolDiff?,
    subtitlePrefix: String? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val view = LocalView.current
    val palette = PiTheme.palette
    val rowBg = if (selectionMode && selected) {
        palette.accent.copy(alpha = 0.08f)
    } else {
        Color.Transparent
    }
    Box(
        Modifier
            .fillMaxWidth()
            .background(rowBg),
    ) {
        WsRow(
            title = WorkspaceFiles.middleEllipsis(entry.name, ENTRY_NAME_MAX_CHARS),
            mono = false,
            strong = false,
            lead = {
                if (selectionMode) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                            )
                            .border(
                                width = if (selected) 0.dp else 1.5.dp,
                                color = if (selected) Color.Transparent else MaterialTheme.colorScheme.outline,
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = tr("已选中", "Selected"),
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.surface,
                            )
                        }
                    }
                } else {
                    EntryGlyph(entry.kind, entry.name)
                }
            },
            leadBackground = if (selectionMode) Color.Transparent else null,
            badge = if (sessionChanged != null && !selectionMode) {
                {
                    WsBadge(text = tr("已改", "Edited"), tone = StateTone.Accent, dot = true)
                }
            } else {
                null
            },
            meta = buildString {
                if (!subtitlePrefix.isNullOrEmpty()) append(subtitlePrefix).append(" · ")
                if (entry.isDirectory) {
                    val countText = if (entry.childCountCapped) "${entry.childCount}+" else "${entry.childCount}"
                    append(
                        tr(
                            "${countText}项 · ${relativeTime(entry.modifiedAt)}",
                            "$countText ${if (entry.childCount == 1 && !entry.childCountCapped) "item" else "items"} · ${relativeTime(entry.modifiedAt)}",
                        ),
                    )
                } else {
                    append(relativeTime(entry.modifiedAt))
                }
            },
            value = if (selectionMode) {
                if (!entry.isDirectory) {
                    {
                        Text(
                            WorkspaceFiles.formatSize(entry.sizeBytes),
                            style = PiTheme.text.monoSmall,
                            color = palette.muted,
                            maxLines = 1,
                        )
                    }
                } else {
                    null
                }
            } else if (diff != null && (diff.added > 0 || diff.removed > 0)) {
                {
                    Row(horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.badgeGap)) {
                        Text(
                            "+${diff.added}",
                            style = PiTheme.text.monoSmall,
                            color = palette.toolDiffAdded,
                        )
                        if (diff.removed > 0) {
                            Text(
                                "−${diff.removed}",
                                style = PiTheme.text.monoSmall,
                                color = palette.toolDiffRemoved,
                            )
                        }
                    }
                }
            } else if (entry.isDirectory) {
                {
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = palette.dim,
                    )
                }
            } else {
                {
                    Text(
                        WorkspaceFiles.formatSize(entry.sizeBytes),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
            },
            trail = if (selectionMode) null else { { WsMoreButton(onClick = onMenu) } },
            onClick = {
                if (selectionMode) PiTactile.tick(view)
                onOpen()
            },
            onLongClick = if (onLongPress != null) {
                {
                    PiTactile.longPress(view)
                    onLongPress()
                }
            } else {
                null
            },
        )
    }
}

@Composable
internal fun ContentSearchHitRow(
    hit: ContentHit,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
) {
    val palette = PiTheme.palette
    val parentDir = hit.path.substringBeforeLast('/', "").ifEmpty { null }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onOpen,
            )
            .padding(
                start = PiSettingsMetrics.rowPaddingHorizontal,
                end = 8.dp,
                top = 10.dp,
                bottom = 10.dp,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.rowGap),
        ) {
            Box(
                modifier = Modifier
                    .size(PiSpacing.glyphBox)
                    .clip(RoundedCornerShape(WsShape.small))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                EntryGlyph(hit.entry.kind, hit.entry.name)
            }
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = WorkspaceFiles.middleEllipsis(hit.entry.name, ENTRY_NAME_MAX_CHARS),
                        modifier = Modifier.weight(1f, fill = false),
                        style = PiType.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "L${hit.lineNumber}",
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                        style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        maxLines = 1,
                    )
                }
                if (parentDir != null) {
                    Text(
                        text = parentDir,
                        modifier = Modifier.padding(top = 1.dp),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            WsMoreButton(onClick = onMenu)
        }
        Text(
            text = hit.preview,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = PiSpacing.glyphBox + PiSettingsMetrics.rowGap, end = 6.dp, top = 5.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(8.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
                )
                .padding(horizontal = 8.dp, vertical = 5.dp),
            style = PiTheme.text.monoSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun WorkspaceFilterField(
    value: String,
    onChange: (String) -> Unit,
    searchScope: WorkspaceSearchScope? = null,
    onSelectScope: ((WorkspaceSearchScope) -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val view = LocalView.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = PiSettingsMetrics.pageHorizontal,
                vertical = 6.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RoundedCornerShape(12.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f),
                    borderWidth = PiSpacing.hairlineThin,
                ),
            propagateMinConstraints = true,
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Rounded.Search,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = palette.muted,
                )
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = PiTheme.text.prose.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (value.isEmpty()) {
                                Text(
                                    when (searchScope) {
                                        WorkspaceSearchScope.Names -> tr("全项目递归搜索文件名…", "Search file names across project…")
                                        WorkspaceSearchScope.Content -> tr("搜索项目内文本文件内容…", "Search text inside project files…")
                                        else -> tr("筛选当前目录的文件名…", "Filter files in this folder…")
                                    },
                                    style = PiTheme.text.prose,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
                if (value.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .piClickable(
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) { onChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = tr("清除筛选", "Clear filter"),
                            modifier = Modifier.size(16.dp),
                            tint = palette.muted,
                        )
                    }
                }
            }
        }
        if (searchScope != null && onSelectScope != null) {
            val trackBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer
            val activeBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
            val trackBorder = palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f)
            val activeBorder = palette.borderMuted.copy(alpha = if (isDark) 0.75f else 0.90f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(10.dp),
                        containerColor = trackBg,
                        borderColor = trackBorder,
                        borderWidth = PiSpacing.hairlineThin,
                    ),
                propagateMinConstraints = true,
            ) {
                Row(
                    modifier = Modifier.padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    WorkspaceSearchScope.entries.forEach { scope ->
                        val active = scope == searchScope
                        val tabBg by animateColorAsState(
                            targetValue = if (active) activeBg else Color.Transparent,
                            animationSpec = PiMotion.tweenQuick(),
                            label = "ws-scope-bg",
                        )
                        val tabText by animateColorAsState(
                            targetValue = if (active) MaterialTheme.colorScheme.onSurface else palette.muted,
                            animationSpec = PiMotion.tweenQuick(),
                            label = "ws-scope-fg",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .piSurface(
                                    depth = if (active) PiDepth.Raised else PiDepth.Flat,
                                    shape = RoundedCornerShape(7.dp),
                                    containerColor = tabBg,
                                    borderColor = if (active) activeBorder else null,
                                    borderWidth = if (active) PiSpacing.hairlineThin else 0.dp,
                                )
                                .piClickable(
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.None,
                                ) {
                                    if (!active) {
                                        PiTactile.tick(view)
                                        onSelectScope(scope)
                                    }
                                },
                            propagateMinConstraints = true,
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = scope.label,
                                    style = PiTheme.text.meta.copy(
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = tabText,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Calm M3 project switcher inside `PiTopBar(titleContent = ...)`. */
@Composable
internal fun ProjectTopBarSwitcher(
    workspaceName: String,
    relativePath: String,
    isExternal: Boolean,
    trustLabel: String?,
    trustTrusted: Boolean?,
    onSwitchProject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val trustDotColor = when {
        trustLabel == null -> null
        trustTrusted == true -> palette.success
        trustTrusted == false -> palette.error
        else -> palette.warning
    }
    val scopePrefix = if (isExternal) tr("设备", "Device") else tr("沙盒", "Sandbox")
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .piClickable(
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Click,
                indication = null,
                onClick = onSwitchProject,
            )
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = workspaceName,
                style = PiType.topBarTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (trustDotColor != null) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(trustDotColor),
                )
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = tr("切换项目", "Switch Project"),
                modifier = Modifier.size(18.dp),
                tint = palette.muted,
            )
        }
        Text(
            text = "$scopePrefix · $relativePath",
            style = PiTheme.text.monoSmall,
            color = palette.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact single-row file toolbar: count, on-demand Session Changes pill (only when > 0),
 * multi-select, dotfiles visibility, sort dropdown, and search toggle.
 */
@Composable
internal fun WorkspaceInlineSearchSortBar(
    fileCount: Int?,
    changedCount: Int,
    onOpenChanges: () -> Unit,
    sortMode: WorkspaceSort,
    sortMenuExpanded: Boolean,
    onSortMenuToggle: (Boolean) -> Unit,
    onSelectSort: (WorkspaceSort) -> Unit,
    showIgnored: Boolean,
    onToggleIgnored: () -> Unit,
    hideDotFiles: Boolean,
    onToggleDotFiles: () -> Unit,
    filterOpen: Boolean,
    filterActive: Boolean,
    onToggleFilter: () -> Unit,
    selectionMode: Boolean = false,
    selectedCount: Int = 0,
    allSelected: Boolean = false,
    onToggleSelectionMode: (() -> Unit)? = null,
    onSelectAll: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = PiSettingsMetrics.pageHorizontal + 2.dp,
                end = PiSettingsMetrics.pageHorizontal - 2.dp,
                top = 10.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (selectionMode) {
            Text(
                text = tr("已选 $selectedCount 项", "$selectedCount selected"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            if (onSelectAll != null) {
                WsChip(
                    text = if (allSelected) tr("取消全选", "Deselect all") else tr("全选", "Select all"),
                    solid = false,
                    onClick = onSelectAll,
                )
            }
            if (onToggleSelectionMode != null) {
                WsChip(
                    text = tr("完成", "Done"),
                    solid = true,
                    onClick = onToggleSelectionMode,
                )
            }
            return
        }
        Text(
            text = tr("文件", "Files"),
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = palette.muted,
            maxLines = 1,
        )
        if (fileCount != null) {
            Text(
                text = "$fileCount",
                style = PiTheme.text.monoSmall,
                color = palette.dim,
                maxLines = 1,
            )
        }
        if (changedCount > 0) {
            Box(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(999.dp),
                        containerColor = palette.accent.copy(alpha = 0.12f),
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                        onClick = onOpenChanges,
                    ),
                propagateMinConstraints = true,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.EditNote,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = palette.accent,
                    )
                    Text(
                        text = tr("改动 $changedCount", "$changedCount edited"),
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        if (onToggleSelectionMode != null && (fileCount ?: 0) > 0) {
            ToolbarIconButton(
                icon = Icons.Rounded.Checklist,
                contentDescription = tr("多选文件", "Select multiple files"),
                active = false,
                onClick = onToggleSelectionMode,
            )
        }
        ToolbarIconButton(
            icon = if (hideDotFiles) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
            contentDescription = if (hideDotFiles) {
                tr("显示隐藏文件", "Show hidden files")
            } else {
                tr("隐藏点文件", "Hide dotfiles")
            },
            active = hideDotFiles,
            onClick = onToggleDotFiles,
        )
        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                    ) { onSortMenuToggle(true) }
                    .padding(horizontal = 7.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = sortMode.label,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = tr("排序方式", "Sort order"),
                    modifier = Modifier.size(14.dp),
                    tint = palette.muted,
                )
            }
            if (sortMenuExpanded) PiMenu(
                expanded = true,
                onDismiss = { onSortMenuToggle(false) },
                placement = PiMenuPlacement.Below,
                items = WorkspaceSort.entries.map { mode ->
                    PiMenuItem(mode.label) {
                        onSelectSort(mode)
                        onSortMenuToggle(false)
                    }
                } + PiMenuItem(
                    if (showIgnored) tr("收起 .git / node_modules", "Hide .git / node_modules")
                    else tr("显示 .git / node_modules", "Show .git / node_modules"),
                ) {
                    onToggleIgnored()
                    onSortMenuToggle(false)
                },
            )
        }
        ToolbarIconButton(
            icon = Icons.Rounded.Search,
            contentDescription = tr("搜索文件与内容", "Search files & content"),
            active = filterOpen || filterActive,
            onClick = onToggleFilter,
        )
    }
}

@Composable
private fun ToolbarIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val bgColor by animateColorAsState(
        targetValue = if (active) palette.accent.copy(alpha = 0.12f) else Color.Transparent,
        animationSpec = PiMotion.tweenQuick(),
        label = "ws-toolbar-bg",
    )
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bgColor)
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(18.dp),
            tint = if (active) palette.accent else palette.muted,
        )
    }
}

@Composable
internal fun ProjectConfigQuickCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val shape = RoundedCornerShape(WsShape.medium)
    Box(
        modifier = modifier
            .piSurface(
                depth = PiDepth.Card,
                shape = shape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = palette.borderMuted.copy(alpha = 0.45f),
            )
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            ),
        propagateMinConstraints = true,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PiIconTile(
                icon = icon,
                size = 34.dp,
                iconSize = 18.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = PiType.rowTitle.copy(fontSize = 14.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = palette.dim,
            )
        }
    }
}

/** Sticky full-width M3 path bar directly beneath `PiTopBar`. */
@Composable
internal fun WorkspacePathBar(
    workspaceName: String,
    inside: Boolean,
    homeSize: Int,
    crumbs: List<String>,
    rootLabel: String,
    locationLabel: String,
    canSetAsProject: Boolean,
    scrolled: Boolean = false,
    onUp: () -> Unit,
    onOpenLocations: () -> Unit,
    onHome: () -> Unit,
    onGo: (Int) -> Unit,
    onSetAsProject: () -> Unit,
) {
    val palette = PiTheme.palette
    val scroll = rememberScrollState()
    val atRoot = inside && crumbs.size == homeSize
    val canStepUp = crumbs.isNotEmpty()
    val hairlineColor = palette.borderMuted.copy(alpha = if (scrolled) 0.65f else 0.35f)

    LaunchedEffect(crumbs, locationLabel) {
        delay(40)
        scroll.animateScrollTo(scroll.maxValue)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.pageBg)
            .drawBehind {
                val strokePx = PiSpacing.hairlineThin.toPx()
                drawLine(
                    color = hairlineColor,
                    start = Offset(0f, size.height - strokePx / 2f),
                    end = Offset(size.width, size.height - strokePx / 2f),
                    strokeWidth = strokePx,
                )
            }
            .padding(
                start = PiSettingsMetrics.pageHorizontal,
                end = PiSettingsMetrics.pageHorizontal,
                top = 4.dp,
                bottom = 8.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (canStepUp) {
            PathBarIconButton(
                icon = Icons.Rounded.ArrowUpward,
                description = tr("返回上一级目录", "Up one folder"),
                emphasize = true,
                onClick = onUp,
            )
        }

        val locShape = RoundedCornerShape(9.dp)
        Row(
            modifier = Modifier
                .heightIn(min = 30.dp)
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = locShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                )
                .piClickable(
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.Tick,
                    onClick = onOpenLocations,
                )
                .padding(start = 9.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = locationLabel,
                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = tr("快速跳转位置", "Jump to location"),
                modifier = Modifier.size(14.dp),
                tint = palette.muted,
            )
        }

        if (!atRoot) {
            PathBarIconButton(
                icon = Icons.Rounded.Home,
                description = tr("回到当前项目", "Back to project root"),
                emphasize = false,
                onClick = onHome,
            )
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sep: @Composable () -> Unit = {
                Text(
                    "/",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = PiTheme.text.monoSmall,
                    color = palette.dim,
                    maxLines = 1,
                )
            }
            if (inside) {
                Crumb(
                    text = workspaceName,
                    mono = false,
                    current = atRoot,
                    onClick = onHome,
                )
                crumbs.drop(homeSize).forEachIndexed { i, segment ->
                    sep()
                    Crumb(
                        text = segment,
                        mono = true,
                        current = homeSize + i == crumbs.lastIndex,
                        onClick = { onGo(homeSize + i + 1) },
                    )
                }
            } else {
                Crumb(text = rootLabel, mono = true, current = crumbs.isEmpty(), onClick = { onGo(0) })
                crumbs.forEachIndexed { i, segment ->
                    sep()
                    Crumb(
                        text = segment,
                        mono = true,
                        current = i == crumbs.lastIndex,
                        onClick = { onGo(i + 1) },
                    )
                }
            }
        }

        if (canSetAsProject) {
            WsChip(
                text = tr("设为项目", "Set Project"),
                solid = true,
                onClick = onSetAsProject,
            )
        }
    }
}

@Composable
private fun Crumb(text: String, mono: Boolean, current: Boolean, onClick: () -> Unit) {
    Text(
        text,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .then(
                if (current) {
                    Modifier
                } else {
                    Modifier.piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Click,
                        onClick = onClick,
                    )
                },
            )
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .widthIn(max = CRUMB_MAX_WIDTH),
        style = (if (mono) PiTheme.text.monoSmall else PiTheme.text.meta).let {
            if (current) it.copy(fontWeight = FontWeight.SemiBold) else it
        },
        color = if (current) MaterialTheme.colorScheme.onSurface else PiTheme.palette.muted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private val CRUMB_MAX_WIDTH = 170.dp

@Composable
private fun PathBarIconButton(
    icon: ImageVector,
    description: String,
    emphasize: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(30.dp)
            .piSurface(
                depth = PiDepth.Flat,
                shape = RoundedCornerShape(9.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            )
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            modifier = Modifier.size(16.dp),
            tint = if (emphasize) MaterialTheme.colorScheme.onSurface else PiTheme.palette.muted,
        )
    }
}

private const val ENTRY_NAME_MAX_CHARS = 30

private val CODE_EXTS = setOf(
    "kt", "kts", "java", "ts", "tsx", "js", "mjs", "cjs", "jsx", "py", "rs", "go",
    "c", "h", "cpp", "hpp", "cc", "sh", "bash", "zsh", "css", "scss", "sql", "rb", "php", "swift", "dart",
)
private val CONFIG_EXTS = setOf("json", "jsonc", "yaml", "yml", "toml", "xml", "properties", "gradle", "env", "ini", "lock")
private val DOC_EXTS = setOf("md", "markdown", "mdx", "txt", "rst")
private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk", "aar")
private val AUDIO_ICON_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")

@Composable
private fun entryIconTint(kind: WorkspaceEntryKind, name: String): Color {
    val isDark = PiTheme.isDark
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val calmNeutral = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
    return when {
        kind == WorkspaceEntryKind.Directory -> if (isDark) Color(0xFFD6A85C) else Color(0xFFA8721E)
        kind == WorkspaceEntryKind.Archive || ext in ARCHIVE_EXTS -> if (isDark) Color(0xFFC29B6B) else Color(0xFF8C6239)
        kind == WorkspaceEntryKind.Pdf -> if (isDark) Color(0xFFE07A7A) else Color(0xFFB53D3D)
        kind == WorkspaceEntryKind.Binary -> PiTheme.palette.muted
        else -> calmNeutral
    }
}

@Composable
internal fun EntryGlyph(kind: WorkspaceEntryKind, name: String = "") {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    val tint = entryIconTint(kind, name)
    val iconSize = PiSettingsMetrics.searchIconSize
    when {
        kind == WorkspaceEntryKind.Directory -> Icon(
            Icons.Rounded.Folder,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Pdf -> Icon(
            Icons.Rounded.PictureAsPdf,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Svg -> Icon(
            Icons.Rounded.Draw,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Archive || ext in ARCHIVE_EXTS -> Icon(
            Icons.Rounded.FolderZip,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Binary -> Icon(
            imageVector = WsBinaryFileGlyph,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Image -> Icon(
            Icons.Rounded.Image,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Media -> Icon(
            if (ext in AUDIO_ICON_EXTS) Icons.Rounded.Audiotrack else Icons.Rounded.Movie,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        kind == WorkspaceEntryKind.Html -> Icon(
            Icons.Rounded.Language,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        ext in DOC_EXTS -> Icon(
            Icons.Rounded.Description,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        ext in CONFIG_EXTS -> Icon(
            Icons.Rounded.DataObject,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        ext in CODE_EXTS -> Icon(
            Icons.Rounded.Code,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )

        else -> Icon(
            Icons.AutoMirrored.Rounded.InsertDriveFile,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )
    }
}
