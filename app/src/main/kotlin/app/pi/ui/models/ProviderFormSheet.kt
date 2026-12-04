package app.pi.ui.models

import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.host.HostAdvanced
import app.pi.i18n.tr
import app.pi.ui.chat.thinkingLabelOf
import app.pi.models.ProviderForm
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiPrimaryButton
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.LocalPiSheetDismiss
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiSheetChromeMetrics
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.settings.McpSegmentedTrack
import app.pi.ui.settings.PiSettingsChip
import app.pi.ui.settings.PiSettingsDialog
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.PiSettingsToggleRow
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.Role

/** 内置供应商参考信息与外层凭据状态（从已加载的 SDK 状态透传，避免表单误导）。 */
internal data class BuiltinProviderHint(
    val defaultBaseUrl: String?,
    val defaultApi: String?,
    val externalAuthConfigured: Boolean,
    val externalAuthSource: String?,
)

/**
 * 自定义供应商（`models.json`）表单：新增、编辑，以及覆盖内置供应商。
 * 字段严格对齐 Pi 1.7.0 SDK `ProviderConfigSchema` / `ModelDefinitionSchema`：
 * `name` `baseUrl` `api` `apiKey` `authHeader` `headers` `compat` `models[]`（含单模型 `api`/`baseUrl`/`compat`/`cost.imageOutput`），
 * 其余高级字段（`modelOverrides`、`oauth`、`samplingParams` 等）无损往返保留。
 */
