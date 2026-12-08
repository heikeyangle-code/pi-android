package app.pi.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared live backdrop state for real GPU-accelerated frosted glass ("透字磨砂玻璃").
 *
 * The scrolling chat canvas records itself into [layer], and floating chrome (top/bottom
 * edge scrims, [FloatingTopCapsule], and [Composer]) samples and blurs only the region
 * directly underneath it via Android 12+ RenderEffect blur, with graceful translucent fallback
 * on API 26–30.
 */
@Stable
class PiBackdropState internal constructor(
    internal val layer: GraphicsLayer,
) {
    internal var sourcePositionInRoot by mutableStateOf(Offset.Zero)
    @Volatile
    internal var hasRecorded: Boolean = false
}

val LocalPiBackdrop = compositionLocalOf<PiBackdropState?> { null }

@Composable
fun rememberPiBackdropState(): PiBackdropState {
    val layer = rememberGraphicsLayer()
    return remember(layer) { PiBackdropState(layer) }
}

/**
 * Records the decorated content (e.g. page background + scrolling LazyColumn) into [state]
 * while still drawing it normally on screen.
 */
fun Modifier.piBackdropSource(state: PiBackdropState): Modifier =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        this
    } else {
        this
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    val pos = coords.positionInRoot()
                    if (state.sourcePositionInRoot != pos) {
                        state.sourcePositionInRoot = pos
                    }
                }
            }
            .drawWithContent {
                if (size.width > 0f && size.height > 0f && !state.layer.isReleased) {
                    state.layer.record {
                        this@drawWithContent.drawContent()
                    }
                    state.hasRecorded = true
                    drawLayer(state.layer)
                } else {
                    drawContent()
                }
            }
    }

/**
 * Real frosted-glass backdrop fill for floating surfaces (top capsules, floating composer).
 * Place as `Box(Modifier.matchParentSize())` behind foreground content so text/icons stay razor-sharp.
 */
@Composable
fun PiGlassSurfaceBackdrop(
    state: PiBackdropState?,
    shape: Shape,
    tintColor: Color,
    modifier: Modifier = Modifier,
    blurRadius: Dp = 13.dp,
    blurBackdrop: Boolean = false,
    glassAlpha: Float = 0.64f,
    specularTopAlpha: Float = 0.72f,
    borderColor: Color? = null,
    borderWidth: Dp = 0.65.dp,
) {
    var myPosInRoot by remember { mutableStateOf(Offset.Zero) }
    val hasHardwareBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val backdropActive = hasHardwareBlur && state != null
    val runLocalBlur = blurBackdrop && backdropActive
    val resolvedTintAlpha = if (backdropActive) glassAlpha else (glassAlpha + 0.26f).coerceAtMost(0.94f)

    Box(
        modifier = modifier
            .then(
                if (runLocalBlur) {
                    Modifier.onGloballyPositioned { coords ->
                        if (coords.isAttached) {
                            val pos = coords.positionInRoot()
                            if (myPosInRoot != pos) myPosInRoot = pos
                        }
                    }
                } else {
                    Modifier
                },
            )
            .clip(shape),
    ) {
        if (runLocalBlur && state != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .blur(
                        radius = blurRadius,
                        edgeTreatment = BlurredEdgeTreatment.Rectangle,
                    )
                    .drawBehind {
                        if (!state.hasRecorded || state.layer.isReleased) return@drawBehind
                        val offset = myPosInRoot - state.sourcePositionInRoot
                        clipRect {
                            translate(left = -offset.x, top = -offset.y) {
                                drawLayer(state.layer)
                            }
                        }
                    },
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(tintColor.copy(alpha = resolvedTintAlpha))
                .drawBehind {
                    if (specularTopAlpha > 0f) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to Color.White.copy(alpha = specularTopAlpha * 0.28f),
                                0.45f to Color.Transparent,
                            ),
                        )
                    }
                }
                .then(
                    if (borderColor != null && borderWidth > 0.dp) {
                        Modifier.border(borderWidth, borderColor, shape)
                    } else {
                        Modifier
                    },
                ),
        )
    }
}

/**
 * Progressive feathered frosted-glass edge scrim (top status-bar zone / bottom composer & gesture-bar zone).
 *
 * Uses [CompositingStrategy.Offscreen] + [BlendMode.DstIn] so the Gaussian blur + translucent tint
 * smoothly feather from 0% at the chat-facing boundary to translucent frosted glass at the screen edge,
 * letting scrolling messages softly blur and show through ("透字") without hard seams or blocked text.
 */
@Composable
fun PiGlassEdgeScrim(
    state: PiBackdropState?,
    isTop: Boolean,
    tintColor: Color,
    isDark: Boolean,
    modifier: Modifier = Modifier,
    blurRadius: Dp = 13.dp,
    featherFraction: Float = 0.42f,
) {
    var myPosInRoot by remember { mutableStateOf(Offset.Zero) }
    val supportsBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && state != null
    val clampedFeather = featherFraction.coerceIn(0.15f, 0.72f)
    val glazeAlpha = if (supportsBlur) {
        if (isDark) 0.56f else 0.52f
    } else {
        if (isDark) 0.80f else 0.76f
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    val pos = coords.positionInRoot()
                    if (myPosInRoot != pos) myPosInRoot = pos
                }
            }
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                val f = clampedFeather
                val maskBrush = if (isTop) {
                    val solidEnd = 1f - f
                    val rem = f
                    Brush.verticalGradient(
                        0f to Color.Black,
                        solidEnd to Color.Black.copy(alpha = 0.92f),
                        (solidEnd + rem * 0.30f) to Color.Black.copy(alpha = 0.62f),
                        (solidEnd + rem * 0.60f) to Color.Black.copy(alpha = 0.28f),
                        (solidEnd + rem * 0.84f) to Color.Black.copy(alpha = 0.08f),
                        1f to Color.Transparent,
                    )
                } else {
                    val solidStart = f
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        (solidStart * 0.18f) to Color.Black.copy(alpha = 0.08f),
                        (solidStart * 0.42f) to Color.Black.copy(alpha = 0.28f),
                        (solidStart * 0.72f) to Color.Black.copy(alpha = 0.62f),
                        solidStart to Color.Black.copy(alpha = 0.92f),
                        1f to Color.Black,
                    )
                }
                drawRect(brush = maskBrush, blendMode = BlendMode.DstIn)
            },
    ) {
        if (supportsBlur && state != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .blur(
                        radius = blurRadius,
                        edgeTreatment = BlurredEdgeTreatment.Rectangle,
                    )
                    .drawBehind {
                        if (!state.hasRecorded || state.layer.isReleased) return@drawBehind
                        val offset = myPosInRoot - state.sourcePositionInRoot
                        clipRect {
                            translate(left = -offset.x, top = -offset.y) {
                                drawLayer(state.layer)
                            }
                        }
                    },
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(tintColor.copy(alpha = glazeAlpha)),
        )
    }
}
