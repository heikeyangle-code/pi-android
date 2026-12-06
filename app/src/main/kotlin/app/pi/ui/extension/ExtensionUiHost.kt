package app.pi.ui.extension

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pi.host.ExtCustom
import app.pi.i18n.tr
import app.pi.protocol.Notice
import app.pi.ui.PiSessionViewModel
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.piPressScale
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class ExtensionHostSlice(
    val notices: List<ExtensionNotice>,
    val extensionDialog: ExtensionDialog?,
    val extensionDialogBacklog: Int,
    val bellSeq: Long,
    val custom: ExtCustom?,
    val nonCapturingCustom: ExtCustom?,
    val customStack: List<ExtCustom>,
)

private fun PiSessionViewModel.UiState.toExtensionHostSlice(): ExtensionHostSlice = ExtensionHostSlice(
    notices = notices,
    extensionDialog = extensionDialog,
    extensionDialogBacklog = extensionDialogBacklog,
    bellSeq = ext.bellSeq,
    custom = ext.custom,
    nonCapturingCustom = ext.nonCapturingCustom,
    customStack = ext.customStack,
)

/**
 * 全应用扩展交互与顶部通知宿主（由 PiRoot 唯一挂载）：
 *  - 自绘顶部悬浮通知条（TopCenter，上滑或轻点即收起，不再依赖 Material3 `SnackbarHost`）；
 *  - 阻塞式扩展弹窗（select / confirm / input / editor）；
 *  - 扩展自定义交互表面及最小化悬浮胶囊；
 *  - 终端响铃（BEL / OSC 通知）音频播放。
 */
@Composable
fun ExtensionUiHost(
    session: PiSessionViewModel = viewModel(),
    modifier: Modifier = Modifier.fillMaxSize(),
    snackbarBottomPadding: Dp = 0.dp,
) {
    // 仅订阅扩展 UI / 通知 / 响铃切片：流式每 token 与 1Hz 工具计时不再触发全应用顶层宿主重组。
    val hostSlice by remember(session) {
        session.state.map { it.toExtensionHostSlice() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = session.state.value.toExtensionHostSlice())
    val context = LocalContext.current
    val bellMuted = ExtensionSound.muted
    var lastHandledBellSeq by remember { mutableStateOf(hostSlice.bellSeq) }
    var minimizedSurfaceId by remember { mutableStateOf<String?>(null) }
    var promotedFloatingId by remember { mutableStateOf<String?>(null) }
    val floatingCustom = hostSlice.nonCapturingCustom
    val activeCustom = hostSlice.custom
        ?: floatingCustom?.takeIf { it.surfaceId == promotedFloatingId }
    val activeSurfaceId = activeCustom?.surfaceId

    LaunchedEffect(activeSurfaceId) {
        if (activeSurfaceId == null || activeSurfaceId != minimizedSurfaceId) {
            minimizedSurfaceId = null
        }
    }
    LaunchedEffect(floatingCustom?.surfaceId) {
        if (floatingCustom == null || floatingCustom.surfaceId != promotedFloatingId) {
            promotedFloatingId = null
        }
    }
    LaunchedEffect(hostSlice.bellSeq) {
        if (hostSlice.bellSeq > lastHandledBellSeq) {
            lastHandledBellSeq = hostSlice.bellSeq
            ExtensionSound.playBell(context)
        }
    }

    val head = hostSlice.notices.firstOrNull()
    var lastNotice by remember { mutableStateOf<ExtensionNotice?>(null) }
    if (head != null) lastNotice = head

    LaunchedEffect(head?.seq) {
        val current = head ?: return@LaunchedEffect
        val durationMs = if (current.tone == Notice.Tone.Error) TOAST_ERROR_DURATION_MS else TOAST_SHORT_DURATION_MS
        delay(durationMs)
        session.consumeNotice(current.seq)
    }

    Box(modifier) {
        // 顶部悬浮通知条：贴在顶栏下方，永远不盖住底部输入框和软键盘；点条本体或上滑即可立即收起。
        AnimatedVisibility(
            visible = head != null,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(
                    start = ToastSideInset,
                    end = ToastSideInset,
                    top = ToastTopOffset,
                ),
            enter = slideInVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) { -it } + fadeIn(),
            exit = slideOutVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            ) { -it } + fadeOut(),
            label = "extension-toast",
        ) {
            val shown = head ?: lastNotice
            if (shown != null) {
                val dismissNotice: () -> Unit = { session.consumeNotice(shown.seq) }
                ExtensionSnack(
                    tone = shown.tone,
                    message = shown.message,
                    actionLabel = if (shown.tone == Notice.Tone.Error) tr("知道了", "Got it") else null,
                    onAction = dismissNotice,
                    onDismiss = dismissNotice,
                )
            }
        }

        ExtensionDialogHost(
            dialog = hostSlice.extensionDialog,
            backlog = hostSlice.extensionDialogBacklog,
            onAnswer = { id, answer -> session.answerDialog(id, answer) },
        )

        // 非拦截型悬浮 HUD（OverlayOptions.nonCapturing = true）：不遮挡聊天和输入框；点开可升格成全功能面板。
        if (floatingCustom != null && activeCustom?.surfaceId != floatingCustom.surfaceId) {
            ExtensionFloatingOverlayCard(
                custom = floatingCustom,
                bottomPadding = snackbarBottomPadding + MinimizedSurfaceClearance,
                onExpand = { promotedFloatingId = floatingCustom.surfaceId },
                onClose = { id ->
                    if (promotedFloatingId == id) promotedFloatingId = null
                    session.closeSurface(id)
                },
            )
        }

        ExtensionSurfaceHost(
            custom = activeCustom,
            stackCount = hostSlice.customStack.count { !it.hidden && !it.nonCapturing }.coerceAtLeast(if (activeCustom != null) 1 else 0),
            minimized = activeSurfaceId != null && minimizedSurfaceId == activeSurfaceId,
            minimizedBottomPadding = snackbarBottomPadding + MinimizedSurfaceClearance,
            soundMuted = bellMuted,
            onToggleSound = { ExtensionSound.toggleMuted() },
            onMinimize = {
                if (activeCustom != null && activeCustom.nonCapturing) {
                    promotedFloatingId = null
                } else {
                    activeSurfaceId?.let { minimizedSurfaceId = it }
                }
            },
            onRestore = { minimizedSurfaceId = null },
            onInput = session::sendSurfaceInput,
            onMouse = { id, x, y, w, h, type, wheel ->
                session.sendSurfaceMouse(id, x, y, w, h, type = type, wheelDelta = wheel)
            },
            onResize = session::resizeSurface,
            onClose = { id ->
                if (minimizedSurfaceId == id) minimizedSurfaceId = null
                if (promotedFloatingId == id) promotedFloatingId = null
                session.closeSurface(id)
            },
        )
    }
}

