package app.pi.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.ui.PiTopBar
import app.pi.ui.components.EffectiveKind
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.piStagger
import kotlinx.serialization.json.JsonPrimitive
import androidx.compose.ui.unit.dp

/**
 * Settings level 1: one group, rendered straight from the registry.
 *
 * Rows are still **grouped** by their `section`, but the group is now only a card's
 * boundary: there is no section header and no「N 项」on it — 设置面与「设备能力」页同一套
 * （一张接一张的卡、卡内不分组）。The screen owns its editor state, so it is usable
 * on its own, and it accepts a [highlightKey] so a jump can scroll to a row and
 * tint it (spec §6.3).
 */
@Composable
fun SettingsGroupScreen(
    groupId: String,
    store: PiSettingsStore,
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    highlightKey: String? = null,
    /**
     * A counter that changes when a row's value has to be read again — **无论那次改动是本 App
     * 自己写的还是外部的**。
     *
     * The rows read `store.read(...)` during composition, and the real store
     * (`PiSettingsFileStore`) is not snapshot state, so a write cannot recompose anything by
     * itself — an edited `settings.json` kept showing the old value until the user left and
     * re-entered the group. Rebuilding the row list on a new epoch re-reads every value.
     *
     * 两个来源都走这个参数，缺一个就会留下一类「调了不管事」：外部改动由 `PiFileWatch`
     * 的 epoch 报（它只覆盖被监视的 pi 文件），本进程自己的写入由 `PiSettingsStack` 的
     * `writeEpoch` 报 —— `app.*` 写的是没被监视的 `app-prefs.json`，只靠前者刷新不了
     * （`PiSettingsStack.kt` 里 `writeEpoch` 的注释是完整的推导）。
     */
    freshness: Int = 0,
    knownThemes: List<PiThemeEntry> = emptyList(),
    themeNotes: List<String> = emptyList(),
    themeError: String? = null,
    onSettingWritten: (String) -> Unit = {},
    onRunAction: ((PiSetting) -> Unit)? = null,
    /**
     * Rows whose work is not a one-shot command but a screen of their own, by key:
     * the credential form and the local-model endpoint form, which are Action rows,
     * plus the read-only `packages` row, which must open the package manager rather
     * than a list editor (see `PiSettingsStack.hostActions`). Such a row opens that
     * screen directly: its description already is the explanation, so an extra
     * 执行/取消 confirmation would be one tap that decides nothing.
     *
     * Empty by default, which leaves every row on the [onRunAction] path — the
     * behaviour every existing caller has.
     */
    hostActions: Map<String, () -> Unit> = emptyMap(),
    /**
     * Values that do not live in the settings store, by key: the read-only
     * 运行时 rows, whose facts come from the runtime tree and the running
     * service (see [RuntimeFacts]). An override is rendered verbatim instead of
     * `display(store value)`, so a row can never fall back to a default that
     * looks like a reading — the host always supplies either the real value or a
     * sentence saying why it could not be read.
     *
     * Empty by default: every other row keeps reading the store.
     */
    valueOverrides: Map<String, String> = emptyMap(),
    /**
     * **Evidence under a read-only row**, by key: the proroot gate's recorded
     * per-phase lines, which the 运行时（实际生效）row shows so that "why is proroot
     * not in use" is answerable without opening the diagnostic report.
     *
     * Same shape and same rule as [valueOverrides]: the host already has the lines
     * (it read the probe cache once, off the main thread, to build the row's value) and
     * hands the finished, bounded string down. This screen only lays it out — it never
     * reads a file, a probe cache or a `.so` digest, and it never runs a probe. A row
     * with no entry renders exactly as before; an entry is a *block* of lines, not a
     * value, so it is a map of its own rather than a [valueOverrides] value (which the
     * row draws with `maxLines = 1`).
     */
    detailOverrides: Map<String, String> = emptyMap(),
    /**
     * The host's engine restart, offered by the badge explanation of a
     * [EffectiveKind.RestartEngine] row ("重启引擎"). Null hides that button, which
     * is right where no engine hook exists: the row's own explanation still says
     * what has to happen.
     *
     * [EffectiveKind.AutoRestartEngine] rows deliberately do **not** use it, even
     * when this is non-null: their write already restarted the engine, so a button
     * would either repeat that or fall through to the generic action channel and
     * answer 「当前不可用」 for a row that is working. See the `when` at the
     * `PiEffectiveDialog` call.
     */
    onRestartEngine: (() -> Unit)? = null,
    availableModels: List<app.pi.protocol.PiResponses.ModelInfo> = emptyList(),
    onLoadAvailableModels: () -> Unit = {},
) {
    val group = PiSettingsCatalog.group(groupId)
    val sections = remember(groupId, freshness, PiLocale.isZh) { buildGroupSections(groupId) }
    val listState = rememberLazyListState()
    val played = remember { mutableSetOf<Any>() }

    var editing by remember { mutableStateOf<PiSetting?>(null) }
    var explaining by remember { mutableStateOf<PiSetting?>(null) }
    var confirming by remember { mutableStateOf<PiSetting?>(null) }

    // 行上的三个动作。危险行（「紧急停止」）就在「运行时与诊断」组自己的
    // `section = "动作"` 里，走的就是下面这一套，页面上没有第二处画它。
    val openRow: (PiSetting) -> Unit = { setting ->
        val hostAction = hostActions[setting.key]
        if (hostAction != null) {
            hostAction()
        } else if (setting.kind == PiRowKind.Action) {
            confirming = setting
        } else if (setting.kind != PiRowKind.Switch && !setting.readOnly) {
            // 只读行（运行时那六行）没有可打开的东西：`PiSettingRow` 早就没给它们 chevron，
            // 但点击一直通着 —— 点「pi 版本」（行上是当时的引擎版本 `0.85.1`）会打开一个空的、禁用的
            // 文本框。判据与 chevron 用同一个 `readOnly`，两处不再分叉
            // （`docs/settings-audit-impl.md` §B4）。
            editing = setting
        }
    }
    val toggleRow: (PiSetting, Boolean) -> Unit = { setting, next ->
        store.write(setting.key, JsonPrimitive(next))
        // Switch rows write in place, so they never reach the editor sheet's
        // callback; a switch the app reads (the thinking toggle, timestamps, tool
        // expansion) would otherwise stay inert.
        onSettingWritten(setting.key)
    }

    // 换一个分组就回到顶部：`listState` 由 `rememberLazyListState()` 持有，而它**不随
    // `groupId` 重置**，所以从长分组（运行时与诊断）退到短分组时列表会停在分组底部之外
    // （`docs/settings-audit-impl.md` §B15）。放在命中跳转之前，让"从搜索跳进来"仍然
    // 滚到命中的那一节。
    LaunchedEffect(groupId) {
        listState.scrollToItem(0)
    }

    LaunchedEffect(highlightKey, groupId) {
        if (highlightKey == null) return@LaunchedEffect
        // 一个分区是一个 LazyColumn item（分区头 + 装行的卡片），所以命中的目标
        // 索引是「包含这一行的那个分区」，不是行在注册表里的序号。
        val index = sections.indexOfFirst { section ->
            section.settings.any { it.key == highlightKey }
        }
        if (index >= 0) listState.animateScrollToItem(index)
    }

    // 使用 derivedStateOf 避免滚动时每像素触发整页重组。
    val scrolled by remember(listState) {
        androidx.compose.runtime.computedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
        }
    }
    val showSectionHeaders = sections.size > 1
    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(
            title = group?.title ?: tr("设置", "Settings"),
            onBack = onBack,
            scrolled = scrolled,
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                top = PiSettingsMetrics.groupGap,
                bottom = contentPadding.calculateBottomPadding() + app.pi.ui.theme.PiSpacing.scrollBottom,
            ),
        ) {
            itemsIndexed(sections, key = { idx, s -> "$idx:${s.title}" }, contentType = { _, _ -> "settings_section" }) { index, section ->
                if (showSectionHeaders && section.title.isNotBlank()) {
                    Text(
                        text = section.title,
                        modifier = Modifier
                            .piStagger(index = index, key = section.title, played = played)
                            .padding(
                                start = PiSettingsMetrics.pageHorizontal + app.pi.ui.theme.PiSpacing.small,
                                end = PiSettingsMetrics.pageHorizontal,
                                bottom = PiSettingsMetrics.groupHeaderGap,
                            ),
                        style = PiTheme.text.meta,
                        color = PiTheme.palette.muted,
                    )
                }
                app.pi.ui.components.PiCardGroup(
                    modifier = Modifier
                        .piStagger(index = index, key = section.title, played = played)
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                        .padding(bottom = PiSettingsMetrics.groupGap),
                ) {
                    section.settings.forEach { setting ->
                        item(key = setting.key, contentPadding = PaddingValues(0.dp)) {
                            SettingSlot(
                                setting = setting,
                                store = store,
                                freshness = freshness,
                                valueOverrides = valueOverrides,
                                detailOverrides = detailOverrides,
                                highlighted = setting.key == highlightKey,
                                onToggle = toggleRow,
                                onOpen = openRow,
                                onExplain = { explaining = it },
                            )
                        }
                    }
                }
            }
        }
    }

    val openEditor = editing
    if (openEditor != null) {
        PiSettingEditorSheet(
            setting = openEditor,
            store = store,
            // The sheet must start from the value the row showed: the 运行时 rows render a
            // `RuntimeFacts` override, not the store value.
            valueOverrides = valueOverrides,
            knownThemes = knownThemes,
            themeNotes = themeNotes,
            themeError = themeError,
            availableModels = availableModels,
            onLoadAvailableModels = onLoadAvailableModels,
            onDismiss = { editing = null },
            // Every write is announced, not just the theme: several keys
            // (`hideThinkingBlock`, the `app.appearance.*` rows) are read by the
            // app itself, and this screen is the only place that knows one
            // changed. Without this they would be inert again.
            onWritten = { written -> onSettingWritten(written.key) },
        )
    }

    val openExplanation = explaining
    if (openExplanation != null) {
        val run = onRunAction
        PiEffectiveDialog(
            kind = openExplanation.effective,
            settingTitle = openExplanation.title,
            onDismiss = { explaining = null },
            // The badge's button is "the action that applies this value". For
            // `RestartEngine` that action is the engine restart itself, which the
            // host owns (设置 → 进程 → 重启引擎) — the generic action channel is for
            // `PiRowKind.Action` rows and would answer "not implemented" here.
            //
            // `AutoRestartEngine` deliberately has **no** action: the write already
            // restarted the engine, so a button here would either do it twice or —
            // worse — fall through to the generic channel, whose answer for a
            // non-Action row is 「当前不可用」. Null gives the dialog its 知道了.
            onRunAction = when {
                openExplanation.effective == EffectiveKind.RestartEngine -> onRestartEngine
                openExplanation.effective == EffectiveKind.AutoRestartEngine -> null
                run != null -> { { run(openExplanation) } }
                else -> null
            },
        )
    }

    val openConfirmation = confirming
    if (openConfirmation != null) {
        val run = onRunAction
        PiSettingsDialog(
            onDismissRequest = { confirming = null },
            title = openConfirmation.title,
            // A caller that passes no dispatcher gets the row's own text plus
            // one neutral sentence saying the entry does not work here. It must
            // not describe the host wiring: that is internal, and `PiRoot` — the
            // only production caller — always passes a dispatcher, so this
            // branch is a preview/test path.
            body = if (run == null) {
                openConfirmation.description + tr("\n\n这个入口当前不可用。", "\n\nThis action is currently unavailable.")
            } else {
                openConfirmation.description
            },
            confirmationLabel = when {
                run == null -> tr("知道了", "OK")
                openConfirmation.dangerous -> tr("确认执行", "Confirm")
                else -> tr("执行", "Run")
            },
            onConfirm = {
                run?.invoke(openConfirmation)
                confirming = null
            },
            dismissalLabel = if (run == null) null else tr("取消", "Cancel"),
            onDismissButton = { confirming = null },
        )
    }
}

