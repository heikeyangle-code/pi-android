package app.pi.bridge.media

import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import org.json.JSONObject
import java.util.Locale
import kotlin.math.min

/**
 * Pure JVM-testable declarative clip-to-clip transition scheduler for official Media3
 * dual-sequence timelines (`EditedMediaItemSequence` Lane 0 & Lane 1 + `VideoCompositorSettings`).
 *
 * How it stays 100% official & zero-drift:
 *  - Consecutive clips connected by a transition alternate between Lane 0 (`inputId = 0`, bottom)
 *    and Lane 1 (`inputId = 1`, top) with exact `addGap` offsets.
 *  - Overlap is clamped to `<= min(prevDurMs, nextDurMs) * 0.45` so consecutive transitions on the
 *    same clip never collide (`0.45 + 0.45 = 0.90 < 1.0`).
 *  - Handles Media3's fixed Z-order (`Lane 1` always draws on top of `Lane 0`) cleanly in BOTH
 *    directions (`0 -> 1` and `1 -> 0`).
 *  - Pairs every visual transition with synchronized equal-power audio crossfade durations.
 */
@OptIn(UnstableApi::class)
object TransitionTimelinePlanner {

    enum class TransitionType(val wire: String) {
        CROSSFADE("crossfade"),
        FADE_BLACK("fade_black"),
        FADE_WHITE("fade_white"),
        WIPE_LEFT("wipe_left"),
        WIPE_RIGHT("wipe_right"),
        WIPE_UP("wipe_up"),
        WIPE_DOWN("wipe_down"),
        IRIS_IN("iris_in"),
        IRIS_OUT("iris_out"),
        PUSH_LEFT("push_left"),
        PUSH_RIGHT("push_right"),
        PUSH_UP("push_up"),
        PUSH_DOWN("push_down"),
        SLIDE_LEFT("slide_left"),
        SLIDE_RIGHT("slide_right"),
        ZOOM_IN("zoom_in"),
        ZOOM_OUT("zoom_out"),
        BLUR_DISSOLVE("blur_dissolve"),
        GLSL("glsl"),
    }

    data class TransitionSpec(
        val type: TransitionType,
        val durationMs: Long = 500L,
        val easing: String = "ease_in_out",
        val feather: Float = 0.08f,
        val audioCrossfade: Boolean = true,
        val customFragment: String? = null,
    )

    data class ClipTimingInput(
        val index: Int,
        val durationMs: Long,
        val gapMs: Long,
        val incomingTransition: TransitionSpec?,
    )

    data class ScheduledTransitionWindow(
        val boundaryIndex: Int,
        val outgoingLane: Int,
        val incomingLane: Int,
        val startMs: Long,
        val endMs: Long,
        val spec: TransitionSpec,
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
    }

    data class ClipShaderTransitionAttachment(
        val kind: PiGlEffects.TransitionShaderKind,
        val localStartUs: Long,
        val localEndUs: Long,
        val easing: String,
        val feather: Float,
        val isOutgoing: Boolean,
        val customFragment: String?,
    )

    data class PlannedClipSlot(
        val clipIndex: Int,
        val lane: Int,
        val leadingGapMs: Long,
        val timelineStartMs: Long,
        val timelineEndMs: Long,
        val audioFadeInMs: Long,
        val audioFadeOutMs: Long,
        val shaderAttachments: List<ClipShaderTransitionAttachment>,
    )

    data class TimelinePlan(
        val usesDualLane: Boolean,
        val totalDurationMs: Long,
        val slots: List<PlannedClipSlot>,
        val windows: List<ScheduledTransitionWindow>,
    )