@Composable
internal fun ProviderFormSheet(
    initial: ProviderForm,
    isNew: Boolean,
    customIds: Set<String>,
    knownIds: Set<String>,
    providerHints: Map<String, BuiltinProviderHint> = emptyMap(),
    host: () -> ModelsHost?,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var f by remember(initial) { mutableStateOf(initial) }
    var error by remember(initial) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var open by remember(initial) { mutableStateOf<Int?>(if (initial.models.size == 1) 0 else null) }
    var providerCompatOpen by remember(initial) { mutableStateOf(initial.compat.hasUiFields) }
    var probing by remember(initial) { mutableStateOf(false) }
    var probeError by remember(initial) { mutableStateOf<String?>(null) }
    var probeNotice by remember(initial) { mutableStateOf<String?>(null) }
    var probeResult by remember(initial) { mutableStateOf<HostAdvanced.ProbeModelsResult?>(null) }

    val idCheck = if (isNew) checkNewProviderId(f.id, customIds, knownIds) else IdCheck.Ok
    val overriding = if (isNew) idCheck == IdCheck.OverridesBuiltin else initial.id in knownIds
    val activeId = (if (isNew) f.id else initial.id).trim()
    val activeHint = providerHints[activeId]
    val palette = PiTheme.palette

    fun updateModel(i: Int, fn: (ProviderForm.ModelForm) -> ProviderForm.ModelForm) {
        f = f.copy(models = f.models.mapIndexed { j, x -> if (j == i) fn(x) else x })
    }

    PiSheet(onDismiss = onDismiss, fullHeight = true) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = PiSettingsMetrics.pageHorizontal + PiSpacing.small),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    when {
                        isNew && overriding -> tr("覆盖内置供应商", "Override Built-in Provider")
                        isNew -> tr("添加自定义供应商", "Add Custom Provider")
                        overriding -> tr("编辑内置覆盖：${initial.id}", "Edit Override: ${initial.id}")
                        else -> tr("编辑自定义供应商：${initial.id}", "Edit Provider: ${initial.id}")
                    },
                    style = PiType.title,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    tr("写入 ~/.pi/agent/models.json 并由 Pi SDK 实时校验", "Writes to ~/.pi/agent/models.json with live Pi SDK validation"),
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (f.modelOverridesCount > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(12.dp),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            borderColor = palette.accent,
                        ),
                ) {
                    Text(
                        tr(
                            "该配置包含 ${f.modelOverridesCount} 条内置模型覆盖（modelOverrides），保存时会完整保留；如需细改可通过「导入 / 编辑 models.json」编辑。",
                            "Includes ${f.modelOverridesCount} modelOverrides entries preserved lossless on save; edit them in \"Import / Edit models.json\" if needed.",
                        ),
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            // ---- 1. 基本信息与协议 ----
            ModelsSectionLabel(tr("基本信息与端点", "Endpoint & Protocol"))
            ModelsCard {
                Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (isNew) {
                        LabeledField(
                            label = tr("供应商 ID", "Provider ID"),
                            value = f.id,
                            placeholder = tr("例如 my-proxy；与内置同名即覆盖它", "e.g. my-proxy; matches a built-in ID to override it"),
                        ) { f = f.copy(id = it) }
                        when (idCheck) {
                            IdCheck.AlreadyCustom -> Text(
                                tr(
                                    "models.json 里已经有「${f.id.trim()}」了，请直接编辑它。",
                                    "models.json already defines \"${f.id.trim()}\". Please edit it directly.",
                                ),
                                style = PiTheme.text.meta,
                                color = palette.error,
                            )
                            IdCheck.OverridesBuiltin -> Unit
                            else -> Unit
                        }
                    }
                    if (overriding) {
                        Box(
                            modifier = Modifier.piSurface(
                                depth = PiDepth.Flat,
                                shape = RoundedCornerShape(10.dp),
                                containerColor = palette.accent.copy(alpha = 0.08f),
                                borderColor = palette.accent,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    tr(
                                        "「$activeId」是内置供应商：保存后只覆盖你填写的 Base URL、请求头或兼容参数，内置模型照常可用。",
                                        "\"$activeId\" is a built-in provider: saving overrides Base URL, headers, or compat while keeping built-in models.",
                                    ),
                                    style = PiTheme.text.meta,
                                    color = palette.accent,
                                )
                                val defaultRef = buildList {
                                    activeHint?.defaultBaseUrl?.let { add(tr("默认地址：$it", "Default URL: $it")) }
                                    activeHint?.defaultApi?.let { add(tr("默认协议：$it", "Default API: $it")) }
                                }.joinToString(" · ")
                                if (defaultRef.isNotEmpty()) {
                                    Text(
                                        defaultRef,
                                        style = PiTheme.text.monoSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    tr(
                                        "提示：下方「接口协议 (api)」仅作为自定义模型的默认协议，不会改变内置模型；要改单个内置模型的协议，请在底部「添加模型」填入同名 ID 并指定协议。",
                                        "Note: top-level API only sets the default for custom models below and never changes built-in models; to switch a built-in model's API, add a model entry below with the same ID.",
                                    ),
                                    style = PiTheme.text.meta,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    LabeledField(
                        label = tr("显示名（可选）", "Display Name (optional)"),
                        value = f.name,
                        placeholder = tr("列表里展示的名称，留空则使用 ID", "Name shown in list; defaults to ID"),
                    ) { f = f.copy(name = it) }
                    LabeledField(
                        label = if (overriding) tr("Base URL（留空沿用内置默认）", "Base URL (blank = built-in default)") else "Base URL",
                        value = f.baseUrl,
                        placeholder = activeHint?.defaultBaseUrl ?: "https://api.example.com/v1",
                    ) { f = f.copy(baseUrl = it) }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (overriding) {
                                tr("自定义模型默认协议（api · 不影响内置模型）", "Default API for Custom Models (does not affect built-in)")
                            } else {
                                tr("接口协议（api）", "API Protocol")
                            },
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (c in COMMON_APIS) {
                                PiSettingsChip(
                                    text = c.label,
                                    active = f.api == c.api,
                                    onClick = {
                                        // 再次点击当前已选协议可取消选择，恢复留空。
                                        f = f.copy(api = if (f.api == c.api) "" else c.api)
                                    },
                                )
                            }
                        }
                    }
                    LabeledField(
                        label = tr("协议标识（可自填或留空）", "Protocol Identifier (custom or blank)"),
                        value = f.api,
                        placeholder = activeHint?.defaultApi ?: "openai-completions",
                    ) { f = f.copy(api = it) }
                }
            }

            // ---- 2. 凭据与请求头 ----
            ModelsSectionLabel(tr("凭据与请求头", "Credentials & Headers"))
            ModelsCard {
                Column {
                    Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (activeHint?.externalAuthConfigured == true) {
                            Box(
                                modifier = Modifier.piSurface(
                                    depth = PiDepth.Flat,
                                    shape = RoundedCornerShape(10.dp),
                                    containerColor = palette.success.copy(alpha = 0.09f),
                                    borderColor = palette.success,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        tint = palette.success,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        tr(
                                            "外层凭据已保存（优先级高于此处）· 下方 API Key 留空即可自动沿用，无需重复粘贴。",
                                            "Credentials are already saved (takes priority over models.json) — leave API Key blank below.",
                                        ),
                                        style = PiTheme.text.meta,
                                        color = palette.success,
                                    )
                                }
                            }
                        }
                        LabeledField(
                            label = if (activeHint?.externalAuthConfigured == true) {
                                tr("API Key（可选 · 留空沿用外层凭据）", "API Key (optional · blank uses saved key)")
                            } else {
                                tr("API Key（可选）", "API Key (optional)")
                            },
                            value = f.apiKey,
                            placeholder = tr("直接粘贴密钥、环境变量名，或 !命令", "Paste key, env var name, or !command"),
                            secret = true,
                            labelTrailing = {
                                Row(
                                    modifier = Modifier
                                        .piSurface(
                                            depth = PiDepth.Flat,
                                            shape = RoundedCornerShape(7.dp),
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            borderColor = MaterialTheme.colorScheme.outlineVariant,
                                        )
                                        .piClickable(
                                            pressedScale = PiMotion.pressScale,
                                            haptic = PiHaptic.Tick,
                                            onClick = {
                                                val cm = context.getSystemService(ClipboardManager::class.java)
                                                val pasted = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                                    ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                                if (pasted.isNotEmpty()) {
                                                    f = f.copy(apiKey = pasted)
                                                }
                                            },
                                        )
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.ContentPaste,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        tr("粘贴", "Paste"),
                                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            },
                        ) { f = f.copy(apiKey = it) }
                        LabeledField(
                            label = tr("额外请求头（每行 名称: 值）", "Extra Headers (Name: Value per line)"),
                            value = f.headersText,
                            placeholder = "X-Org: my-org",
                            singleLine = false,
                        ) { f = f.copy(headersText = it) }
                    }
                    ModelsDivider()
                    PiSettingsToggleRow(
                        title = tr("用 Authorization Bearer 头发密钥", "Send Key via Authorization Bearer"),
                        supporting = tr(
                            "对应 authHeader；开启需已配置 API Key（含外层凭据），无密钥本地服务请保持关闭",
                            "Maps to authHeader; requires a resolved API key (keep off for keyless local servers)",
                        ),
                        checked = f.authHeader,
                        onCheckedChange = { f = f.copy(authHeader = it) },
                    )
                }
            }

            // ---- 3. OpenAI 兼容参数（compat，可选折叠） ----
            ModelsCard(accent = providerCompatOpen) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Click,
                                onClick = { providerCompatOpen = !providerCompatOpen },
                            )
                            .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    tr("兼容参数（compat）", "Compatibility (compat)"),
                                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (f.compat.hasUiFields || f.compat.extra.isNotEmpty()) {
                                    TagPill(tr("已配置", "Configured"), tone = palette.accent)
                                }
                            }
                            Text(
                                tr("思考参数格式 · 最大输出字段 · developer 角色 · 推理力度（留空由 SDK 自动探测）", "Thinking format · max_tokens field · developer role · reasoning effort (blank = auto-detect)"),
                                style = PiTheme.text.meta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = if (providerCompatOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null,
                            tint = if (providerCompatOpen) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    if (providerCompatOpen) {
                        ModelsDivider()
                        CompatEditorFields(
                            compat = f.compat,
                            onChange = { f = f.copy(compat = it) },
                            modifier = Modifier.padding(ModelsCardPadding),
                        )
                    }
                }
            }

            // ---- 4. 自定义模型 ----
            ModelsSectionLabel(
                if (overriding && f.models.isEmpty()) tr("模型（可选：沿用内置目录）", "Models (optional: inherits built-in)")
                else tr("模型（${f.models.size}）", "Models (${f.models.size})"),
                trailing = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .piSurface(
                                    depth = PiDepth.Flat,
                                    shape = RoundedCornerShape(8.dp),
                                    containerColor = palette.accent.copy(alpha = 0.12f),
                                    borderColor = palette.accent,
                                )
                                .piClickable(
                                    enabled = !probing && !saving,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Tick,
                                    onClick = {
                                        if (probing || saving) return@piClickable
                                        probeError = null
                                        probeNotice = null
                                        val effectiveBaseUrl = f.baseUrl.trim().ifBlank { activeHint?.defaultBaseUrl.orEmpty().trim() }
                                        if (effectiveBaseUrl.isEmpty()) {
                                            probeError = tr(
                                                "请先在上方填写 Base URL，再点「拉取模型」。",
                                                "Enter a Base URL above before fetching models.",
                                            )
                                            return@piClickable
                                        }
                                        val parsedHeaders = ProviderForm.parseHeaders(f.headersText)
                                        if (parsedHeaders == null) {
                                            probeError = tr(
                                                "自定义请求头格式有误（需每行「名称: 值」），请修正后再拉取。",
                                                "Invalid custom headers (use one 'Name: Value' per line). Fix before fetching.",
                                            )
                                            return@piClickable
                                        }
                                        val h = host()
                                        if (h == null) {
                                            probeError = tr("引擎没在运行。", "Engine is not running.")
                                            return@piClickable
                                        }
                                        val effectiveApi = f.api.trim().ifBlank { activeHint?.defaultApi.orEmpty().trim() }
                                        probing = true
                                        scope.launch {
                                            runCatching {
                                                h.advanced.probeProviderModels(
                                                    baseUrl = effectiveBaseUrl,
                                                    api = effectiveApi.ifBlank { null },
                                                    apiKey = f.apiKey.trim().ifBlank { null },
                                                    authHeader = f.authHeader,
                                                    headers = parsedHeaders,
                                                    providerId = activeId.ifBlank { null },
                                                )
                                            }.onSuccess { result ->
                                                probing = false
                                                if (result.models.isEmpty()) {
                                                    probeNotice = tr(
                                                        "接口未返回可用模型（${result.endpoint}），可点「添加模型」手动填写。",
                                                        "Endpoint returned 0 models (${result.endpoint}). You can still add models manually.",
                                                    )
                                                } else {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    probeResult = result
                                                }
                                            }.onFailure { err ->
                                                probing = false
                                                probeError = err.message?.takeIf { it.isNotBlank() }
                                                    ?: tr("拉取模型失败，可改用「添加模型」手动填写。", "Failed to fetch models. You can still add models manually.")
                                            }
                                        }
                                    },
                                )
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (probing) {
                                PiSpinner(size = 12.dp, color = palette.accent)
                            } else {
                                Icon(
                                    Icons.Filled.Refresh,
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Text(
                                if (probing) tr("拉取中…", "Fetching…") else tr("拉取模型", "Fetch"),
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                color = palette.accent,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .piSurface(
                                    depth = PiDepth.Flat,
                                    shape = RoundedCornerShape(8.dp),
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                                )
                                .piClickable(
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Tick,
                                    onClick = {
                                        probeNotice = null
                                        f = f.copy(models = f.models + ProviderForm.ModelForm())
                                        open = f.models.lastIndex
                                    },
                                )
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                Icons.Filled.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                tr("添加模型", "Add Model"),
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                },
            )
            probeError?.let { msg ->
                ModelsCard(onClick = { probeError = null }) {
                    Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(msg, style = PiTheme.text.meta, color = palette.error)
                        Text(
                            tr("轻点关闭 · 仍可随时点「添加模型」手动填写", "Tap to dismiss · You can still add models manually"),
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            probeNotice?.let { msg ->
                ModelsCard(onClick = { probeNotice = null }) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(ModelsCardPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = palette.success,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            msg,
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (f.models.isEmpty() && !overriding) {
                ModelsCard {
                    Text(
                        tr(
                            "尚未添加模型。填写 Base URL 与 API Key 后可点右上角「拉取模型」自动发现，或点「添加模型」手动录入。",
                            "No models yet. Fill Base URL & API Key then tap \"Fetch\" to discover models, or tap \"Add Model\" to enter manually.",
                        ),
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(ModelsCardPadding),
                    )
                }
            }
            f.models.forEachIndexed { i, m ->
                val expanded = open == i
                val hasModelAdvanced = m.api.isNotBlank() ||
                    m.baseUrl.isNotBlank() ||
                    m.costInput.isNotBlank() ||
                    m.costOutput.isNotBlank() ||
                    m.costCacheRead.isNotBlank() ||
                    m.costCacheWrite.isNotBlank() ||
                    m.costImageOutput.isNotBlank() ||
                    m.compat.hasUiFields ||
                    m.compat.extra.isNotEmpty()
                var modelAdvancedOpen by remember(i) { mutableStateOf(hasModelAdvanced) }
                ModelsCard(accent = expanded) {
                    Column {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Click,
                                    onClick = { open = if (expanded) null else i },
                                )
                                .padding(horizontal = ModelsCardPadding, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    m.name.ifBlank { m.id }.ifBlank { tr("新模型 #${i + 1}", "New Model #${i + 1}") },
                                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (m.id.isNotBlank() && m.name.isNotBlank() && m.name != m.id) {
                                    Text(m.id, style = PiTheme.text.monoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                            if (!expanded && m.reasoning) {
                                val eff = ProviderForm.effectiveThinkingLevels(m.thinkingLevelMap)
                                val hasXhigh = "xhigh" in eff
                                val hasMax = "max" in eff
                                when {
                                    hasXhigh && hasMax -> TagPill("xhigh/max", tone = palette.accent)
                                    hasMax -> TagPill("max", tone = palette.accent)
                                    hasXhigh -> TagPill("xhigh", tone = palette.accent)
                                    m.hasCustomThinkingLevels -> TagPill(tr("${eff.size} 档", "${eff.size} lvls"), tone = palette.accent)
                                }
                            }
                            if (hasModelAdvanced && !expanded) {
                                TagPill(tr("已调优", "Tuned"), tone = palette.accent)
                            }
                            Icon(
                                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        if (expanded) {
                            ModelsDivider()
                            Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                LabeledField(tr("模型 ID", "Model ID"), m.id, "gpt-4o") { v -> updateModel(i) { it.copy(id = v) } }
                                LabeledField(tr("显示名（可选）", "Display Name (optional)"), m.name, "") { v -> updateModel(i) { it.copy(name = v) } }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LabeledField(tr("上下文窗口", "Context Window"), m.contextWindow, "128000", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(contextWindow = v) } }
                                    LabeledField(tr("最大输出", "Max Output"), m.maxTokens, "8192", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(maxTokens = v) } }
                                }
                            }
                            ModelsDivider()
                            PiSettingsToggleRow(tr("支持深度思考（推理模型）", "Reasoning Model"), null, m.reasoning, { v -> updateModel(i) { it.copy(reasoning = v) } })
                            if (m.reasoning) {
                                ModelsDivider()
                                val hasRawExtraThinking = m.extra.containsKey("thinkingLevelMap")
                                val effectiveLevels = ProviderForm.effectiveThinkingLevels(m.thinkingLevelMap)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = ModelsCardPadding, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            tr("思考档位（thinkingLevelMap）", "Thinking Levels (thinkingLevelMap)"),
                                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
                                        )
                                        if (!hasRawExtraThinking && m.hasCustomThinkingLevels) {
                                            Text(
                                                tr("恢复默认", "Reset"),
                                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                                color = palette.accent,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .piClickable(
                                                        pressedScale = PiMotion.pressScale,
                                                        haptic = PiHaptic.Tick,
                                                        onClick = { updateModel(i) { it.copy(thinkingLevelMap = emptyMap()) } },
                                                    )
                                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    if (hasRawExtraThinking) {
                                        Text(
                                            tr(
                                                "该模型在 models.json 中含非标准 thinkingLevelMap，保存时将原样保留。",
                                                "This model has a custom thinkingLevelMap in models.json that will be preserved as-is.",
                                            ),
                                            style = PiTheme.text.meta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else {
                                        Row(
                                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            ProviderForm.MODEL_THINKING_LEVELS.forEach { lvl ->
                                                PiSettingsChip(
                                                    text = thinkingLabelOf(lvl),
                                                    active = lvl in effectiveLevels,
                                                    onClick = {
                                                        updateModel(i) {
                                                            it.copy(
                                                                thinkingLevelMap = ProviderForm.toggleThinkingLevel(it.thinkingLevelMap, lvl),
                                                            )
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                        val wireOverrides = m.thinkingLevelMap.entries
                                            .filter { (k, v) -> v != null && v != k }
                                            .map { (k, v) -> "$k→$v" }
                                        Text(
                                            if (wireOverrides.isNotEmpty()) {
                                                tr(
                                                    "默认开启 off–high，点选 xhigh / max 可解锁扩展档位 · 映射：${wireOverrides.joinToString(", ")}",
                                                    "off–high enabled by default; tap xhigh / max for extended tiers · Wire: ${wireOverrides.joinToString(", ")}",
                                                )
                                            } else {
                                                tr(
                                                    "默认开启 off–high，点选 xhigh / max 可解锁扩展档位",
                                                    "off–high enabled by default; tap xhigh / max to unlock extended tiers",
                                                )
                                            },
                                            style = PiTheme.text.meta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            ModelsDivider()
                            PiSettingsToggleRow(tr("支持视觉图片输入", "Accepts Images"), null, m.acceptsImages, { v -> updateModel(i) { it.copy(acceptsImages = v) } })
                            ModelsDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .piClickable(
                                        pressedScale = PiMotion.pressScaleSubtle,
                                        haptic = PiHaptic.Click,
                                        onClick = { modelAdvancedOpen = !modelAdvancedOpen },
                                    )
                                    .padding(horizontal = ModelsCardPadding, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    tr("进阶参数（覆盖 · 价格 · compat）", "Advanced (Overrides · Pricing · compat)"),
                                    style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                if (hasModelAdvanced) {
                                    TagPill(tr("已配置", "Configured"), tone = palette.accent)
                                }
                                Icon(
                                    imageVector = if (modelAdvancedOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                    contentDescription = null,
                                    tint = if (modelAdvancedOpen) palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            if (modelAdvancedOpen) {
                                ModelsDivider()
                                Column(Modifier.padding(ModelsCardPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LabeledField(
                                            tr("协议覆盖", "API Override"),
                                            m.api,
                                            f.api.ifBlank { "openai-completions" },
                                            Modifier.weight(1f),
                                        ) { v -> updateModel(i) { it.copy(api = v) } }
                                        LabeledField(
                                            tr("地址覆盖", "URL Override"),
                                            m.baseUrl,
                                            tr("沿用供应商", "Inherits"),
                                            Modifier.weight(1f),
                                        ) { v -> updateModel(i) { it.copy(baseUrl = v) } }
                                    }
                                    Text(
                                        tr("价格（美元 / 百万 token，均可选）", "Pricing (USD / 1M tokens, optional)"),
                                        style = PiTheme.text.meta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LabeledField(tr("输入", "Input"), m.costInput, "3", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(costInput = v) } }
                                        LabeledField(tr("输出", "Output"), m.costOutput, "15", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(costOutput = v) } }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        LabeledField(tr("缓存读", "Cache Read"), m.costCacheRead, "0.3", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(costCacheRead = v) } }
                                        LabeledField(tr("缓存写", "Cache Write"), m.costCacheWrite, "3.75", Modifier.weight(1f)) { v -> updateModel(i) { it.copy(costCacheWrite = v) } }
                                    }
                                    LabeledField(
                                        tr("图片输出（可选 · imageOutput）", "Image Output (optional · imageOutput)"),
                                        m.costImageOutput,
                                        tr("留空沿用输出价", "Defaults to output rate"),
                                    ) { v -> updateModel(i) { it.copy(costImageOutput = v) } }
                                }
                                ModelsDivider()
                                CompatEditorFields(
                                    compat = m.compat,
                                    onChange = { next -> updateModel(i) { it.copy(compat = next) } },
                                    modifier = Modifier.padding(ModelsCardPadding),
                                )
                            }
                            ModelsDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(ModelsCardPadding),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                PiSecondaryButton(
                                    label = tr("删除该模型", "Remove Model"),
                                    tone = palette.error,
                                    compact = true,
                                    onClick = {
                                        f = f.copy(models = f.models.filterIndexed { j, _ -> j != i })
                                        open = null
                                    },
                                )
                            }
                        }
                    }
                }
            }

            error?.let {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(12.dp),
                            containerColor = palette.error.copy(alpha = 0.08f),
                            borderColor = palette.error,
                        ),
                ) {
                    Text(
                        it,
                        style = PiTheme.text.meta,
                        color = palette.error,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        // ---- 吸底操作栏（统一 PiSecondaryButton / PiPrimaryButton） ----
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = RectangleShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isNew) {
                    PiSecondaryButton(
                        label = if (overriding) tr("移除覆盖", "Remove") else tr("删除", "Delete"),
                        tone = palette.error,
                        enabled = !saving,
                        onClick = { confirmDelete = true },
                    )
                }
                PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                PiPrimaryButton(
                    label = if (saving) tr("保存中…", "Saving…") else tr("保存配置", "Save"),
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val id = (if (isNew) f.id else initial.id).trim()
                        when {
                            id.isEmpty() -> {
                                error = tr("供应商 ID 不能为空。", "Provider ID cannot be empty.")
                                return@PiPrimaryButton
                            }
                            isNew && idCheck == IdCheck.AlreadyCustom -> {
                                error = tr("models.json 里已经有「$id」了，请直接编辑它。", "models.json already defines \"$id\". Please edit it directly.")
                                return@PiPrimaryButton
                            }
                        }
                        val h = host() ?: run {
                            error = tr("引擎没在运行。", "Engine is not running.")
                            return@PiPrimaryButton
                        }
                        when (val r = f.toJson()) {
                            is ProviderForm.Result.Invalid -> error = r.message
                            is ProviderForm.Result.Ok -> {
                                if (!ProviderForm.hasEffectiveOverride(r.json)) {
                                    error = ProviderForm.formatSdkProviderError(
                                        raw = "must specify \"baseUrl\", \"headers\", \"compat\", \"modelOverrides\", or \"models\"",
                                        providerId = id,
                                        overriding = overriding,
                                        hasExistingOverride = !isNew && overriding,
                                    )
                                    return@PiPrimaryButton
                                }
                                saving = true
                                error = null
                                scope.launch {
                                    runCatching { h.advanced.setProvider(id, r.json) }
                                        .onSuccess { onDone() }
                                        .onFailure {
                                            error = ProviderForm.formatSdkProviderError(
                                                raw = it.message,
                                                providerId = id,
                                                overriding = overriding,
                                                hasExistingOverride = !isNew && overriding,
                                            )
                                            saving = false
                                        }
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    probeResult?.let { result ->
        val existingIds = remember(f.models) {
            f.models.mapNotNull { it.id.trim().takeIf(String::isNotEmpty) }.toSet()
        }
        ProbeModelsPickerSheet(
            result = result,
            existingIds = existingIds,
            onDismiss = { probeResult = null },
            onConfirm = { picked ->
                val incoming = picked.map {
                    ProviderForm.fromProbedModel(
                        id = it.id,
                        name = it.name,
                        contextWindow = it.contextWindow,
                        maxTokens = it.maxTokens,
                        reasoning = it.reasoning,
                        acceptsImages = it.acceptsImages,
                        thinkingLevelMap = it.thinkingLevelMap,
                    )
                }
                val beforeIds = f.models.mapNotNull { it.id.trim().takeIf(String::isNotEmpty) }.toSet()
                val merged = ProviderForm.mergeProbedModels(f.models, incoming)
                val addedModels = merged.filter { it.id.trim().isNotEmpty() && it.id.trim() !in beforeIds }
                val addedIds = addedModels.map { it.id.trim() }.toSet()
                val addedCount = addedModels.size
                val extendedCount = addedModels.count { m ->
                    val eff = ProviderForm.effectiveThinkingLevels(m.thinkingLevelMap)
                    m.reasoning && ("xhigh" in eff || "max" in eff)
                }
                val adjustedCount = picked.count {
                    it.id.trim() in addedIds &&
                        (!it.thinkingDegraded.isNullOrEmpty() || !it.thinkingUnmapped.isNullOrEmpty())
                }
                f = f.copy(models = merged)
                if (addedCount == 1) {
                    open = merged.lastIndex
                }
                probeResult = null
                if (addedCount > 0) {
                    probeError = null
                    val extPart = if (extendedCount > 0) {
                        tr("（其中 $extendedCount 个已自动保留 xhigh/max 思考档位）", " ($extendedCount with xhigh/max thinking levels)")
                    } else {
                        ""
                    }
                    val adjPart = if (adjustedCount > 0) {
                        tr("；$adjustedCount 个模型的非标准上游档位已按降级/默认 5 档处理", "; $adjustedCount model(s) had non-standard upstream levels mapped/defaulted")
                    } else {
                        ""
                    }
                    probeNotice = tr(
                        "已导入 $addedCount 个模型$extPart$adjPart，可点开任意模型微调参数，最后点「保存配置」生效。",
                        "Imported $addedCount model(s)$extPart$adjPart. Tap any model to fine-tune settings, then tap Save.",
                    )
                }
            },
        )
    }

    if (confirmDelete && !isNew) {
        PiSettingsDialog(
            onDismissRequest = { confirmDelete = false },
            title = if (overriding) tr("移除「${initial.id}」的自定义覆盖？", "Remove override for \"${initial.id}\"?")
            else tr("删除自定义供应商「${initial.id}」？", "Delete provider \"${initial.id}\"?"),
            body = if (overriding) {
                tr("移除后将恢复使用该内置供应商的默认地址与模型目录。", "Restores the built-in provider's default endpoint and model catalog.")
            } else {
                tr("将从 models.json 中删除此供应商及其自定义模型。", "Removes this custom provider and its models from models.json.")
            },
            confirmationLabel = if (overriding) tr("移除覆盖", "Remove Override") else tr("删除", "Delete"),
            confirmationTone = palette.error,
            onConfirm = {
                confirmDelete = false
                val h = host() ?: return@PiSettingsDialog
                saving = true
                scope.launch {
                    runCatching { h.advanced.removeProvider(initial.id) }
                        .onSuccess { onDone() }
                        .onFailure { error = it.message; saving = false }
                }
            },
            dismissalLabel = tr("取消", "Cancel"),
            onDismissButton = { confirmDelete = false },
        )
    }
}

/** 供应商与单模型共用的 `compat` 参数编辑块（对齐 `@earendil-works/pi-ai/providers/compat-schema`）。 */
@Composable
private fun CompatEditorFields(
    compat: ProviderForm.CompatForm,
    onChange: (ProviderForm.CompatForm) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("思考参数格式（thinkingFormat）", "Thinking Format (thinkingFormat)"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                COMMON_THINKING_FORMATS.forEach { (value, label) ->
                    PiSettingsChip(
                        text = label,
                        active = compat.thinkingFormat == value,
                        onClick = { onChange(compat.copy(thinkingFormat = value)) },
                    )
                }
            }
            LabeledField(
                label = tr("自定义格式名（留空 = 自动探测）", "Custom Format (blank = auto-detect)"),
                value = compat.thinkingFormat,
                placeholder = "openai / deepseek / qwen / zai / together / chat-template",
            ) { onChange(compat.copy(thinkingFormat = it)) }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                tr("最大输出字段（maxTokensField）", "Max Tokens Field (maxTokensField)"),
                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
            )
            val options = MAX_TOKENS_FIELD_OPTIONS
            val selectedIndex = options.indexOfFirst { it.first == compat.maxTokensField }.coerceAtLeast(0)
            McpSegmentedTrack(
                options = listOf(tr("自动", "Auto"), "max_completion", "max_tokens"),
                selectedIndex = selectedIndex,
                onSelect = { idx -> onChange(compat.copy(maxTokensField = options[idx].first)) },
            )
        }

        CompatTriStateRow(
            label = tr("支持 developer 角色（supportsDeveloperRole）", "Developer Role (supportsDeveloperRole)"),
            value = compat.supportsDeveloperRole,
            onChange = { onChange(compat.copy(supportsDeveloperRole = it)) },
        )
        CompatTriStateRow(
            label = tr("支持 reasoning_effort（supportsReasoningEffort）", "Reasoning Effort (supportsReasoningEffort)"),
            value = compat.supportsReasoningEffort,
            onChange = { onChange(compat.copy(supportsReasoningEffort = it)) },
        )
        CompatTriStateRow(
            label = tr("支持 store 字段（supportsStore）", "Store Field (supportsStore)"),
            value = compat.supportsStore,
            onChange = { onChange(compat.copy(supportsStore = it)) },
        )

        Text(
            if (compat.extra.isNotEmpty()) {
                tr(
                    "其余 ${compat.extra.size} 项高级 compat 字段（如 ${compat.extra.keys.take(3).joinToString(", ")}）将在保存时原样保留。",
                    "${compat.extra.size} additional compat field(s) (${compat.extra.keys.take(3).joinToString(", ")}) will be preserved on save.",
                )
            } else {
                tr(
                    "更多高级兼容字段可通过外部「导入 / 编辑 models.json」配置，此处保存时无损保留。",
                    "More advanced compat fields can be edited via \"Import / Edit models.json\" and are preserved lossless here.",
                )
            },
            style = PiTheme.text.meta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CompatTriStateRow(
    label: String,
    value: Boolean?,
    onChange: (Boolean?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f),
        )
        val selectedIndex = when (value) {
            null -> 0
            true -> 1
            false -> 2
        }
        McpSegmentedTrack(
            options = listOf(tr("自动", "Auto"), tr("开启", "On"), tr("关闭", "Off")),
            selectedIndex = selectedIndex,
            onSelect = { idx ->
                onChange(
                    when (idx) {
                        1 -> true
                        2 -> false
                        else -> null
                    },
                )
            },
        )
    }
}

/** 从上游 `/models` 接口拉取后的移动端多选导入面板（保留已有手调模型，支持搜索、筛选未添加、批量勾选）。 */
@Composable
private fun ProbeModelsPickerSheet(
    result: HostAdvanced.ProbeModelsResult,
    existingIds: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<HostAdvanced.ProbedModel>) -> Unit,
) {
    val palette = PiTheme.palette
    var query by remember(result) { mutableStateOf("") }
    var onlyNew by remember(result) { mutableStateOf(false) }
    var selectedIds by remember(result) { mutableStateOf<Set<String>>(emptySet()) }

    val availableCount = remember(result, existingIds) {
        result.models.count { it.id !in existingIds }
    }
    val hasExistingOverlap = availableCount < result.models.size

    val filtered = remember(result, query, onlyNew, existingIds) {
        val q = query.trim().lowercase()
        result.models.filter { m ->
            if (onlyNew && m.id in existingIds) return@filter false
            if (q.isEmpty()) return@filter true
            m.id.lowercase().contains(q) || (m.name?.lowercase()?.contains(q) == true)
        }
    }
    val selectableFilteredIds = remember(filtered, existingIds) {
        filtered.mapNotNull { m -> m.id.takeIf { it !in existingIds } }
    }
    val allFilteredSelected = selectableFilteredIds.isNotEmpty() && selectableFilteredIds.all { it in selectedIds }

    val endpointDisplay = remember(result.endpoint) {
        result.endpoint.removePrefix("https://").removePrefix("http://")
    }

    PiSheet(
        onDismiss = onDismiss,
        fullHeight = result.models.size > 6,
        resetKey = result.endpoint,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        tr("选择要导入的模型", "Select Models to Import"),
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (availableCount == 0) {
                            tr(
                                "共 ${result.models.size} 个模型（均已在列表中） · $endpointDisplay",
                                "${result.models.size} models (all already added) · $endpointDisplay",
                            )
                        } else {
                            tr(
                                "发现 ${result.models.size} 个模型 · $endpointDisplay",
                                "Found ${result.models.size} models · $endpointDisplay",
                            )
                        },
                        style = PiTheme.text.meta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val sheetDismiss = LocalPiSheetDismiss.current
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = CircleShape,
                            containerColor = PiSheetChromeMetrics.sheetControlBg,
                        )
                        .piClickable(
                            onClickLabel = tr("关闭", "Close"),
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { (sheetDismiss ?: onDismiss)() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = tr("关闭", "Close"),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (result.models.size >= 5) {
                ModelsSearchBar(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("搜索模型 ID 或名称", "Filter by model ID or name"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasExistingOverlap) {
                        PiSettingsChip(
                            text = tr("全部 (${result.models.size})", "All (${result.models.size})"),
                            active = !onlyNew,
                            onClick = { onlyNew = false },
                        )
                        PiSettingsChip(
                            text = tr("未添加 ($availableCount)", "New ($availableCount)"),
                            active = onlyNew,
                            onClick = { onlyNew = true },
                        )
                    } else {
                        Text(
                            if (query.isBlank()) {
                                tr("已选 ${selectedIds.size} / ${result.models.size}", "Selected ${selectedIds.size} / ${result.models.size}")
                            } else {
                                tr("匹配 ${filtered.size} 个 · 已选 ${selectedIds.size}", "${filtered.size} matched · ${selectedIds.size} selected")
                            },
                            style = PiTheme.text.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (selectableFilteredIds.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .piSurface(
                                depth = PiDepth.Flat,
                                shape = RoundedCornerShape(8.dp),
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                            )
                            .piClickable(
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                                onClick = {
                                    selectedIds = if (allFilteredSelected) {
                                        selectedIds - selectableFilteredIds.toSet()
                                    } else {
                                        selectedIds + selectableFilteredIds
                                    }
                                },
                            )
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (allFilteredSelected) tr("取消全选", "Clear") else tr("全选当前", "Select All"),
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                            color = palette.accent,
                        )
                    }
                }
            }
        }

        val listModifier = Modifier
            .weight(1f, fill = result.models.size > 6)
            .fillMaxWidth()

        if (filtered.isEmpty()) {
            Box(
                modifier = listModifier.padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    tr("没有匹配的模型", "No matching models"),
                    style = PiTheme.text.prose,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = listModifier,
                contentPadding = PaddingValues(
                    start = PiSettingsMetrics.pageHorizontal,
                    end = PiSettingsMetrics.pageHorizontal,
                    top = 6.dp,
                    bottom = 12.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(filtered, key = { _, m -> m.id }, contentType = { _, _ -> "preset_model_row" }) { _, model ->
                    val alreadyAdded = model.id in existingIds
                    val checked = model.id in selectedIds
                    ProbeModelRow(
                        model = model,
                        checked = checked,
                        alreadyAdded = alreadyAdded,
                        onToggle = {
                            if (alreadyAdded) return@ProbeModelRow
                            selectedIds = if (checked) selectedIds - model.id else selectedIds + model.id
                        },
                    )
                }
            }
        }

        Box(
            modifier = Modifier.piSurface(
                depth = PiDepth.Flat,
                shape = RectangleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PiSecondaryButton(
                    label = tr("取消", "Cancel"),
                    onClick = onDismiss,
                )
                PiPrimaryButton(
                    label = if (selectedIds.isEmpty()) {
                        tr("请选择模型", "Select Models")
                    } else {
                        tr("导入 ${selectedIds.size} 个模型", "Import ${selectedIds.size} Model(s)")
                    },
                    enabled = selectedIds.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val picked = result.models.filter { it.id in selectedIds && it.id !in existingIds }
                        onConfirm(picked)
                    },
                )
            }
        }
    }
}

@Composable
private fun ProbeModelRow(
    model: HostAdvanced.ProbedModel,
    checked: Boolean,
    alreadyAdded: Boolean,
    onToggle: () -> Unit,
) {
    val palette = PiTheme.palette
    val borderColor = when {
        checked -> palette.accent.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }
    val containerColor = when {
        checked -> palette.accent.copy(alpha = 0.08f)
        alreadyAdded -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Box(
        modifier = Modifier
            .piSurface(
                depth = if (checked) PiDepth.Raised else PiDepth.Card,
                shape = RoundedCornerShape(12.dp),
                containerColor = containerColor,
                borderColor = borderColor,
            )
            .piClickable(
                enabled = !alreadyAdded,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onToggle,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = RoundedCornerShape(6.dp),
                        containerColor = when {
                            alreadyAdded -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                            checked -> palette.accent
                            else -> MaterialTheme.colorScheme.surface
                        },
                        borderWidth = 0.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (checked || alreadyAdded) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (alreadyAdded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .piSurface(
                                depth = PiDepth.Flat,
                                shape = RoundedCornerShape(6.dp),
                                containerColor = MaterialTheme.colorScheme.surface,
                                borderColor = MaterialTheme.colorScheme.outlineVariant,
                                borderWidth = 1.dp,
                            ),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    model.name?.takeIf { it.isNotBlank() } ?: model.id,
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                    color = if (alreadyAdded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!model.name.isNullOrBlank() && model.name != model.id) {
                    Text(
                        model.id,
                        style = PiTheme.text.monoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val extendedLevels = model.thinkingLevels.orEmpty().filter { it == "xhigh" || it == "max" }
                val tags = buildList {
                    model.contextWindow?.takeIf { it > 0 }?.let { add(formatCompactTokens(it) to false) }
                    model.maxTokens?.takeIf { it > 0 }?.let { add(tr("输出 ${formatCompactTokens(it)}", "Max ${formatCompactTokens(it)}") to false) }
                    if (model.reasoning == true) add(tr("推理", "Reasoning") to false)
                    extendedLevels.forEach { add(it to true) }
                    if (model.acceptsImages == true) add(tr("视觉", "Vision") to false)
                }
                if (tags.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        tags.forEach { (label, accent) ->
                            TagPill(label, tone = if (accent) palette.accent else palette.muted)
                        }
                    }
                }
                val noteParts = buildList {
                    model.thinkingDegraded?.takeIf { it.isNotEmpty() }?.let {
                        add(tr("档位已降级：${it.joinToString(", ")}", "Mapped: ${it.joinToString(", ")}"))
                    }
                    model.thinkingUnmapped?.takeIf { it.isNotEmpty() }?.let {
                        add(tr("未映射（用默认 5 档）：${it.joinToString(", ")}", "Unmapped (default 5): ${it.joinToString(", ")}"))
                    }
                }
                if (noteParts.isNotEmpty()) {
                    Text(
                        noteParts.joinToString(" · "),
                        style = PiTheme.text.meta,
                        color = palette.warning,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (alreadyAdded) {
                TagPill(tr("已添加", "Added"))
            }
        }
    }
}

private fun formatCompactTokens(tokens: Int): String = when {
    tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
    tokens >= 1_048_576 && tokens % 1_048_576 == 0 -> "${tokens / 1_048_576}M"
    tokens >= 1_000_000 -> "${String.format(java.util.Locale.US, "%.1f", tokens / 1_000_000.0)}M"
    tokens >= 1_024 && tokens % 1_024 == 0 -> "${tokens / 1_024}K"
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> tokens.toString()
}