/**
 * 一行行槽：把 [PiSettingRow] 需要的五个值从 store 与宿主参数里取齐。
 *
 * 分组页的每个分区都用它 —— 取值的口径只有这一份（尤其是「当前生效值」的 2px accent
 * 条判定，抄一遍就会分叉）。
 *
 * 只读行可以再带一块**证据**（[detailOverrides]）：proroot 探针逐阶段的原始判读。
 * 它写在行下面而不是行里 —— 行的值只有一行（`PiSettingRow` 用 `maxLines = 1` 画），
 * 而证据是多行；也不做成一个可点开的二级页，因为「为什么没用上 proroot」正是用户
 * 站在这一页时要回答的问题，多一次点击就是把答案藏起来。文案与截断都由宿主算好
 * （[runtimeDetailOverrides]），这里只负责排版，不读文件、不碰探针。
 */
@Composable
private fun SettingSlot(
    setting: PiSetting,
    store: PiSettingsStore,
    freshness: Int,
    valueOverrides: Map<String, String>,
    detailOverrides: Map<String, String>,
    highlighted: Boolean,
    onToggle: (PiSetting, Boolean) -> Unit,
    onOpen: (PiSetting) -> Unit,
    onExplain: (PiSetting) -> Unit,
) {
    val detail = detailOverrides[setting.key]
    val valueText = valueOverrides[setting.key] ?: remember(store, setting.key, freshness) {
        setting.display(setting.current(store))
    }
    val checked = remember(store, setting.key, freshness) {
        setting.boolIn(store, false)
    }
    Column {
        PiSettingRow(
            setting = setting,
            valueText = valueText,
            checked = checked,
            highlighted = highlighted,
            onToggle = { next -> onToggle(setting, next) },
            onOpen = { onOpen(setting) },
            onExplainEffect = { onExplain(setting) },
        )
        if (!detail.isNullOrBlank()) {
            // 副行字色（`onSurfaceVariant`）而不是正文色：这是元信息，不是第二个值。
            // 左内边距与行一致，让它读起来是这一行的下半部分；底部留同样的行内边距，
            // 一行与下一行之间才不会因为这块文本挤在一起。
            Text(
                detail,
                modifier = Modifier.padding(
                    start = PiSettingsMetrics.rowPaddingHorizontal,
                    end = PiSettingsMetrics.rowPaddingHorizontal,
                    bottom = PiSettingsMetrics.rowPaddingVertical,
                ),
                style = PiTheme.text.meta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 一屏里的一组行，是 LazyColumn 的一个 item（也就是一张卡）。
 *
 * 分组只决定**哪些行躺在一张卡里、以什么次序**；原来那个 `label` 字段（节标题）
 * 已经删掉 —— 统一后的设置面不再有节标题，也不再显示「N 项」。
 */
private class GroupSection(val title: String, val settings: List<PiSetting>)

private fun buildGroupSections(groupId: String): List<GroupSection> {
    val settings = PiSettingsCatalog.settingsIn(groupId)
    return PiSettingsCatalog.sectionsIn(groupId).mapNotNull { section ->
        val rows = settings.filter { setting -> setting.section == section }
        // 过滤后空掉的一段整段去掉：一张没有行的卡就是一块空白。
        if (rows.isEmpty()) null else GroupSection(section, rows)
    }
}