    fun parseTransition(raw: Any?, label: String): TransitionSpec? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is String) {
            val s = raw.trim()
            if (s.isEmpty() || s.equals("none", ignoreCase = true)) return null
            return TransitionSpec(type = parseType(s, label))
        }
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是转场名称字符串或配置对象。"))
        val typeRaw = obj.optString("type").trim()
        if (typeRaw.isEmpty() || typeRaw.equals("none", ignoreCase = true)) return null
        val type = parseType(typeRaw, "$label.type")
        val durationMs = obj.optLong("durationMs", 500L)
        if (durationMs < 50L || durationMs > 5000L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.durationMs 必须在 50..5000 ms 之间。"))
        }
        val easing = obj.optString("easing", "ease_in_out").trim()
        if (!AudioDspMath.isValidEasingSpec(easing)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.easing 不支持：'$easing'。"))
        }
        val feather = obj.optDouble("feather", 0.08).toFloat().coerceIn(0.005f, 0.5f)
        val audioCrossfade = obj.optBoolean("audioCrossfade", true)
        val fragment = obj.optString("fragment").trim().takeIf { it.isNotEmpty() }
        if (type == TransitionType.GLSL && fragment == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.type='glsl' 时必须提供 fragment 着色器源码。"))
        }
        return TransitionSpec(type, durationMs, easing, feather, audioCrossfade, fragment)
    }

    private fun parseType(raw: String, label: String): TransitionType =
        when (raw.trim().lowercase(Locale.US)) {
            "crossfade", "dissolve", "fade" -> TransitionType.CROSSFADE
            "fade_black", "dip_black", "dip_to_black" -> TransitionType.FADE_BLACK
            "fade_white", "dip_white", "dip_to_white" -> TransitionType.FADE_WHITE
            "wipe_left", "wipe" -> TransitionType.WIPE_LEFT
            "wipe_right" -> TransitionType.WIPE_RIGHT
            "wipe_up" -> TransitionType.WIPE_UP
            "wipe_down" -> TransitionType.WIPE_DOWN
            "iris_in", "iris", "circle_in" -> TransitionType.IRIS_IN
            "iris_out", "circle_out" -> TransitionType.IRIS_OUT
            "push_left", "push" -> TransitionType.PUSH_LEFT
            "push_right" -> TransitionType.PUSH_RIGHT
            "push_up" -> TransitionType.PUSH_UP
            "push_down" -> TransitionType.PUSH_DOWN
            "slide_left", "slide" -> TransitionType.SLIDE_LEFT
            "slide_right" -> TransitionType.SLIDE_RIGHT
            "zoom_in", "zoom" -> TransitionType.ZOOM_IN
            "zoom_out" -> TransitionType.ZOOM_OUT
            "blur_dissolve", "blur" -> TransitionType.BLUR_DISSOLVE
            "glsl" -> TransitionType.GLSL
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 不支持转场类型：'$raw'（支持 crossfade / fade_black / fade_white / wipe_left|right|up|down / iris_in|out / push_left|right|up|down / slide_left|right / zoom_in|out / blur_dissolve / glsl）。",
                ),
            )
        }

    /**
     * Plans exact single-lane or alternating dual-lane placement for [clips].
     */
    fun plan(clips: List<ClipTimingInput>): TimelinePlan {
        if (clips.isEmpty()) return TimelinePlan(false, 0L, emptyList(), emptyList())
        val hasAnyTransition = clips.drop(1).any { it.incomingTransition != null && it.gapMs == 0L }
        if (!hasAnyTransition || clips.size < 2) {
            var cursor = 0L
            val slots = clips.map { c ->
                val start = cursor + c.gapMs.coerceAtLeast(0L)
                val end = start + c.durationMs.coerceAtLeast(0L)
                cursor = end
                PlannedClipSlot(c.index, 0, c.gapMs.coerceAtLeast(0L), start, end, 0L, 0L, emptyList())
            }
            return TimelinePlan(false, cursor, slots, emptyList())
        }

        val laneCursor = longArrayOf(0L, 0L)
        val lanes = IntArray(clips.size)
        val starts = LongArray(clips.size)
        val ends = LongArray(clips.size)
        val leadingGaps = LongArray(clips.size)
        val audioIn = LongArray(clips.size)
        val audioOut = LongArray(clips.size)
        val attachments = Array(clips.size) { ArrayList<ClipShaderTransitionAttachment>() }
        val windows = ArrayList<ScheduledTransitionWindow>()

        // Clip 0 starts on Lane 0
        lanes[0] = 0
        starts[0] = clips[0].gapMs.coerceAtLeast(0L)
        ends[0] = starts[0] + clips[0].durationMs.coerceAtLeast(100L)
        leadingGaps[0] = starts[0]
        laneCursor[0] = ends[0]

        for (i in 1 until clips.size) {
            val prev = clips[i - 1]
            val cur = clips[i]
            val dur = cur.durationMs.coerceAtLeast(100L)
            val prevDur = prev.durationMs.coerceAtLeast(100L)
            val trans = if (cur.gapMs == 0L) cur.incomingTransition else null

            if (trans != null) {
                val maxOverlap = (min(prevDur, dur) * 0.45).toLong().coerceAtLeast(50L)
                val overlapMs = trans.durationMs.coerceAtMost(maxOverlap)
                val targetLane = 1 - lanes[i - 1]
                val tStart = (ends[i - 1] - overlapMs).coerceAtLeast(laneCursor[targetLane])
                val actualOverlap = (ends[i - 1] - tStart).coerceAtLeast(0L)

                lanes[i] = targetLane
                starts[i] = tStart
                ends[i] = tStart + dur
                leadingGaps[i] = (tStart - laneCursor[targetLane]).coerceAtLeast(0L)
                laneCursor[targetLane] = ends[i]

                if (actualOverlap > 0L) {
                    val winStart = tStart
                    val winEnd = ends[i - 1]
                    val win = ScheduledTransitionWindow(
                        boundaryIndex = i,
                        outgoingLane = lanes[i - 1],
                        incomingLane = targetLane,
                        startMs = winStart,
                        endMs = winEnd,
                        spec = trans,
                    )
                    windows.add(win)

                    if (trans.audioCrossfade) {
                        audioOut[i - 1] = maxOf(audioOut[i - 1], actualOverlap)
                        audioIn[i] = maxOf(audioIn[i], actualOverlap)
                    }

                    // Attach GPU shader masks onto whichever clip sits on the TOP lane (Lane 1),
                    // or onto both clips for symmetric dip-to-black / dip-to-white / blur_dissolve.
                    val shaderKind = shaderKindFor(trans.type)
                    if (shaderKind != null) {
                        val outLocalStartUs = ((winStart - starts[i - 1]).coerceAtLeast(0L)) * 1000L
                        val outLocalEndUs = ((winEnd - starts[i - 1]).coerceAtLeast(1L)) * 1000L
                        val inLocalStartUs = 0L
                        val inLocalEndUs = actualOverlap * 1000L

                        when (trans.type) {
                            TransitionType.FADE_BLACK, TransitionType.FADE_WHITE, TransitionType.BLUR_DISSOLVE -> {
                                attachments[i - 1].add(
                                    ClipShaderTransitionAttachment(
                                        kind = shaderKind,
                                        localStartUs = outLocalStartUs,
                                        localEndUs = outLocalEndUs,
                                        easing = trans.easing,
                                        feather = trans.feather,
                                        isOutgoing = true,
                                        customFragment = trans.customFragment,
                                    ),
                                )
                                attachments[i].add(
                                    ClipShaderTransitionAttachment(
                                        kind = shaderKind,
                                        localStartUs = inLocalStartUs,
                                        localEndUs = inLocalEndUs,
                                        easing = trans.easing,
                                        feather = trans.feather,
                                        isOutgoing = false,
                                        customFragment = trans.customFragment,
                                    ),
                                )
                            }
                            else -> {
                                // Wipe / Iris / Custom GLSL: must run on Lane 1 (the top layer in DefaultVideoCompositor)
                                if (targetLane == 1) {
                                    // Incoming clip is on top (Lane 1): reveal 0 -> 1
                                    attachments[i].add(
                                        ClipShaderTransitionAttachment(
                                            kind = shaderKind,
                                            localStartUs = inLocalStartUs,
                                            localEndUs = inLocalEndUs,
                                            easing = trans.easing,
                                            feather = trans.feather,
                                            isOutgoing = false,
                                            customFragment = trans.customFragment,
                                        ),
                                    )
                                } else {
                                    // Outgoing clip is on top (Lane 1): wipe away 1 -> 0 to reveal Lane 0 underneath
                                    attachments[i - 1].add(
                                        ClipShaderTransitionAttachment(
                                            kind = shaderKind,
                                            localStartUs = outLocalStartUs,
                                            localEndUs = outLocalEndUs,
                                            easing = trans.easing,
                                            feather = trans.feather,
                                            isOutgoing = true,
                                            customFragment = trans.customFragment,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                val targetLane = lanes[i - 1]
                val tStart = ends[i - 1] + cur.gapMs.coerceAtLeast(0L)
                lanes[i] = targetLane
                starts[i] = tStart
                ends[i] = tStart + dur
                leadingGaps[i] = (tStart - laneCursor[targetLane]).coerceAtLeast(0L)
                laneCursor[targetLane] = ends[i]
            }
        }

        val totalDur = maxOf(laneCursor[0], laneCursor[1])
        val slots = clips.indices.map { i ->
            PlannedClipSlot(
                clipIndex = clips[i].index,
                lane = lanes[i],
                leadingGapMs = leadingGaps[i],
                timelineStartMs = starts[i],
                timelineEndMs = ends[i],
                audioFadeInMs = audioIn[i],
                audioFadeOutMs = audioOut[i],
                shaderAttachments = attachments[i],
            )
        }
        return TimelinePlan(
            usesDualLane = windows.isNotEmpty(),
            totalDurationMs = totalDur,
            slots = slots,
            windows = windows,
        )
    }

    private fun shaderKindFor(type: TransitionType): PiGlEffects.TransitionShaderKind? = when (type) {
        TransitionType.WIPE_LEFT -> PiGlEffects.TransitionShaderKind.WIPE_LEFT
        TransitionType.WIPE_RIGHT -> PiGlEffects.TransitionShaderKind.WIPE_RIGHT
        TransitionType.WIPE_UP -> PiGlEffects.TransitionShaderKind.WIPE_UP
        TransitionType.WIPE_DOWN -> PiGlEffects.TransitionShaderKind.WIPE_DOWN
        TransitionType.IRIS_IN -> PiGlEffects.TransitionShaderKind.IRIS_IN
        TransitionType.IRIS_OUT -> PiGlEffects.TransitionShaderKind.IRIS_OUT
        TransitionType.BLUR_DISSOLVE -> PiGlEffects.TransitionShaderKind.BLUR_DISSOLVE
        TransitionType.FADE_BLACK -> PiGlEffects.TransitionShaderKind.FADE_BLACK
        TransitionType.FADE_WHITE -> PiGlEffects.TransitionShaderKind.FADE_WHITE
        TransitionType.GLSL -> PiGlEffects.TransitionShaderKind.CUSTOM_GLSL
        else -> null
    }

    /** Pure JVM-testable overlay transform result for a single lane at timestamp [presentationTimeUs]. */
    data class LaneTransform(
        val x: Float = 0f,
        val y: Float = 0f,
        val scale: Float = 1f,
        val alpha: Float = 1f,
    )

    fun evaluateLaneTransform(
        lane: Int,
        presentationTimeUs: Long,
        windows: List<ScheduledTransitionWindow>,
    ): LaneTransform {
        val tMs = presentationTimeUs / 1000L
        for (w in windows) {
            if (tMs < w.startMs || tMs > w.endMs) continue
            val raw = ((presentationTimeUs - w.startMs * 1000L).toDouble() / (w.durationMs * 1000L).toDouble())
                .coerceIn(0.0, 1.0)
            val p = AudioDspMath.evaluateEasing(raw, w.spec.easing).toFloat()
            val pClamped = p.coerceIn(0f, 1f)
            val isOutgoing = lane == w.outgoingLane
            val isIncoming = lane == w.incomingLane
            if (!isOutgoing && !isIncoming) continue

            return when (w.spec.type) {
                TransitionType.CROSSFADE,
                TransitionType.BLUR_DISSOLVE -> {
                    // Always animate the TOP lane (Lane 1) so bottom (Lane 0) stays solid without double-dip transparency!
                    if (lane == 1) {
                        LaneTransform(alpha = if (isIncoming) pClamped else 1f - pClamped)
                    } else {
                        LaneTransform(alpha = 1f)
                    }
                }
                TransitionType.PUSH_LEFT -> {
                    if (isOutgoing) LaneTransform(x = -2f * p) else LaneTransform(x = 2f * (1f - p))
                }
                TransitionType.PUSH_RIGHT -> {
                    if (isOutgoing) LaneTransform(x = 2f * p) else LaneTransform(x = -2f * (1f - p))
                }
                TransitionType.PUSH_UP -> {
                    if (isOutgoing) LaneTransform(y = 2f * p) else LaneTransform(y = -2f * (1f - p))
                }
                TransitionType.PUSH_DOWN -> {
                    if (isOutgoing) LaneTransform(y = -2f * p) else LaneTransform(y = 2f * (1f - p))
                }
                TransitionType.SLIDE_LEFT -> {
                    if (w.incomingLane == 1) {
                        if (isIncoming) LaneTransform(x = 2f * (1f - p)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(x = -2f * p) else LaneTransform()
                    }
                }
                TransitionType.SLIDE_RIGHT -> {
                    if (w.incomingLane == 1) {
                        if (isIncoming) LaneTransform(x = -2f * (1f - p)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(x = 2f * p) else LaneTransform()
                    }
                }
                TransitionType.ZOOM_IN -> {
                    if (lane == 1) {
                        if (isIncoming) {
                            LaneTransform(scale = 0.82f + 0.18f * p, alpha = pClamped)
                        } else {
                            LaneTransform(scale = 1f + 0.35f * p, alpha = 1f - pClamped)
                        }
                    } else {
                        if (isIncoming) LaneTransform(scale = 0.85f + 0.15f * p) else LaneTransform(scale = 1f + 0.28f * p)
                    }
                }
                TransitionType.ZOOM_OUT -> {
                    if (lane == 1) {
                        if (isIncoming) {
                            LaneTransform(scale = 1.25f - 0.25f * p, alpha = pClamped)
                        } else {
                            LaneTransform(scale = 1f - 0.22f * p, alpha = 1f - pClamped)
                        }
                    } else {
                        if (isIncoming) LaneTransform(scale = 1.22f - 0.22f * p) else LaneTransform(scale = 1f - 0.20f * p)
                    }
                }
                // Shader-driven transitions (wipe / iris / blur_dissolve / fade_black / fade_white / glsl)
                // output alpha directly in TransitionMaskGlEffect; keep compositor OverlaySettings neutral.
                else -> LaneTransform()
            }
        }
        return LaneTransform()
    }

    /**
     * Wraps an optional base [OverlaySettings] evaluator for [lane] (`0` or `1`) with transition motion/alpha.
     */
    fun buildLaneOverlayEvaluator(
        lane: Int,
        windows: List<ScheduledTransitionWindow>,
        baseEvaluator: ((Long) -> OverlaySettings)? = null,
    ): (Long) -> OverlaySettings {
        val defaultSettings = StaticOverlaySettings.Builder().build()
        return { ptsUs ->
            val base = baseEvaluator?.invoke(ptsUs) ?: defaultSettings
            val tr = evaluateLaneTransform(lane, ptsUs, windows)
            if (tr.x == 0f && tr.y == 0f && tr.scale == 1f && tr.alpha == 1f) {
                base
            } else {
                StaticOverlaySettings.Builder()
                    .setBackgroundFrameAnchor(
                        base.backgroundFrameAnchor.first + tr.x,
                        base.backgroundFrameAnchor.second + tr.y,
                    )
                    .setOverlayFrameAnchor(base.overlayFrameAnchor.first, base.overlayFrameAnchor.second)
                    .setScale(base.scale.first * tr.scale, base.scale.second * tr.scale)
                    .setAlphaScale((base.alphaScale * tr.alpha).coerceIn(0f, 1f))
                    .setRotationDegrees(base.rotationDegrees)
                    .setHdrLuminanceMultiplier(base.hdrLuminanceMultiplier)
                    .build()
            }
        }
    }
}
