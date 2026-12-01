package app.pi.ui.device

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MovieCreation
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.bridge.DeviceBridgeController
import app.pi.bridge.DeviceBridgeRouter
import app.pi.bridge.DeviceCapability
import app.pi.bridge.DeviceCapabilityState
import app.pi.bridge.DeviceCapabilityStore
import app.pi.i18n.tr
import app.pi.ui.PiTopBar
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.PiType
import app.pi.ui.rememberPiScreenVisible
import app.pi.ui.settings.PiSettingsCard
import app.pi.ui.settings.PiSettingsCardShape
import app.pi.ui.settings.PiSettingsHairline
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.PiSettingsSwitch
import app.pi.ui.settings.settingsPageTopInset
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生媒体与 GPU 渲染能力控制台：
 *  - 顶部状态概览：当前可用分组数、本地桥接状态与一键全部关闭
 *  - 3 组能力开关（相册与素材库 / 硬件视频剪辑 / GPU 画面渲染），清晰标注对应工具与系统支持情况
 *  - 底部可折叠桥接诊断与最近调用审计
 */
@Composable
fun DeviceCapabilityScreen(
    store: DeviceCapabilityStore,
    onBack: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette

    var revision by remember { mutableIntStateOf(0) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var restartingBridge by remember { mutableStateOf(false) }

    val screenVisible = rememberPiScreenVisible()
    var snapshot by remember {
        mutableStateOf(
            CapabilitySnapshot(
                mediaGranted = false,
                agslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                mediaLibrary = DeviceCapabilityState(DeviceCapability.MediaLibrary, false, true, false, null),
                videoEngine = DeviceCapabilityState(DeviceCapability.VideoEngine, false, true, false, null),
                gpuRenderer = DeviceCapabilityState(DeviceCapability.GpuRenderer, false, true, false, null),
                bridgeRunning = DeviceBridgeController.isRunning(),
                bridgeReport = DeviceBridgeController.statusReport(),
                tokenPresent = DeviceBridgeController.currentToken() != null,
                auditTail = emptyList(),
            ),
        )
    }

    fun refresh() {
        revision++
    }

    LaunchedEffect(revision, screenVisible, diagnosticsExpanded) {
        if (!screenVisible) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            DeviceBridgeController.refreshTokenSnapshot(context)
            snapshot = CapabilitySnapshot(
                mediaGranted = store.hasMediaReadPermission(),
                agslSupported = store.supportsAgsl(),
                mediaLibrary = store.state(DeviceCapability.MediaLibrary),
                videoEngine = store.state(DeviceCapability.VideoEngine),
                gpuRenderer = store.state(DeviceCapability.GpuRenderer),
                bridgeRunning = DeviceBridgeController.isRunning(),
                bridgeReport = DeviceBridgeController.statusReport(),
                tokenPresent = DeviceBridgeController.currentToken() != null,
                auditTail = if (diagnosticsExpanded) DeviceBridgeController.auditPrettyTail(8) else emptyList(),
            )
        }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refresh()
    }

    val listState = rememberLazyListState()
    val scrolled by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val allStates = listOf(snapshot.mediaLibrary, snapshot.videoEngine, snapshot.gpuRenderer)
    val usableCount = allStates.count { it.usable }
    val anyEnabled = allStates.any { it.enabled }

    Column(Modifier.fillMaxSize().settingsPageTopInset(contentPadding)) {
        PiTopBar(title = tr("设备能力", "Device Capabilities"), onBack = onBack, scrolled = scrolled)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = 8.dp,
                bottom = contentPadding.calculateBottomPadding() + PiSpacing.scrollBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(PiSettingsMetrics.groupGap),
        ) {
            item(key = "hero") {
                PiSettingsCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (usableCount > 0) palette.success else palette.muted),
                                )
                                Text(
                                    text = if (usableCount == 0) {
                                        tr("全部关闭 · 0 Token 占用", "All off · 0 prompt tokens")
                                    } else {
                                        tr("$usableCount/3 组能力就绪", "$usableCount/3 capability groups active")
                                    },
                                    style = PiType.title,
                                    color = palette.text,
                                )
                            }
                            if (anyEnabled) {
                                Text(
                                    text = tr("全部关闭", "Disable all"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.error,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            DeviceCapability.entries.forEach { store.setEnabled(it, false) }
                                            refresh()
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Text(
                            text = tr(
                                "通过安卓原生 MediaStore、Jetpack Media3 硬件引擎与 WebView/AGSL GPU 管线提供媒体与画面渲染能力，不依赖无障碍模拟点击。",
                                "Native Android MediaStore, Jetpack Media3 hardware editing, and WebView/AGSL GPU rendering — no accessibility screen tapping.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            }

            item(key = "cap-media-library") {
                CapabilityGroupCard(
                    icon = Icons.Filled.PhotoLibrary,
                    title = tr("相册与素材库", "Media Library"),
                    summary = tr(
                        "MediaStore 检索相册图片/视频/音频、抽关键帧给模型看，以及将成片写入系统相册。",
                        "Query MediaStore photos/videos/audio, extract keyframes, and save renders to Gallery.",
                    ),
                    tools = listOf("media_library"),
                    state = snapshot.mediaLibrary,
                    badge = if (snapshot.mediaGranted) tr("媒体权限已授予", "Media granted") else tr("需要媒体读取权限", "Permission required"),
                    badgeOk = snapshot.mediaGranted,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.setEnabled(DeviceCapability.MediaLibrary, enabled)
                        refresh()
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.MediaLibrary, paused)
                        refresh()
                    },
                    actionLabel = if (!snapshot.mediaGranted) tr("授予媒体读取权限", "Grant media permission") else null,
                    onAction = {
                        val perms = store.mediaPermissionsToRequest()
                        if (perms.isNotEmpty()) {
                            mediaPermissionLauncher.launch(perms.toTypedArray())
                        }
                    },
                )
            }

            item(key = "cap-video-engine") {
                CapabilityGroupCard(
                    icon = Icons.Filled.MovieCreation,
                    title = tr("硬件视频剪辑", "Hardware Video Engine"),
                    summary = tr(
                        "Jetpack Media3 Transformer 硬件裁剪拼接、静图转视频、叠字/贴纸、多轨混音与 GLSL GPU 滤镜。",
                        "Jetpack Media3 Transformer hardware trim/concat, still-to-video, overlays, audio mix, and custom GLSL filters.",
                    ),
                    tools = listOf("video_compose"),
                    state = snapshot.videoEngine,
                    badge = tr("Media3 1.11 · 芯片硬编", "Media3 1.11 · HW Codec"),
                    badgeOk = true,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.setEnabled(DeviceCapability.VideoEngine, enabled)
                        refresh()
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.VideoEngine, paused)
                        refresh()
                    },
                )
            }

            item(key = "cap-gpu-renderer") {
                CapabilityGroupCard(
                    icon = Icons.Filled.AutoAwesome,
                    title = tr("GPU 画面渲染", "GPU Renderer"),
                    summary = tr(
                        "WebView + MediaCodec 确定性逐帧渲染 HTML/SVG/Canvas/WebGL 动画；Android 13+ 支持 AGSL RuntimeShader 着色器。",
                        "Deterministic WebView + MediaCodec rendering for HTML/SVG/WebGL; AGSL RuntimeShader on Android 13+.",
                    ),
                    tools = listOf("web_browser (deferred)", "web_render (deferred)", "shader_render (deferred)"),
                    state = snapshot.gpuRenderer,
                    badge = if (snapshot.agslSupported) {
                        tr("WebView + AGSL (API ${Build.VERSION.SDK_INT})", "WebView + AGSL (API ${Build.VERSION.SDK_INT})")
                    } else {
                        tr("仅 WebView（AGSL 需 Android 13+）", "WebView only (AGSL needs Android 13+)")
                    },
                    badgeOk = snapshot.agslSupported,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.setEnabled(DeviceCapability.GpuRenderer, enabled)
                        refresh()
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.GpuRenderer, paused)
                        refresh()
                    },
                )
            }

            item(key = "diagnostics") {
                PiSettingsCard {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { diagnosticsExpanded = !diagnosticsExpanded }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = tr("本地桥接服务与审计", "Local Bridge & Audit"),
                                    style = PiType.rowTitle,
                                    color = palette.text,
                                )
                                Text(
                                    text = if (snapshot.bridgeRunning && snapshot.tokenPresent) {
                                        tr("127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT} · 运行中", "127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT} · Running")
                                    } else {
                                        snapshot.bridgeReport
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = if (diagnosticsExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                                tint = palette.muted,
                            )
                        }
                        if (diagnosticsExpanded) {
                            PiSettingsHairline()
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                PiSecondaryButton(
                                    label = if (restartingBridge) tr("正在重启…", "Restarting…") else tr("重启本地桥接", "Restart local bridge"),
                                    leadingIcon = Icons.Filled.Refresh,
                                    enabled = !restartingBridge,
                                    onClick = {
                                        restartingBridge = true
                                        scope.launch {
                                            withContext(Dispatchers.IO) { DeviceBridgeController.start(context) }
                                            restartingBridge = false
                                            refresh()
                                        }
                                    },
                                )
                                if (snapshot.auditTail.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = tr("最近调用记录", "Recent bridge calls"),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.muted,
                                        )
                                        for (line in snapshot.auditTail) {
                                            Text(
                                                text = line,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = palette.muted,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilityGroupCard(
    icon: ImageVector,
    title: String,
    summary: String,
    tools: List<String>,
    state: DeviceCapabilityState,
    badge: String,
    badgeOk: Boolean,
    onToggle: (Boolean) -> Unit,
    onSessionPause: (Boolean) -> Unit,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    PiSettingsCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = PiSettingsCardShape,
                    color = if (state.usable) palette.accent.copy(alpha = 0.14f) else palette.selectedBg,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (state.usable) palette.accent else palette.muted,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = PiType.rowTitle,
                        color = palette.text,
                    )
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (badgeOk) palette.success else palette.warning,
                    )
                }
                PiSettingsSwitch(
                    checked = state.enabled,
                    onCheckedChange = onToggle,
                )
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (tool in tools) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = palette.selectedBg,
                        border = BorderStroke(0.5.dp, palette.border),
                    ) {
                        Text(
                            text = tool,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.text.copy(alpha = 0.85f),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            if (state.enabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (!state.enabledForSession) {
                            tr("本会话已暂停", "Paused for this session")
                        } else {
                            tr("本会话生效中", "Active in this session")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!state.enabledForSession) palette.warning else palette.muted,
                    )
                    Text(
                        text = if (!state.enabledForSession) tr("恢复", "Resume") else tr("本会话暂停", "Pause session"),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onSessionPause(state.enabledForSession) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            if (actionLabel != null && onAction != null) {
                PiSecondaryButton(
                    label = actionLabel,
                    onClick = onAction,
                )
            }
        }
    }
}

private data class CapabilitySnapshot(
    val mediaGranted: Boolean,
    val agslSupported: Boolean,
    val mediaLibrary: DeviceCapabilityState,
    val videoEngine: DeviceCapabilityState,
    val gpuRenderer: DeviceCapabilityState,
    val bridgeRunning: Boolean,
    val bridgeReport: String,
    val tokenPresent: Boolean,
    val auditTail: List<String>,
)
