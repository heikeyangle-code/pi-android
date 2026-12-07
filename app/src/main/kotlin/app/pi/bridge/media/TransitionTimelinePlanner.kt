package app.pi.bridge.media

import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.min

/**
 * Pure JVM-testable declarative clip-to-clip transition scheduler for official Media3 1.11.1
 * dual-sequence timelines (`EditedMediaItemSequence` Lane 0 & Lane 1 + `VideoCompositorSettings`).
 *
 * Official Media3 1.11.1 invariants (verified directly against `DefaultCompositorGlProgram`,
 * `DefaultVideoCompositor`, `SequenceAssetLoader`, `OverlayMatrixProvider`, and
 * `ExternalTextureManager` / `BitmapTextureManager` bytecode):
 *  1. **Z-order**: `DefaultCompositorGlProgram.drawFrame` iterates `i = frames.size - 1 downTo 0`,
 *     so **Lane 0 (`inputId = 0`, primary) ALWAYS draws ON TOP of Lane 1 (`inputId = 1`, secondary)**.
 *     All single-layer alpha fades, wipe/iris/GLSL masks, and slide overlays MUST animate Lane 0
 *     (the top layer) while Lane 1 stays solid underneath.
 *  2. **Master clock & trailing gaps**: `DefaultVideoCompositor` terminates video composition the
 *     instant `primaryInputIndex = 0` ends and discards remaining secondary frames. Both Lane 0
 *     and Lane 1 MUST be padded with trailing gaps to [TimelinePlan.totalDurationMs] so the last
 *     clip on Lane 1 is never truncated.
 *  3. **Gap black-square suppression**: `SequenceAssetLoader.getBlankImageBitmap()` emits a
 *     `16×16` solid opaque black (`0xFF000000`) bitmap for every `addGap(...)`. Whenever a lane is
 *     outside all of its active clip slots (in a gap), its compositor `OverlaySettings` MUST return
 *     `alphaScale = 0f` so the `16×16` blank frame never appears at screen center `(W/2, H/2)`.
 *  4. **Legal anchor bounds**: `StaticOverlaySettings.Builder.setBackgroundFrameAnchor` and
 *     `setOverlayFrameAnchor` BOTH enforce `[-1.0f, +1.0f]` (`Preconditions.checkArgument`). Full
 *     off-screen translations `tx, ty in [-2.0f, +2.0f]` for `push_*` / `slide_*` are split across
 *     `backgroundFrameAnchor = (+tx/2)` and `overlayFrameAnchor = (-tx/2)`, whose net translation
 *     in `OverlayMatrixProvider` (`T(bg) * T(-ov) = T(bg - ov)`) equals exact `tx` without ever
 *     violating `[-1, 1]`.
 *  5. **Global timeline PTS**: Per-clip `GlEffect`s receive sequence-cumulative timeline
 *     `presentationTimeUs` (`offsetToAddUs` already added by `ExternalTextureManager` /
 *     `BitmapTextureManager`), so `TransitionMaskGlEffect` receives global `[windowStartUs, windowEndUs]`
 *     and passes frames through outside the window without `TimestampWrapper`.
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
        SLIDE_UP("slide_up"),
        SLIDE_DOWN("slide_down"),
        ZOOM_IN("zoom_in"),
        ZOOM_OUT("zoom_out"),
        BLUR_DISSOLVE("blur_dissolve"),
        GLSL("glsl"),
        FADE_COLOR("fade_color"),
    }

    data class TransitionSpec(
        val type: TransitionType,
        val durationMs: Long = 500L,
        val easing: String = "ease_in_out",
        val feather: Float = 0.08f,
        val audioCrossfade: Boolean = true,
        val customFragment: String? = null,
        val fadeColor: FloatArray? = null,
        val durationFromMotion: Boolean = false,
    )

    data class ClipTimingInput(
        val index: Int,
        val durationMs: Long,
        val gapMs: Long,
        val incomingTransition: TransitionSpec?,
        val srcInMs: Long = 0L,
        val srcOutMs: Long = -1L,
        /** Optional absolute timeline start position (ms); auto-derives gap / overlap / trim. */
        val atMs: Long? = null,
        /** Optional normalized motion velocity (0 = still, ~0.1..1.0 = Ken Burns/fast movement). */
        val motionVelocity: Float = 0f,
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
        /** Timeline-global start timestamp in microseconds (matches Media3 `GlEffect` PTS). */
        val windowStartUs: Long,
        /** Timeline-global end timestamp in microseconds (matches Media3 `GlEffect` PTS). */
        val windowEndUs: Long,
        val easing: String,
        val feather: Float,
        val isOutgoing: Boolean,
        val customFragment: String?,
        val fadeColor: FloatArray? = null,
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
        val srcInMs: Long = 0L,
        val srcOutMs: Long = -1L,
        val overlapMs: Long = 0L,
        /** Non-null when a subsequent clip's explicit `atMs` trimmed this clip's playable duration. */
        val trimmedDurationMs: Long? = null,
    ) {
        val durationMs: Long get() = (timelineEndMs - timelineStartMs).coerceAtLeast(0L)
    }

    data class TimelinePlan(
        val usesDualLane: Boolean,
        val totalDurationMs: Long,
        val slots: List<PlannedClipSlot>,
        val windows: List<ScheduledTransitionWindow>,
        val lane0TrailingGapMs: Long = 0L,
        val lane1TrailingGapMs: Long = 0L,
        val warnings: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("totalDurationMs", totalDurationMs)
            put("usesDualLane", usesDualLane)
            put(
                "clips",
                JSONArray().apply {
                    for (s in slots) {
                        put(
                            JSONObject().apply {
                                put("index", s.clipIndex)
                                put("lane", s.lane)
                                put("startMs", s.timelineStartMs)
                                put("endMs", s.timelineEndMs)
                                put("timelineStartMs", s.timelineStartMs)
                                put("timelineEndMs", s.timelineEndMs)
                                put("durationMs", s.durationMs)
                                put("srcInMs", s.srcInMs)
                                put("srcOutMs", if (s.srcOutMs > s.srcInMs) s.srcOutMs else s.srcInMs + s.durationMs)
                                put("overlapMs", s.overlapMs)
                                if (s.audioFadeInMs > 0L) put("audioFadeInMs", s.audioFadeInMs)
                                if (s.audioFadeOutMs > 0L) put("audioFadeOutMs", s.audioFadeOutMs)
                            },
                        )
                    }
                },
            )
            put(
                "transitions",
                JSONArray().apply {
                    for (w in windows) {
                        put(
                            JSONObject().apply {
                                put("boundaryIndex", w.boundaryIndex)
                                put("fromClip", w.boundaryIndex - 1)
                                put("toClip", w.boundaryIndex)
                                put("type", w.spec.type.wire)
                                put("startMs", w.startMs)
                                put("endMs", w.endMs)
                                put("durationMs", w.durationMs)
                                put("easing", w.spec.easing)
                            },
                        )
                    }
                },
            )
        }
    }

    fun parseTransition(raw: Any?, label: String): TransitionSpec? {
        if (raw == null || raw === JSONObject.NULL) return null
        if (raw is String) {
            val s = raw.trim()
            if (s.isEmpty() || s.equals("none", ignoreCase = true)) return null
            if (s.startsWith("#")) {
                val rgb = PiGlEffects.parseRgbHex(s, label)
                return TransitionSpec(type = TransitionType.FADE_COLOR, fadeColor = rgb)
            }
            return TransitionSpec(type = parseType(s, label))
        }
        val obj = raw as? JSONObject
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 必须是转场名称字符串或配置对象。"))
        val fadeColorHex = obj.optString("fadeColor").trim()
            .ifEmpty { obj.optString("fade_to").trim() }
            .ifEmpty { obj.optString("color").trim() }
        val rawTypeStr = obj.optString("type").trim()
        val effectiveTypeStr = if (rawTypeStr.isEmpty() && fadeColorHex.isNotEmpty()) "fade_color" else rawTypeStr
        if (effectiveTypeStr.isEmpty() || effectiveTypeStr.equals("none", ignoreCase = true)) return null
        var type = parseType(effectiveTypeStr, "$label.type")
        val fadeColor = if (fadeColorHex.isNotEmpty()) {
            if (type == TransitionType.FADE_BLACK || type == TransitionType.FADE_WHITE) {
                type = TransitionType.FADE_COLOR
            }
            PiGlEffects.parseRgbHex(fadeColorHex, "$label.fadeColor")
        } else if (type == TransitionType.FADE_COLOR) {
            floatArrayOf(0f, 0f, 0f)
        } else {
            null
        }
        val durationFromMotion = obj.optBoolean("durationFromMotion", false)
        val durationMs = obj.optLong("durationMs", 500L)
        if (durationMs < 50L || durationMs > 5000L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.durationMs 必须在 50..5000 ms 之间。"))
        }
        val easing = obj.optString("easing").trim()
            .ifEmpty { obj.optString("curve").trim() }
            .ifEmpty { "ease_in_out" }
        if (!AudioDspMath.isValidEasingSpec(easing)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.easing 不支持：'$easing'。"))
        }
        val feather = obj.optDouble("feather", 0.08).toFloat().let { if (it.isNaN()) 0.08f else it.coerceIn(0.005f, 0.5f) }
        val audioCrossfade = obj.optBoolean("audioCrossfade", true)
        val fragment = if (obj.isNull("fragment")) null else obj.optString("fragment").trim().takeIf { it.isNotEmpty() }
        if (type == TransitionType.GLSL && fragment == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.type='glsl' 时必须提供 fragment 着色器源码。"))
        }
        return TransitionSpec(
            type = type,
            durationMs = durationMs,
            easing = easing,
            feather = feather,
            audioCrossfade = audioCrossfade,
            customFragment = fragment,
            fadeColor = fadeColor,
            durationFromMotion = durationFromMotion,
        )
    }

    private fun parseType(raw: String, label: String): TransitionType =
        when (raw.trim().lowercase(Locale.US)) {
            "crossfade", "dissolve", "fade" -> TransitionType.CROSSFADE
            "fade_black", "dip_black", "dip_to_black" -> TransitionType.FADE_BLACK
            "fade_white", "dip_white", "dip_to_white" -> TransitionType.FADE_WHITE
            "fade_color", "fade_to", "dip_color", "dip_to_color" -> TransitionType.FADE_COLOR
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
            "slide_up" -> TransitionType.SLIDE_UP
            "slide_down" -> TransitionType.SLIDE_DOWN
            "zoom_in", "zoom" -> TransitionType.ZOOM_IN
            "zoom_out" -> TransitionType.ZOOM_OUT
            "blur_dissolve", "blur" -> TransitionType.BLUR_DISSOLVE
            "glsl" -> TransitionType.GLSL
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label 不支持转场类型：'$raw'（支持 crossfade / fade_black / fade_white / fade_color / wipe_left|right|up|down / iris_in|out / push_left|right|up|down / slide_left|right|up|down / zoom_in|out / blur_dissolve / glsl）。",
                ),
            )
        }

    /**
     * Derives natural cinematic transition duration (320..900ms) from adjacent clip lengths & motion
     * velocity when `durationFromMotion: true` is requested.
     */
    internal fun computeDurationFromMotion(prevDurMs: Long, curDurMs: Long, prevVelocity: Float, curVelocity: Float): Long {
        val avgVel = ((prevVelocity.coerceAtLeast(0f) + curVelocity.coerceAtLeast(0f)) * 0.5f).coerceIn(0f, 1.5f)
        val minDur = min(prevDurMs, curDurMs).coerceAtLeast(500L)
        // Calm shots (low velocity, longer clips) -> ~700-900ms; brisk cuts (high velocity / short clips) -> ~320-480ms.
        val baseFromDur = (minDur * 0.16).toLong().coerceIn(320L, 850L)
        val velocityScale = (1.0 - avgVel * 0.42).coerceIn(0.45, 1.15)
        return (baseFromDur * velocityScale).toLong().coerceIn(300L, 950L)
    }

    /**
     * Pure-JVM-testable resolver for overlay `attachToClip` + `offsetMs` + optional `durationMs` / `anchorTo`
     * (`"start"` default or `"end"`), returning exact `(startMs, endMs)` in global timeline ms.
     */
    fun resolveAttachedOverlayWindow(
        attachToClip: Int,
        offsetMs: Long = 0L,
        durationMs: Long? = null,
        anchorTo: String = "start",
        slots: List<PlannedClipSlot>,
        label: String = "overlay",
    ): Pair<Long, Long> {
        val slot = slots.firstOrNull { it.clipIndex == attachToClip }
            ?: slots.getOrNull(attachToClip)
            ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "$label.attachToClip($attachToClip) 超出 clips 范围（0..${(slots.size - 1).coerceAtLeast(0)}）。",
                    stage = "validation",
                ),
            )
        val isEndAnchor = anchorTo.trim().lowercase(Locale.US) == "end"
        val startMs = if (isEndAnchor) {
            (slot.timelineEndMs + offsetMs - (durationMs ?: 0L)).coerceAtLeast(0L)
        } else {
            (slot.timelineStartMs + offsetMs).coerceAtLeast(0L)
        }
        val endMs = when {
            durationMs != null && durationMs > 0L -> startMs + durationMs
            isEndAnchor -> (slot.timelineEndMs + offsetMs).coerceAtLeast(startMs)
            else -> slot.timelineEndMs.coerceAtLeast(startMs)
        }
        return startMs to endMs
    }

    /**
     * Plans exact single-lane or alternating dual-lane placement for [clips], honoring `gapMs`,
     * transitions (`fade_color` / `durationFromMotion`), and absolute timeline placement (`atMs`).
     */
    fun plan(clips: List<ClipTimingInput>): TimelinePlan {
        if (clips.isEmpty()) return TimelinePlan(false, 0L, emptyList(), emptyList())
        val planWarnings = ArrayList<String>()
        val hasAnyAtMs = clips.any { it.atMs != null }
        val hasAnyTransition = clips.drop(1).any { it.incomingTransition != null && it.gapMs == 0L }
        if (!hasAnyTransition && !hasAnyAtMs) {
            var cursor = 0L
            val slots = clips.map { c ->
                val start = cursor + c.gapMs.coerceAtLeast(0L)
                val end = start + c.durationMs.coerceAtLeast(0L)
                cursor = end
                PlannedClipSlot(
                    clipIndex = c.index,
                    lane = 0,
                    leadingGapMs = c.gapMs.coerceAtLeast(0L),
                    timelineStartMs = start,
                    timelineEndMs = end,
                    audioFadeInMs = 0L,
                    audioFadeOutMs = 0L,
                    shaderAttachments = emptyList(),
                    srcInMs = c.srcInMs,
                    srcOutMs = if (c.srcOutMs > c.srcInMs) c.srcOutMs else c.srcInMs + c.durationMs.coerceAtLeast(0L),
                    overlapMs = 0L,
                )
            }
            return TimelinePlan(false, cursor, slots, emptyList(), warnings = planWarnings)
        }

        val laneCursor = longArrayOf(0L, 0L)
        val lanes = IntArray(clips.size)
        val starts = LongArray(clips.size)
        val ends = LongArray(clips.size)
        val leadingGaps = LongArray(clips.size)
        val audioIn = LongArray(clips.size)
        val audioOut = LongArray(clips.size)
        val overlaps = LongArray(clips.size)
        val trimmedDurs = arrayOfNulls<Long>(clips.size)
        val attachments = Array(clips.size) { ArrayList<ClipShaderTransitionAttachment>() }
        val windows = ArrayList<ScheduledTransitionWindow>()

        // Clip 0 starts on Lane 0 (top lane in Media3 DefaultCompositorGlProgram)
        lanes[0] = 0
        starts[0] = (clips[0].atMs ?: clips[0].gapMs).coerceAtLeast(0L)
        ends[0] = starts[0] + clips[0].durationMs.coerceAtLeast(100L)
        leadingGaps[0] = starts[0]
        laneCursor[0] = ends[0]

        for (i in 1 until clips.size) {
            val prev = clips[i - 1]
            val cur = clips[i]
            val dur = cur.durationMs.coerceAtLeast(100L)
            val prevDur = (ends[i - 1] - starts[i - 1]).coerceAtLeast(100L)
            val explicitAt = cur.atMs?.coerceAtLeast(0L)

            val rawTrans = if (explicitAt != null && explicitAt > ends[i - 1]) {
                null
            } else if (cur.gapMs == 0L || explicitAt != null) {
                cur.incomingTransition
            } else {
                null
            }
            val trans = rawTrans?.let { t ->
                if (t.durationFromMotion) {
                    val autoDur = computeDurationFromMotion(prevDur, dur, prev.motionVelocity, cur.motionVelocity)
                    t.copy(durationMs = autoDur)
                } else {
                    t
                }
            }

            if (trans != null) {
                val maxOverlap = (min(prevDur, dur) * 0.45).toLong().coerceAtLeast(50L)
                val targetLane = 1 - lanes[i - 1]
                val desiredStart = if (explicitAt != null) {
                    val requestedOverlap = (ends[i - 1] - explicitAt).coerceAtLeast(0L)
                    if (requestedOverlap > maxOverlap) {
                        // Trim previous clip slightly so clip[i] still lands at explicitAt while overlap <= 45%.
                        val newPrevEnd = (explicitAt + maxOverlap).coerceAtLeast(starts[i - 1] + 100L)
                        if (newPrevEnd < ends[i - 1]) {
                            ends[i - 1] = newPrevEnd
                            laneCursor[lanes[i - 1]] = newPrevEnd
                            trimmedDurs[i - 1] = newPrevEnd - starts[i - 1]
                            planWarnings.add("clips[$i].atMs=${explicitAt}ms 超出最大转场重叠，已自动裁短 clips[${i - 1}] 至 ${trimmedDurs[i - 1]}ms。")
                        }
                    }
                    explicitAt.coerceAtLeast(laneCursor[targetLane])
                } else {
                    val overlapMs = trans.durationMs.coerceAtMost(maxOverlap)
                    (ends[i - 1] - overlapMs).coerceAtLeast(laneCursor[targetLane])
                }
                val tStart = desiredStart.coerceAtLeast(laneCursor[targetLane])
                val actualOverlap = (ends[i - 1] - tStart).coerceAtLeast(0L)

                lanes[i] = targetLane
                starts[i] = tStart
                ends[i] = tStart + dur
                overlaps[i] = actualOverlap
                leadingGaps[i] = (tStart - laneCursor[targetLane]).coerceAtLeast(0L)
                laneCursor[targetLane] = ends[i]

                if (actualOverlap > 0L) {
                    val winStart = tStart
                    val winEnd = ends[i - 1]
                    val winStartUs = winStart * 1000L
                    val winEndUs = winEnd * 1000L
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

                    // Attach GPU shader masks using TIMELINE-GLOBAL timestamps (Media3 shifts
                    // per-clip GlEffect PTS by offsetToAddUs before calling drawFrame!).
                    val shaderKind = shaderKindFor(trans.type)
                    if (shaderKind != null) {
                        when (trans.type) {
                            TransitionType.FADE_BLACK,
                            TransitionType.FADE_WHITE,
                            TransitionType.FADE_COLOR,
                            TransitionType.BLUR_DISSOLVE -> {
                                attachments[i - 1].add(
                                    ClipShaderTransitionAttachment(
                                        kind = shaderKind,
                                        windowStartUs = winStartUs,
                                        windowEndUs = winEndUs,
                                        easing = trans.easing,
                                        feather = trans.feather,
                                        isOutgoing = true,
                                        customFragment = trans.customFragment,
                                        fadeColor = trans.fadeColor,
                                    ),
                                )
                                attachments[i].add(
                                    ClipShaderTransitionAttachment(
                                        kind = shaderKind,
                                        windowStartUs = winStartUs,
                                        windowEndUs = winEndUs,
                                        easing = trans.easing,
                                        feather = trans.feather,
                                        isOutgoing = false,
                                        customFragment = trans.customFragment,
                                        fadeColor = trans.fadeColor,
                                    ),
                                )
                            }
                            else -> {
                                // Wipe / Iris / Custom GLSL: MUST run on Lane 0 (the TOP layer in
                                // Media3 DefaultCompositorGlProgram.drawFrame!) so its alpha reveals
                                // Lane 1 underneath.
                                if (targetLane == 0) {
                                    attachments[i].add(
                                        ClipShaderTransitionAttachment(
                                            kind = shaderKind,
                                            windowStartUs = winStartUs,
                                            windowEndUs = winEndUs,
                                            easing = trans.easing,
                                            feather = trans.feather,
                                            isOutgoing = false,
                                            customFragment = trans.customFragment,
                                            fadeColor = trans.fadeColor,
                                        ),
                                    )
                                } else {
                                    attachments[i - 1].add(
                                        ClipShaderTransitionAttachment(
                                            kind = shaderKind,
                                            windowStartUs = winStartUs,
                                            windowEndUs = winEndUs,
                                            easing = trans.easing,
                                            feather = trans.feather,
                                            isOutgoing = true,
                                            customFragment = trans.customFragment,
                                            fadeColor = trans.fadeColor,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                val targetLane = lanes[i - 1]
                val tStart = if (explicitAt != null) {
                    if (explicitAt < ends[i - 1]) {
                        val trimmedEnd = explicitAt.coerceAtLeast(starts[i - 1] + 100L)
                        ends[i - 1] = trimmedEnd
                        laneCursor[targetLane] = trimmedEnd
                        trimmedDurs[i - 1] = trimmedEnd - starts[i - 1]
                        planWarnings.add("clips[$i].atMs=${explicitAt}ms 早于前片段结束点，已自动裁短 clips[${i - 1}] 至 ${trimmedDurs[i - 1]}ms。")
                        trimmedEnd
                    } else {
                        explicitAt
                    }
                } else {
                    ends[i - 1] + cur.gapMs.coerceAtLeast(0L)
                }
                lanes[i] = targetLane
                starts[i] = tStart
                ends[i] = tStart + dur
                leadingGaps[i] = (tStart - laneCursor[targetLane]).coerceAtLeast(0L)
                laneCursor[targetLane] = ends[i]
            }
        }

        val totalDur = maxOf(laneCursor[0], laneCursor[1])
        val slots = clips.indices.map { i ->
            val slotDur = (ends[i] - starts[i]).coerceAtLeast(0L)
            val srcIn = clips[i].srcInMs
            val srcOut = if (trimmedDurs[i] != null) {
                srcIn + slotDur
            } else if (clips[i].srcOutMs > srcIn) {
                clips[i].srcOutMs
            } else {
                srcIn + slotDur
            }
            PlannedClipSlot(
                clipIndex = clips[i].index,
                lane = lanes[i],
                leadingGapMs = leadingGaps[i],
                timelineStartMs = starts[i],
                timelineEndMs = ends[i],
                audioFadeInMs = audioIn[i],
                audioFadeOutMs = audioOut[i],
                shaderAttachments = attachments[i],
                srcInMs = srcIn,
                srcOutMs = srcOut,
                overlapMs = overlaps[i],
                trimmedDurationMs = trimmedDurs[i],
            )
        }
        return TimelinePlan(
            usesDualLane = windows.isNotEmpty(),
            totalDurationMs = totalDur,
            slots = slots,
            windows = windows,
            lane0TrailingGapMs = (totalDur - laneCursor[0]).coerceAtLeast(0L),
            lane1TrailingGapMs = (totalDur - laneCursor[1]).coerceAtLeast(0L),
            warnings = planWarnings,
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
        TransitionType.FADE_COLOR -> PiGlEffects.TransitionShaderKind.FADE_COLOR
        TransitionType.GLSL -> PiGlEffects.TransitionShaderKind.CUSTOM_GLSL
        else -> null
    }

    /**
     * Pure JVM-testable overlay transform result for a single lane at timestamp [presentationTimeUs].
     * [x] and [y] are net NDC translations in `[-2f, +2f]` (split legally across
     * `backgroundFrameAnchor` and `overlayFrameAnchor` in `[-1f, +1f]` when building
     * [StaticOverlaySettings]).
     */
    data class LaneTransform(
        val x: Float = 0f,
        val y: Float = 0f,
        val scale: Float = 1f,
        val alpha: Float = 1f,
    )

    /** True when [presentationTimeUs] falls inside an active clip (not a Gap) on [lane]. */
    private fun hasActiveClipAt(
        lane: Int,
        presentationTimeUs: Long,
        slots: List<PlannedClipSlot>,
    ): Boolean {
        if (slots.isEmpty()) return true
        for (slot in slots) {
            if (slot.lane != lane) continue
            val sUs = slot.timelineStartMs * 1000L
            val eUs = slot.timelineEndMs * 1000L
            if (presentationTimeUs in sUs..eUs) return true
        }
        return false
    }

    fun evaluateLaneTransform(
        lane: Int,
        presentationTimeUs: Long,
        windows: List<ScheduledTransitionWindow>,
        slots: List<PlannedClipSlot> = emptyList(),
    ): LaneTransform {
        for (w in windows) {
            val wStartUs = w.startMs * 1000L
            val wEndUs = w.endMs * 1000L
            if (presentationTimeUs < wStartUs || presentationTimeUs > wEndUs) continue
            val raw = ((presentationTimeUs - wStartUs).toDouble() / (w.durationMs * 1000L).toDouble())
                .coerceIn(0.0, 1.0)
            val p = AudioDspMath.evaluateEasing(raw, w.spec.easing).toFloat()
            val pClamped = p.coerceIn(0f, 1f)
            val isOutgoing = lane == w.outgoingLane
            val isIncoming = lane == w.incomingLane
            if (!isOutgoing && !isIncoming) continue

            // Remember Media3 Z-order: Lane 0 (inputId = 0) draws ON TOP of Lane 1 (inputId = 1)!
            return when (w.spec.type) {
                TransitionType.CROSSFADE,
                TransitionType.BLUR_DISSOLVE -> {
                    if (lane == 0) {
                        LaneTransform(alpha = if (isIncoming) pClamped else 1f - pClamped)
                    } else {
                        LaneTransform(alpha = 1f)
                    }
                }
                TransitionType.FADE_BLACK,
                TransitionType.FADE_WHITE,
                TransitionType.FADE_COLOR -> {
                    // Outgoing dips to black/white/color in [0..0.5), incoming rises in [0.5..1].
                    // Switch TOP lane (Lane 0) cleanly at midpoint p=0.5 so it never occludes Lane 1.
                    if (lane == 0) {
                        val visible = if (isOutgoing) raw < 0.5 else raw >= 0.5
                        LaneTransform(alpha = if (visible) 1f else 0f)
                    } else {
                        LaneTransform(alpha = 1f)
                    }
                }
                TransitionType.PUSH_LEFT -> {
                    val tx = if (isOutgoing) -2f * pClamped else 2f * (1f - pClamped)
                    LaneTransform(x = tx)
                }
                TransitionType.PUSH_RIGHT -> {
                    val tx = if (isOutgoing) 2f * pClamped else -2f * (1f - pClamped)
                    LaneTransform(x = tx)
                }
                TransitionType.PUSH_UP -> {
                    val ty = if (isOutgoing) 2f * pClamped else -2f * (1f - pClamped)
                    LaneTransform(y = ty)
                }
                TransitionType.PUSH_DOWN -> {
                    val ty = if (isOutgoing) -2f * pClamped else 2f * (1f - pClamped)
                    LaneTransform(y = ty)
                }
                TransitionType.SLIDE_LEFT -> {
                    if (w.incomingLane == 0) {
                        if (isIncoming) LaneTransform(x = 2f * (1f - pClamped)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(x = -2f * pClamped) else LaneTransform()
                    }
                }
                TransitionType.SLIDE_RIGHT -> {
                    if (w.incomingLane == 0) {
                        if (isIncoming) LaneTransform(x = -2f * (1f - pClamped)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(x = 2f * pClamped) else LaneTransform()
                    }
                }
                TransitionType.SLIDE_UP -> {
                    if (w.incomingLane == 0) {
                        if (isIncoming) LaneTransform(y = -2f * (1f - pClamped)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(y = 2f * pClamped) else LaneTransform()
                    }
                }
                TransitionType.SLIDE_DOWN -> {
                    if (w.incomingLane == 0) {
                        if (isIncoming) LaneTransform(y = 2f * (1f - pClamped)) else LaneTransform()
                    } else {
                        if (isOutgoing) LaneTransform(y = -2f * pClamped) else LaneTransform()
                    }
                }
                TransitionType.ZOOM_IN -> {
                    if (lane == 0) {
                        if (isIncoming) {
                            LaneTransform(scale = 0.82f + 0.18f * pClamped, alpha = pClamped)
                        } else {
                            LaneTransform(scale = 1f + 0.35f * pClamped, alpha = 1f - pClamped)
                        }
                    } else {
                        if (isIncoming) LaneTransform(scale = 0.85f + 0.15f * pClamped) else LaneTransform(scale = 1f + 0.28f * pClamped)
                    }
                }
                TransitionType.ZOOM_OUT -> {
                    if (lane == 0) {
                        if (isIncoming) {
                            LaneTransform(scale = 1.25f - 0.25f * pClamped, alpha = pClamped)
                        } else {
                            LaneTransform(scale = 1f - 0.22f * pClamped, alpha = 1f - pClamped)
                        }
                    } else {
                        if (isIncoming) LaneTransform(scale = 1.22f - 0.22f * pClamped) else LaneTransform(scale = 1f - 0.20f * pClamped)
                    }
                }
                // Shader-driven transitions (wipe_* / iris_* / glsl) output alpha directly in
                // TransitionMaskGlEffect on Lane 0 (top); keep compositor OverlaySettings neutral.
                else -> LaneTransform()
            }
        }
        // Outside transition windows: hide any lane currently in a Media3 Gap (`16×16` opaque black
        // blank bitmap from SequenceAssetLoader) so it NEVER renders a black square at screen center!
        if (!hasActiveClipAt(lane, presentationTimeUs, slots)) {
            return LaneTransform(alpha = 0f)
        }
        return LaneTransform()
    }

    /**
     * Splits a net translation [tx] (in `[-2f, +2f]`) across legal Media3 `backgroundFrameAnchor`
     * and `overlayFrameAnchor` pairs (both strictly clamped to `[-1f, +1f]`), preserving exact
     * `bg - ov = (baseBg - baseOv) + tx` in `OverlayMatrixProvider`.
     */
    internal fun splitAnchors(baseBg: Float, baseOv: Float, delta: Float): Pair<Float, Float> {
        val bg = (baseBg + delta * 0.5f).coerceIn(-1f, 1f)
        val residual = delta - (bg - baseBg)
        val ov = (baseOv - residual).coerceIn(-1f, 1f)
        return bg to ov
    }

    /**
     * Wraps an optional base [OverlaySettings] evaluator for [lane] (`0` or `1`) with transition
     * motion/alpha and automatic Gap suppression (`alpha = 0f`).
     */
    fun buildLaneOverlayEvaluator(
        lane: Int,
        windows: List<ScheduledTransitionWindow>,
        baseEvaluator: ((Long) -> OverlaySettings)? = null,
        slots: List<PlannedClipSlot> = emptyList(),
    ): (Long) -> OverlaySettings {
        val defaultSettings = StaticOverlaySettings.Builder().build()
        val hiddenSettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
        return { ptsUs ->
            val base = baseEvaluator?.invoke(ptsUs) ?: defaultSettings
            val tr = evaluateLaneTransform(lane, ptsUs, windows, slots)
            when {
                tr.alpha <= 0f -> hiddenSettings
                tr.x == 0f && tr.y == 0f && tr.scale == 1f && tr.alpha == 1f -> base
                else -> {
                    val (bgX, ovX) = splitAnchors(base.backgroundFrameAnchor.first, base.overlayFrameAnchor.first, tr.x)
                    val (bgY, ovY) = splitAnchors(base.backgroundFrameAnchor.second, base.overlayFrameAnchor.second, tr.y)
                    StaticOverlaySettings.Builder()
                        .setBackgroundFrameAnchor(bgX, bgY)
                        .setOverlayFrameAnchor(ovX, ovY)
                        .setScale(base.scale.first * tr.scale, base.scale.second * tr.scale)
                        .setAlphaScale((base.alphaScale * tr.alpha).coerceIn(0f, 1f))
                        .setRotationDegrees(base.rotationDegrees)
                        .setHdrLuminanceMultiplier(base.hdrLuminanceMultiplier)
                        .build()
                }
            }
        }
    }
}