@Composable
private fun ExtensionSnack(
    tone: Notice.Tone,
    message: String,
    actionLabel: String?,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    val container = when (tone) {
        Notice.Tone.Info -> MaterialTheme.colorScheme.surfaceContainerHigh
        Notice.Tone.Warning -> palette.infoBg
        Notice.Tone.Error -> palette.toolErrorBg
    }
    val accent = when (tone) {
        Notice.Tone.Info -> palette.accent
        Notice.Tone.Warning -> palette.warning
        Notice.Tone.Error -> palette.error
    }
    val icon = when (tone) {
        Notice.Tone.Info -> PiIcons.Info
        Notice.Tone.Warning -> PiIcons.Warning
        Notice.Tone.Error -> PiIcons.Close
    }
    val shape = RoundedCornerShape(ToastRadius)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val dismissThresholdPx = with(LocalDensity.current) { ToastSwipeDismissThreshold.toPx() }
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piPressScale(interaction, pressedScale = PiMotion.pressScaleSubtle)
            .piSurface(
                depth = PiDepth.Floating,
                shape = shape,
                containerColor = container,
                borderColor = accent.copy(alpha = 0.28f),
                borderWidth = 0.5.dp,
            )
            .pointerInput(dismissThresholdPx) {
                var accumY = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumY = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        accumY += dragAmount
                        if (accumY < -dismissThresholdPx) {
                            currentOnDismiss()
                            accumY = 0f
                        }
                    },
                )
            }
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = tr("关闭提示", "Dismiss notice"),
                onClick = onDismiss,
            )
            .padding(horizontal = ToastPaddingHorizontal, vertical = ToastPaddingVertical),
        horizontalArrangement = Arrangement.spacedBy(ToastGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PiIconTile(
            icon = icon,
            size = 22.dp,
            iconSize = 14.dp,
            tone = accent,
            shape = CircleShape,
            contentDescription = null,
        )
        ExtensionSpans(
            spans = remember(message) { chromeSpans(message) },
            defaultColor = palette.text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            richStyle = true,
        )
        if (actionLabel != null) {
            Text(
                text = actionLabel,
                modifier = Modifier
                    .piInteractiveSurface(
                        depth = PiDepth.Raised,
                        shape = RoundedCornerShape(ToastActionRadius),
                        containerColor = accent.copy(alpha = 0.16f),
                        borderColor = accent.copy(alpha = 0.40f),
                        role = Role.Button,
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                        onClick = onAction,
                    
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = accent,
            )
        }
    }
}

private const val TOAST_SHORT_DURATION_MS = 3400L
private const val TOAST_ERROR_DURATION_MS = 6500L
private val ToastSideInset = 14.dp
private val ToastTopOffset = 60.dp
private val ToastSwipeDismissThreshold = 24.dp
private val MinimizedSurfaceClearance = 96.dp
private val ToastRadius = 14.dp
private val ToastPaddingHorizontal = 12.dp
private val ToastPaddingVertical = 10.dp
private val ToastGap = 10.dp
private val ToastActionRadius = 8.dp
