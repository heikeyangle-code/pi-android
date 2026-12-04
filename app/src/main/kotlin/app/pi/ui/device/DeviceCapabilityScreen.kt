package app.pi.ui.device

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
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
import app.pi.bridge.DeviceShizuku
import app.pi.i18n.tr
import app.pi.ui.PiTopBar
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiSecondaryButton
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.rememberPiScreenVisible
import app.pi.ui.settings.PiSettingsCard
import app.pi.ui.settings.PiSettingsCardShape
import app.pi.ui.settings.PiSettingsHairline
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.settings.PiSettingsSwitch
import app.pi.ui.settings.settingsPageTopInset
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piStagger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生媒体与 GPU 渲染能力控制台：
 *  - 顶部状态概览：当前可用分组数、本地桥接状态与一键全部关闭
 *  - 4 组能力开关（相册与素材库 / 硬件视频剪辑 / GPU 与网页渲染 / Shizuku 设备 Shell），清晰标注对应工具与系统支持情况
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
                mediaFullGranted = false,
                missingMediaPerms = emptyList(),
                agslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                shizukuInstalled = false,
                shizukuBinderAlive = false,
                shizukuPreV11 = false,
                shizukuGranted = false,
                shizukuUid = -1,
                mediaLibrary = DeviceCapabilityState(DeviceCapability.MediaLibrary, false, true, false, null),
                videoEngine = DeviceCapabilityState(DeviceCapability.VideoEngine, false, true, false, null),
                gpuRenderer = DeviceCapabilityState(DeviceCapability.GpuRenderer, false, true, false, null),
                shizukuShell = DeviceCapabilityState(DeviceCapability.ShizukuShell, false, true, false, null),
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

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Unit = { refresh() }
        DeviceShizuku.addPermissionResultListener(listener)
        onDispose {
            DeviceShizuku.removePermissionResultListener(listener)
        }
    }

    LaunchedEffect(revision, screenVisible, diagnosticsExpanded) {
        if (!screenVisible) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            DeviceBridgeController.refreshTokenSnapshot(context)
            val alive = DeviceShizuku.binderAlive()
            snapshot = CapabilitySnapshot(
                mediaGranted = store.hasMediaReadPermission(),
                mediaFullGranted = store.hasFullMediaReadPermission(),
                missingMediaPerms = store.missingMediaPermissions(),
                agslSupported = store.supportsAgsl(),
                shizukuInstalled = DeviceShizuku.isInstalled(context),
                shizukuBinderAlive = alive,
                shizukuPreV11 = if (alive) DeviceShizuku.preV11() else false,
                shizukuGranted = if (alive) DeviceShizuku.permissionGranted() else false,
                shizukuUid = if (alive) DeviceShizuku.uid() else -1,
                mediaLibrary = store.state(DeviceCapability.MediaLibrary),
                videoEngine = store.state(DeviceCapability.VideoEngine),
                gpuRenderer = store.state(DeviceCapability.GpuRenderer),
                shizukuShell = store.state(DeviceCapability.ShizukuShell),
                bridgeRunning = DeviceBridgeController.isRunning(),
                bridgeReport = DeviceBridgeController.statusReport(),
                tokenPresent = DeviceBridgeController.currentToken() != null,
                auditTail = if (diagnosticsExpanded) DeviceBridgeController.auditPrettyTail(8) else emptyList(),
            )
        }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        refresh()
        if (results.isNotEmpty() && results.values.none { it } && !store.hasMediaReadPermission()) {
            val activity = context.findActivity()
            val permanentlyDenied = activity != null && results.keys.none { perm ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
            }
            if (permanentlyDenied) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
            }
        }
    }

    val listState = rememberLazyListState()
    val played = remember { mutableSetOf<Any>() }
    val scrolled by remember(listState) { computedStateOf { listState.canScrollBackward } }
    val allStates = listOf(snapshot.mediaLibrary, snapshot.videoEngine, snapshot.gpuRenderer, snapshot.shizukuShell)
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
            item(key = "hero", contentType = "hero_card") {
                PiSettingsCard(modifier = Modifier.piStagger(index = 0, key = "hero", played = played)) {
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
                                        tr("$usableCount/${allStates.size} 组能力就绪", "$usableCount/${allStates.size} capability groups active")
                                    },
                                    style = PiType.title,
                                    color = palette.text,
                                )
                            }
                            if (anyEnabled) {
                                Text(
                                    text = tr("全部关闭", "Disable all"),
                                    style = PiType.label,
                                    color = palette.error,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .piClickable(
                                            pressedScale = PiMotion.pressScale,
                                            haptic = PiHaptic.Reject,
                                            onClick = {
                                                DeviceCapability.entries.forEach { store.setEnabled(it, false) }
                                                refresh()
                                            },
                                        )
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Text(
                            text = tr(
                                "通过安卓原生 MediaStore、Jetpack Media3、WebView/AGSL 渲染与 Shizuku UserService 提供设备能力，默认全关 0 Token。",
                                "Native Android MediaStore, Jetpack Media3, WebView/AGSL rendering, and Shizuku UserService — all off by default (0 tokens).",
                            ),
                            style = PiType.caption,
                            color = palette.muted,
                        )
                    }
                }
            }

            item(key = "cap-media-library", contentType = "cap_card") {
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 1, key = "cap-media-library", played = played),
                    icon = Icons.Rounded.PhotoLibrary,
                    title = tr("相册与素材库", "Media Library"),
                    summary = tr(
                        "MediaStore 检索相册图片/视频/音频、抽关键帧给模型看，以及将成片写入系统相册。",
                        "Query MediaStore photos/videos/audio, extract keyframes, and save renders to Gallery.",
                    ),
                    tools = listOf("media_library"),
                    state = snapshot.mediaLibrary,
                    badge = when {
                        snapshot.mediaFullGranted -> tr("媒体权限已完整授予", "Full media access granted")
                        snapshot.mediaGranted -> tr("部分媒体权限（可补授视频/音频）", "Partial media access")
                        else -> tr("需要媒体读取权限", "Permission required")
                    },
                    badgeOk = snapshot.mediaFullGranted,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.setEnabled(DeviceCapability.MediaLibrary, enabled)
                        refresh()
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.MediaLibrary, paused)
                        refresh()
                    },
                    actionLabel = when {
                        !snapshot.mediaGranted -> tr("授予媒体读取权限", "Grant media permission")
                        snapshot.missingMediaPerms.isNotEmpty() -> tr("补授剩余媒体权限", "Grant remaining media permissions")
                        else -> null
                    },
                    onAction = {
                        val perms = if (snapshot.missingMediaPerms.isNotEmpty()) {
                            snapshot.missingMediaPerms
                        } else {
                            store.mediaPermissionsToRequest()
                        }
                        if (perms.isNotEmpty()) {
                            mediaPermissionLauncher.launch(perms.toTypedArray())
                        }
                    },
                )
            }

            item(key = "cap-video-engine", contentType = "cap_card") {
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 2, key = "cap-video-engine", played = played),
                    icon = Icons.Rounded.MovieCreation,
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

            item(key = "cap-gpu-renderer", contentType = "cap_card") {
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 3, key = "cap-gpu-renderer", played = played),
                    icon = Icons.Rounded.AutoAwesome,
                    title = tr("GPU 与网页渲染", "GPU & Web Renderer"),
                    summary = tr(
                        "持久化硬件 WebView 浏览器（支持 Cookie/网络抓包/长截图）、HTML/WebGL 逐帧录视频与 Android 13+ AGSL 着色器。",
                        "Persistent hardware WebView browser (cookies/network/full-page), HTML/WebGL video render, and Android 13+ AGSL shaders.",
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

            item(key = "cap-shizuku-shell", contentType = "cap_card") {
                val shizukuReady = snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 && snapshot.shizukuGranted
                val shizukuBadge = when {
                    shizukuReady && snapshot.shizukuUid == 0 ->
                        tr("已就绪 · Root (uid=0)", "Ready · Root (uid=0)")
                    shizukuReady ->
                        tr("已就绪 · ADB (uid=${snapshot.shizukuUid})", "Ready · ADB (uid=${snapshot.shizukuUid})")
                    snapshot.shizukuBinderAlive && snapshot.shizukuPreV11 ->
                        tr("Shizuku 版本过旧（需 v11+）", "Shizuku too old (needs v11+)")
                    snapshot.shizukuBinderAlive ->
                        tr("运行中 · 等待授权", "Running · Needs authorization")
                    snapshot.shizukuInstalled ->
                        tr("已安装 · 未启动", "Installed · Not running")
                    else ->
                        tr("未安装 Shizuku", "Shizuku not installed")
                }
                val shizukuActionLabel = when {
                    shizukuReady -> null
                    snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 ->
                        tr("请求 Shizuku 授权", "Authorize Shizuku")
                    snapshot.shizukuInstalled ->
                        tr("打开 Shizuku", "Open Shizuku")
                    else -> null
                }
                CapabilityGroupCard(
                    modifier = Modifier.piStagger(index = 4, key = "cap-shizuku-shell", played = played),
                    icon = Icons.Rounded.Terminal,
                    title = tr("Shizuku 设备 Shell", "Shizuku Device Shell"),
                    summary = tr(
                        "通过官方 Shizuku UserService（自动兼容 Sui）以 ADB（uid=2000）或 Root 身份直接执行完整系统 Shell 命令。",
                        "Run full Android shell commands via official Shizuku UserService (Sui-compatible) as ADB (uid=2000) or Root.",
                    ),
                    tools = listOf("android_shizuku"),
                    state = snapshot.shizukuShell,
                    badge = shizukuBadge,
                    badgeOk = shizukuReady,
                    onToggle = { enabled ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.setEnabled(DeviceCapability.ShizukuShell, enabled)
                        refresh()
                    },
                    onSessionPause = { paused ->
                        store.setSessionDisabled(DeviceCapability.ShizukuShell, paused)
                        refresh()
                    },
                    actionLabel = shizukuActionLabel,
                    onAction = {
                        when {
                            snapshot.shizukuBinderAlive && !snapshot.shizukuPreV11 -> {
                                DeviceShizuku.requestPermission()
                                refresh()
                            }
                            snapshot.shizukuInstalled -> {
                                DeviceShizuku.launchManagerIntent(context)?.let { intent ->
                                    runCatching { context.startActivity(intent) }
                                }
                            }
                        }
                    },
                )
            }

            item(key = "diagnostics", contentType = "diagnostics_card") {
                PiSettingsCard(modifier = Modifier.piStagger(index = 5, key = "diagnostics", played = played)) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Click,
                                    onClick = { diagnosticsExpanded = !diagnosticsExpanded },
                                )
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
                                    style = PiType.caption,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val chevronRotation by animateFloatAsState(
                                targetValue = if (diagnosticsExpanded) 180f else 0f,
                                animationSpec = PiMotion.quick(),
                                label = "diag-chevron",
                            )
                            Icon(
                                imageVector = Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = palette.muted,
                                modifier = Modifier.rotate(chevronRotation),
                            )
                        }
                        AnimatedVisibility(
                            visible = diagnosticsExpanded,
                            enter = expandVertically(
                                animationSpec = PiMotion.gentle(),
                            ) + fadeIn(PiMotion.tweenQuick()),
                            exit = shrinkVertically(
                                animationSpec = PiMotion.quick(),
                            ) + fadeOut(PiMotion.tweenFast()),
                        ) {
                            Column {
                                PiSettingsHairline()
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    PiSecondaryButton(
                                        label = if (restartingBridge) tr("正在重启…", "Restarting…") else tr("重启本地桥接", "Restart local bridge"),
                                        leadingIcon = Icons.Rounded.Refresh,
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
                                                style = PiType.label,
                                                color = palette.muted,
                                            )
                                            for (line in snapshot.auditTail) {
                                                Text(
                                                    text = line,
                                                    style = PiTheme.text.monoSmall,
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
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    PiSettingsCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PiIconTile(
                    icon = icon,
                    size = 36.dp,
                    iconSize = 20.dp,
                    shape = PiSettingsCardShape,
                    tone = if (state.usable) palette.accent else palette.muted,
                    contentDescription = null,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = PiType.rowTitle,
                        color = palette.text,
                    )
                    Text(
                        text = badge,
                        style = PiType.caption,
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
                style = PiType.caption,
                color = palette.muted,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (tool in tools) {
                    Box(
                        modifier = Modifier
                            .piSurface(
                                depth = PiDepth.Flat,
                                shape = RoundedCornerShape(8.dp),
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                                borderColor = palette.borderMuted,
                                borderWidth = 0.5.dp,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = tool,
                            style = PiTheme.text.monoSmall,
                            color = palette.text.copy(alpha = 0.86f),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = state.enabled,
                enter = expandVertically(
                    animationSpec = PiMotion.gentle(),
                ) + fadeIn(PiMotion.tweenQuick()),
                exit = shrinkVertically(
                    animationSpec = PiMotion.quick(),
                ) + fadeOut(PiMotion.tweenFast()),
            ) {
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
                        style = PiType.caption,
                        color = if (!state.enabledForSession) palette.warning else palette.muted,
                    )
                    Text(
                        text = if (!state.enabledForSession) tr("恢复", "Resume") else tr("本会话暂停", "Pause session"),
                        style = PiType.label.copy(fontWeight = FontWeight.Medium),
                        color = palette.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .piClickable(
                                indication = null,
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                                onClick = { onSessionPause(state.enabledForSession) },
                            )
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
    val mediaFullGranted: Boolean,
    val missingMediaPerms: List<String>,
    val agslSupported: Boolean,
    val shizukuInstalled: Boolean,
    val shizukuBinderAlive: Boolean,
    val shizukuPreV11: Boolean,
    val shizukuGranted: Boolean,
    val shizukuUid: Int,
    val mediaLibrary: DeviceCapabilityState,
    val videoEngine: DeviceCapabilityState,
    val gpuRenderer: DeviceCapabilityState,
    val shizukuShell: DeviceCapabilityState,
    val bridgeRunning: Boolean,
    val bridgeReport: String,
    val tokenPresent: Boolean,
    val auditTail: List<String>,
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
