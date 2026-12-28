package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.webkit.WebView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.SpeedParameters
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.Size as Media3Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultVideoFrameProcessor
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong


/**
 * Media3 Transformer composition builder, overlay lane planner, and error/result formatters
 * extracted from [PiStudioEngine].
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioMedia3Pipeline {

    private val SIZING_EFFECT_TYPES = setOf("crop", "scale_rotate", "blur_bg", "lanczos")

    /**
     * Only pixel-independent linear color effects may run after an early downscale without
     * changing semantics: Media3 implements them as RgbMatrix, which commutes with bilinear
     * resampling. Nonlinear effects (HSL/LUT), blurs and geometric effects stay at source
     * resolution and keep the original pass order.
     */
    private val EARLY_DOWNSCALE_SAFE_EFFECT_TYPES = setOf("brightness", "contrast", "rgb", "filter")

    internal fun probeDisplayDimensions(probe: StudioSmartPlanner.StreamProbe): Pair<Int, Int> {
        val rot = ((probe.rotation % 180) + 180) % 180
        return if (rot == 90) probe.height to probe.width else probe.width to probe.height
    }

    /**
     * Returns true when inserting `Presentation` downscaling BEFORE global color pre-effects
     * preserves output framing while cutting fragment shader pixel work (e.g. 4K -> 1080p = 1/4).
     */
    internal fun shouldDownscaleBeforeEffects(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        globalPreEffects: List<StudioMedia3Effects.VideoEffectSpec>,
        useMultiTrackCompositor: Boolean,
        endsWithExactCanvasLanczos: Boolean,
    ): Boolean {
        if (useMultiTrackCompositor || endsWithExactCanvasLanczos || globalPreEffects.isEmpty() || ir.videoClips.isEmpty()) {
            return false
        }
        if (globalPreEffects.any { it.type !in EARLY_DOWNSCALE_SAFE_EFFECT_TYPES }) return false
        if (ir.videoClips.any { clip -> clip.videoEffects.any { it.type in SIZING_EFFECT_TYPES || it.type == "fps" } }) {
            return false
        }
        if (plan.clipProbes.size != ir.videoClips.size) return false
        val targetPixels = ir.width.toLong() * ir.height.toLong()
        if (targetPixels <= 0L) return false
        return plan.clipProbes.all { p ->
            if (!p.valid || !p.hasVideo) return@all false
            val (dw, dh) = probeDisplayDimensions(p)
            dw.toLong() * dh.toLong() > (targetPixels * 115L / 100L)
        }
    }

    /**
     * Returns true when a trailing global `Presentation` would be a 1:1 identity blit (all clips
     * are native video matching output display dimensions, with no gaps, images, or sizing effects).
     */
    internal fun canSkipIdentityPresentation(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        useMultiTrackCompositor: Boolean,
        globalChangesSize: Boolean,
        endsWithExactCanvasLanczos: Boolean,
        hasGapsOrImages: Boolean,
    ): Boolean {
        if (useMultiTrackCompositor || globalChangesSize || endsWithExactCanvasLanczos || hasGapsOrImages) {
            return false
        }
        if (ir.videoClips.isEmpty()) return false
        if (plan.clipProbes.size != ir.videoClips.size) return false
        for (i in ir.videoClips.indices) {
            val clip = ir.videoClips[i]
            val probe = plan.clipProbes[i]
            if (clip.isImage) return false
            if (clip.videoEffects.any { it.type in SIZING_EFFECT_TYPES }) return false
            if (!probe.valid || !probe.hasVideo) return false
            val (dw, dh) = probeDisplayDimensions(probe)
            if (dw != ir.width || dh != ir.height) return false
        }
        return true
    }

    /**
     * JSON map of video clip id -> [displayWidth, displayHeight] (rotation-aware) so the WebView
     * shim can resolve object-fit/object-position for <video> elements whose pixels are rendered
     * by Media3 outside the DOM.
     */
    internal fun buildVideoNaturalJson(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
    ): String {
        if (ir.videoClips.isEmpty()) return ""
        val out = JSONObject()
        for (i in ir.videoClips.indices) {
            val clip = ir.videoClips[i]
            if (clip.isImage) continue
            val probe = plan.clipProbes.getOrNull(i) ?: continue
            if (!probe.valid || !probe.hasVideo || probe.width <= 0 || probe.height <= 0) continue
            val rot = ((probe.rotation % 180) + 180) % 180
            val w = if (rot == 90) probe.height else probe.width
            val h = if (rot == 90) probe.width else probe.height
            val id = clip.id
            if (id.isNotBlank()) out.put(id, JSONArray().put(w).put(h))
        }
        return if (out.length() > 0) out.toString() else ""
    }

    /**
     * Resolves a clip's actual timeline duration using explicit duration -> trimmed `outMs - inMs` ->
     * probed media duration before falling back to 3s (images/unprobed), preventing bogus black-screen
     * trailing padding when a video clip >3s omits explicit `durationMs`.
     */
    internal fun effectiveClipDurationMs(
        clip: StudioTimelineIr.VideoClipIr,
        probe: StudioSmartPlanner.StreamProbe?,
    ): Long {
        if (clip.durationMs != null && clip.durationMs > 0L) return clip.durationMs
        if (clip.outMs != null && clip.outMs > clip.inMs) {
            return StudioMedia3Effects.computeSpeedMappedDurationMs(
                rawDurationMs = clip.outMs - clip.inMs,
                baseSpeed = clip.speed,
                segments = clip.speedSegments,
            )
        }
        if (probe != null && probe.valid && probe.durationMs > 0L) {
            return StudioMedia3Effects.computeSpeedMappedDurationMs(
                rawDurationMs = (probe.durationMs - clip.inMs).coerceAtLeast(1L),
                baseSpeed = clip.speed,
                segments = clip.speedSegments,
            )
        }
        return 3000L
    }

    internal data class VideoLaneClip(
        val clip: StudioTimelineIr.VideoClipIr,
        val probe: StudioSmartPlanner.StreamProbe?,
        val startMs: Long,
        val endMs: Long,
    )

    internal fun isFullFrameRect(rect: StudioTimelineIr.NormalizedRect?): Boolean {
        if (rect == null) return true
        return abs(rect.x) < 1e-3f &&
            abs(rect.y) < 1e-3f &&
            abs(rect.w - 1f) < 1e-3f &&
            abs(rect.h - 1f) < 1e-3f
    }

    /**
     * Partitions video clips into non-overlapping Media3 [EditedMediaItemSequence] lanes ordered
     * from bottom (`zIndex` lowest) to top (`zIndex` highest) so overlapping PiP/split-screen clips
     * composite simultaneously via native Media3 [VideoCompositorSettings].
     */
    internal fun assignVideoOverlayLanes(
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?>,
    ): List<List<VideoLaneClip>> {
        if (clips.isEmpty()) return emptyList()
        val entries = clips.mapIndexed { idx, clip ->
            val probe = probes.getOrNull(idx)
            val start = clip.timelineStartMs.coerceAtLeast(0L)
            val dur = effectiveClipDurationMs(clip, probe).coerceAtLeast(1L)
            VideoLaneClip(clip = clip, probe = probe, startMs = start, endMs = start + dur)
        }.sortedWith(compareBy<VideoLaneClip> { it.clip.zIndex }.thenBy { it.startMs })

        val lanes = ArrayList<MutableList<VideoLaneClip>>()
        val laneZ = ArrayList<Int>()
        for (entry in entries) {
            var placed = false
            for (i in lanes.indices) {
                if (laneZ[i] == entry.clip.zIndex && entry.startMs >= lanes[i].last().endMs - 16L) {
                    lanes[i].add(entry)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lanes.add(mutableListOf(entry))
                laneZ.add(entry.clip.zIndex)
            }
        }
        return lanes
    }

    internal data class OverlayNdcGeometry(
        val ndcX: Float,
        val ndcY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val alpha: Float,
    )

    internal fun computeOverlayNdcGeometry(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float = 1f,
        scaleToRect: Boolean = false,
    ): OverlayNdcGeometry {
        val r = rect ?: StudioTimelineIr.NormalizedRect()
        val w = r.w.coerceIn(0.01f, 1f)
        val h = r.h.coerceIn(0.01f, 1f)
        val cx = (r.x + w * 0.5f).coerceIn(0f, 1f)
        val cy = (r.y + h * 0.5f).coerceIn(0f, 1f)
        return OverlayNdcGeometry(
            ndcX = cx * 2f - 1f,
            ndcY = 1f - cy * 2f,
            scaleX = if (scaleToRect) w else 1f,
            scaleY = if (scaleToRect) h else 1f,
            alpha = alpha.coerceIn(0f, 1f),
        )
    }

    /**
     * Maps a normalized UI box `(0..1, top-left origin)` to Media3 OpenGL NDC [StaticOverlaySettings].
     *
     * Note: Media3's `OverlayMatrixProvider` already multiplies the quad by
     * `(overlaySize.width / backgroundSize.width, overlaySize.height / backgroundSize.height)`.
     * When a clip already applies `Presentation(boxW, boxH)`, `scaleToRect` MUST be `false`
     * (`scale = (1f, 1f)`) so the clip is not double-scaled!
     */
    internal fun rectToMedia3OverlaySettings(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float = 1f,
        scaleToRect: Boolean = false,
    ): StaticOverlaySettings {
        val g = computeOverlayNdcGeometry(rect, alpha, scaleToRect)
        return StaticOverlaySettings.Builder()
            .setScale(g.scaleX, g.scaleY)
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(g.ndcX, g.ndcY)
            .setAlphaScale(g.alpha)
            .build()
    }

    /**
     * Chooses Media3's native HDR mode:
     * - Tone-maps 10-bit HLG/PQ HDR inputs to SDR via OpenGL whenever SDR HTML graphics, static
     *   images, or mixed SDR/HDR clips coexist (preventing washed-out colors and codec mismatches).
     * - Preserves native HDR (`HDR_MODE_KEEP_HDR`) for pure HDR video timelines.
     */
    internal fun resolveCompositionHdrMode(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StudioSmartPlanner.StreamProbe?>,
        hasMultiLaneOverlay: Boolean = false,
    ): Int {
        val hasSdrOnlyEffects = ir.videoEffects.any { it.requiresSdrToneMap() } ||
            ir.videoClips.any { c -> c.videoEffects.any { it.requiresSdrToneMap() } }
        when (ir.hdrMode) {
            "tone_map" -> return Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            "tone_map_mediacodec" -> return Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
            "keep" -> if (!hasSdrOnlyEffects) return Composition.HDR_MODE_KEEP_HDR
        }
        val retainUltraHdrActive = ir.retainUltraHdr &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ir.videoClips.any { it.isImage }
        val hasHdrVideo = probes.any { p ->
            p != null && p.valid && p.hasVideo &&
                (p.colorTransfer == C.COLOR_TRANSFER_HLG || p.colorTransfer == C.COLOR_TRANSFER_ST2084)
        }
        if (!hasHdrVideo && !retainUltraHdrActive) return Composition.HDR_MODE_KEEP_HDR
        val hasSdrOrImage = ir.hasHtmlGraphics ||
            hasSdrOnlyEffects ||
            hasMultiLaneOverlay ||
            (!retainUltraHdrActive && ir.videoClips.any { it.isImage }) ||
            probes.any { p ->
                p != null && p.valid && p.hasVideo &&
                    p.colorTransfer != C.COLOR_TRANSFER_HLG && p.colorTransfer != C.COLOR_TRANSFER_ST2084
            }
        return if (hasSdrOrImage) {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        } else {
            Composition.HDR_MODE_KEEP_HDR
        }
    }

    internal fun appendDecoupledClipAudioSequences(
        context: Context,
        baseDir: File?,
        clipPairs: List<Pair<StudioTimelineIr.VideoClipIr, StudioSmartPlanner.StreamProbe?>>,
        sequences: MutableList<EditedMediaItemSequence>,
    ) {
        for ((clip, probe) in clipPairs) {
            if (!clip.hasAudio || clip.isImage) continue
            if (probe != null && probe.valid && !probe.hasAudio) continue
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
            val mBuilder = MediaItem.Builder().setUri(uri)
            val hasExplicitTrim = clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration
            val effOutMs = if (hasExplicitTrim) {
                clip.outMs ?: clip.durationMs?.let {
                    clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(it, clip.speed, clip.speedSegments).coerceAtLeast(1L)
                }
            } else {
                null
            }
            if (hasExplicitTrim) {
                val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                if (effOutMs != null && effOutMs > clip.inMs) cfg.setEndPositionMs(effOutMs)
                mBuilder.setClippingConfiguration(cfg.build())
            }
            val procs = ArrayList<AudioProcessor>()
            val clipDur = effectiveClipDurationMs(clip, probe)
            val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                volume = clip.volume,
                fadeInMs = clip.fadeInMs,
                fadeOutMs = clip.fadeOutMs,
                durationMs = clipDur,
                timelineStartMs = clip.timelineStartMs,
            )
            if (!gainProc.isNoOp()) procs.add(gainProc)
            if (clip.audioEffects.isNotEmpty()) {
                procs.addAll(StudioMedia3Effects.buildAudioProcessors(clip.audioEffects))
            }
            val speedProvider = StudioMedia3Effects.buildSpeedProvider(clip.speed, clip.speedSegments)
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            if (clip.timelineStartMs > 0L) {
                seqBuilder.addGap(clip.timelineStartMs * 1000L)
            }
            seqBuilder.addItem(
                EditedMediaItem.Builder(mBuilder.build())
                    .setRemoveVideo(true)
                    .setFlattenForSlowMotion(clip.flattenSlowMotion && !hasExplicitTrim && clipPairs.size == 1)
                    .apply {
                        if (speedProvider != null) setSpeed(SpeedParameters(speedProvider, clip.maintainPitch))
                        if (procs.isNotEmpty()) setEffects(Effects(procs, emptyList()))
                    }
                    .build(),
            )
            sequences.add(seqBuilder.build())
        }
    }

    internal fun buildMedia3Composition(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        tempFiles: MutableList<File>,
        frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = null,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        forceNoPassthrough: Boolean = false,
    ): Composition {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val isPassthrough = !forceNoPassthrough &&
            plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH &&
            frameTap == null
        val applyAudioEffects = !plan.passthrough.canTransmuxAudio || !isPassthrough

        fun buildEditedVideoClip(
            clip: StudioTimelineIr.VideoClipIr,
            probe: StudioSmartPlanner.StreamProbe?,
            forceRemoveAudio: Boolean = false,
            perClipVideoEffects: List<Effect> = emptyList(),
        ): EditedMediaItem {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
            val mediaItemBuilder = MediaItem.Builder().setUri(uri)
            val hasExplicitTrim = !clip.isImage && (clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration)
            val effOutMs = if (hasExplicitTrim) {
                clip.outMs ?: clip.durationMs?.let {
                    clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(it, clip.speed, clip.speedSegments).coerceAtLeast(1L)
                }
            } else {
                null
            }
            if (hasExplicitTrim) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                if (effOutMs != null && effOutMs > clip.inMs) {
                    clipCfg.setEndPositionMs(effOutMs)
                }
                mediaItemBuilder.setClippingConfiguration(clipCfg.build())
            }

            val clipAudioProcs = ArrayList<AudioProcessor>()
            val clipDur = effectiveClipDurationMs(clip, probe)

            val sourceHasAudio = probe == null || !probe.valid || probe.hasAudio
            val keepAudio = !forceRemoveAudio && clip.hasAudio && !clip.isImage && sourceHasAudio
            if (keepAudio && applyAudioEffects) {
                val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                    volume = clip.volume,
                    fadeInMs = clip.fadeInMs,
                    fadeOutMs = clip.fadeOutMs,
                    durationMs = clipDur,
                    timelineStartMs = clip.timelineStartMs,
                )
                if (!gainProc.isNoOp()) clipAudioProcs.add(gainProc)
                if (clip.audioEffects.isNotEmpty()) {
                    clipAudioProcs.addAll(StudioMedia3Effects.buildAudioProcessors(clip.audioEffects))
                }
            }

            val clipSourceFps = probe?.frameRate ?: 0f
            val combinedVideoEffects = ArrayList<Effect>(perClipVideoEffects.size + clip.videoEffects.size)
            if (!isPassthrough && clip.videoEffects.isNotEmpty()) {
                val preEffects = clip.videoEffects.filter { !it.isOverlay() }
                val overlayEffects = clip.videoEffects.filter { it.isOverlay() }
                if (preEffects.isNotEmpty()) {
                    combinedVideoEffects.addAll(StudioMedia3Effects.buildVideoEffects(context, preEffects, baseDir, sourceFps = clipSourceFps))
                }
                combinedVideoEffects.addAll(perClipVideoEffects)
                if (overlayEffects.isNotEmpty()) {
                    combinedVideoEffects.addAll(StudioMedia3Effects.buildVideoEffects(context, overlayEffects, baseDir, sourceFps = clipSourceFps))
                }
            } else {
                combinedVideoEffects.addAll(perClipVideoEffects)
            }

            if (clip.isImage) {
                mediaItemBuilder.setImageDurationMs((clip.durationMs ?: 3000L).coerceAtLeast(100L))
            }
            val allowFlattenSlowMo = clip.flattenSlowMotion && !hasExplicitTrim && ir.videoClips.size == 1
            val editedBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
                .setRemoveAudio(!keepAudio)
                .setFlattenForSlowMotion(allowFlattenSlowMo)
            if (clip.isImage || StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments)) {
                // Media3 EditedMediaItem.setFrameRate drops excess frames on sped-up video (e.g. 60fps x 8x = 480fps)
                // so hardware encoders aren't overwhelmed and image clips emit at target fps.
                editedBuilder.setFrameRate(ir.fps)
            }
            if (!clip.isImage) {
                StudioMedia3Effects.buildSpeedProvider(clip.speed, clip.speedSegments)?.let {
                    editedBuilder.setSpeed(SpeedParameters(it, clip.maintainPitch))
                }
            }
            if (clipAudioProcs.isNotEmpty() || combinedVideoEffects.isNotEmpty()) {
                editedBuilder.setEffects(Effects(clipAudioProcs, combinedVideoEffects))
            }
            return editedBuilder.build()
        }

        val sortedClipPairs = ir.videoClips
            .mapIndexed { idx, clip -> clip to plan.clipProbes.getOrNull(idx) }
            .sortedBy { it.first.timelineStartMs }

        val videoLanes = assignVideoOverlayLanes(ir.videoClips, plan.clipProbes)
        val hasCustomRect = ir.videoClips.any { !isFullFrameRect(it.rect) }
        val useMultiTrackCompositor = !container.isAudioOnly &&
            !isPassthrough &&
            (videoLanes.size > 1 || hasCustomRect)
        val clipOriginalIndex = java.util.IdentityHashMap<StudioTimelineIr.VideoClipIr, Int>(ir.videoClips.size)
        ir.videoClips.forEachIndexed { idx, clip -> clipOriginalIndex[clip] = idx }
        val videoNaturalJson = buildVideoNaturalJson(ir, plan)
        val multiVideoFxTable = if (
            useMultiTrackCompositor &&
            ir.assembledHtml != null &&
            ir.videoClips.size >= 2
        ) {
            StudioGpuEffects.presampleMultiVideoDomStates(
                context = context,
                html = ir.assembledHtml,
                baseDir = baseDir,
                authoredWidth = ir.authoredWidth,
                authoredHeight = ir.authoredHeight,
                renderWidth = ir.width,
                renderHeight = ir.height,
                durationMs = segmentDurationMs,
                fps = ir.fps,
                startOffsetMs = segmentOffsetMs,
                videoNaturalJson = videoNaturalJson,
            )
        } else {
            null
        }
        val usePerClipDomVideoFx = multiVideoFxTable?.hasAnyFx == true

        // Tracks video sequence descriptors by inputId for VideoCompositorSettings (null = backmost solid canvas).
        // Media3 DefaultCompositorGlProgram draws inputIds in REVERSE order (N-1 backmost -> 0 frontmost),
        // so highest-zIndex overlay lanes MUST be added FIRST and the background canvas LAST.
        val compositorLaneSpecs = ArrayList<List<VideoLaneClip>?>()
        var multiTrackBackmostIsOpaqueLane = false
        var primarySequenceHasGapsOrImages = false

        if (container.isAudioOnly) {
            if (sortedClipPairs.isNotEmpty()) {
                appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
            }
        } else if (useMultiTrackCompositor) {
            val baseLaneNeedsCanvas = videoLanes.firstOrNull().orEmpty().any { entry ->
                !isFullFrameRect(entry.clip.rect) ||
                    (usePerClipDomVideoFx && multiVideoFxTable!!.clipHasAnyFx(entry.clip.id, clipOriginalIndex[entry.clip] ?: -1))
            }
            multiTrackBackmostIsOpaqueLane = !baseLaneNeedsCanvas
            val fullCanvasEffect = Effects(
                emptyList(),
                listOf(Presentation.createForWidthAndHeight(ir.width, ir.height, Presentation.LAYOUT_SCALE_TO_FIT)),
            )

            // Add lanes front-to-back (highest zIndex = inputId 0, lowest zIndex = last video lane)
            val frontToBackLanes = videoLanes.asReversed()
            for ((revIdx, lane) in frontToBackLanes.withIndex()) {
                val isBackmostOpaqueLane = !baseLaneNeedsCanvas && revIdx == frontToBackLanes.lastIndex
                val spacerPng = ensureSolidCanvasPng(
                    context,
                    if (isBackmostOpaqueLane) ir.backgroundColorArgb else Color.TRANSPARENT,
                )
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                var cursorMs = 0L
                for (entry in lane) {
                    val gapMs = entry.startMs - cursorMs
                    if (gapMs > 16L) {
                        val gapItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(spacerPng))
                            .setImageDurationMs(gapMs.coerceAtLeast(1L))
                            .build()
                        val gapEdited = EditedMediaItem.Builder(gapItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                        if (isBackmostOpaqueLane) {
                            gapEdited.setEffects(fullCanvasEffect)
                        }
                        seqBuilder.addItem(gapEdited.build())
                        cursorMs += gapMs
                    }
                    val effRect = entry.clip.rect ?: StudioTimelineIr.NormalizedRect()
                    val boxW = StudioStillAndPdfRenderer.roundToEvenDim((effRect.w * ir.width).roundToInt().coerceIn(16, ir.width))
                    val boxH = StudioStillAndPdfRenderer.roundToEvenDim((effRect.h * ir.height).roundToInt().coerceIn(16, ir.height))
                    val clipEffects = ArrayList<Effect>(2)
                    clipEffects.add(
                        Presentation.createForWidthAndHeight(boxW, boxH, Presentation.LAYOUT_SCALE_TO_FIT),
                    )
                    val origIdx = clipOriginalIndex[entry.clip] ?: -1
                    if (usePerClipDomVideoFx &&
                        isFullFrameRect(entry.clip.rect) &&
                        multiVideoFxTable!!.clipHasAnyFx(entry.clip.id, origIdx)
                    ) {
                        clipEffects.add(
                            StudioGpuEffects.StudioPerVideoDomFxEffect(
                                clipId = entry.clip.id,
                                clipIndex = origIdx,
                                clipStartMs = entry.startMs,
                                segmentOffsetMs = segmentOffsetMs,
                                fxTable = multiVideoFxTable,
                            ),
                        )
                    }
                    seqBuilder.addItem(
                        buildEditedVideoClip(
                            clip = entry.clip,
                            probe = entry.probe,
                            forceRemoveAudio = true,
                            perClipVideoEffects = clipEffects,
                        ),
                    )
                    cursorMs += (entry.endMs - entry.startMs).coerceAtLeast(1L)
                }
                val trailingMs = ir.durationMs - cursorMs
                if (trailingMs > 50L) {
                    val tailItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(spacerPng))
                        .setImageDurationMs(trailingMs)
                        .build()
                    val tailEdited = EditedMediaItem.Builder(tailItem)
                        .setFrameRate(ir.fps)
                        .setRemoveAudio(true)
                    if (isBackmostOpaqueLane) {
                        tailEdited.setEffects(fullCanvasEffect)
                    }
                    seqBuilder.addItem(tailEdited.build())
                }
                sequences.add(seqBuilder.build())
                compositorLaneSpecs.add(lane)
            }

            // Backmost solid background canvas added LAST so DefaultCompositorGlProgram draws it first (underneath all lanes)
            if (baseLaneNeedsCanvas) {
                val bgPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val bgItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(bgPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                sequences.add(
                    EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                        .addItem(
                            EditedMediaItem.Builder(bgItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .setEffects(fullCanvasEffect)
                                .build(),
                        )
                        .build(),
                )
                compositorLaneSpecs.add(null)
            }
            appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
        } else {
            if (sortedClipPairs.isNotEmpty()) {
                val hasAnyAudioClip = sortedClipPairs.any { (clip, probe) ->
                    clip.hasAudio && !clip.isImage && (probe == null || !probe.valid || probe.hasAudio)
                }
                val hasGapsOrImages = sortedClipPairs.any { it.first.isImage } || run {
                    var c = 0L
                    val innerGap = sortedClipPairs.any { (clip, probe) ->
                        val gap = clip.timelineStartMs - c
                        c = max(c, clip.timelineStartMs + effectiveClipDurationMs(clip, probe))
                        gap > 16L
                    }
                    innerGap || (ir.durationMs - c > 50L)
                }
                primarySequenceHasGapsOrImages = hasGapsOrImages
                val hasMixedAudioClips = sortedClipPairs.any { (clip, probe) ->
                    !clip.hasAudio || clip.isImage || (probe != null && probe.valid && !probe.hasAudio)
                }
                val decoupleAudio = hasAnyAudioClip && (hasGapsOrImages || hasMixedAudioClips) && !isPassthrough
                val primaryTrackTypes = if (hasAnyAudioClip && !decoupleAudio) {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO)
                }
                val videoSeq = EditedMediaItemSequence.Builder(primaryTrackTypes)
                var cursorMs = 0L

                for ((clip, probe) in sortedClipPairs) {
                    val gapMs = clip.timelineStartMs - cursorMs
                    if (gapMs > 16L && !isPassthrough) {
                        val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                        val gapMediaItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(blankPng))
                            .setImageDurationMs(gapMs.coerceAtLeast(1L))
                            .build()
                        videoSeq.addItem(
                            EditedMediaItem.Builder(gapMediaItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        cursorMs += gapMs
                    }
                    videoSeq.addItem(buildEditedVideoClip(clip = clip, probe = probe, forceRemoveAudio = decoupleAudio))
                    cursorMs += effectiveClipDurationMs(clip, probe)
                }
                val trailingMs = ir.durationMs - cursorMs
                if (trailingMs > 50L && !isPassthrough) {
                    val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                    val tailItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(blankPng))
                        .setImageDurationMs(trailingMs)
                        .build()
                    videoSeq.addItem(
                        EditedMediaItem.Builder(tailItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build(),
                    )
                }
                sequences.add(videoSeq.build())
                if (decoupleAudio) {
                    appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
                }
            } else {
                val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val baseMediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(blankPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                val baseSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    .addItem(
                        EditedMediaItem.Builder(baseMediaItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build(),
                    )
                    .build()
                sequences.add(baseSeq)
            }
        }

        appendAudioTrackSequences(context, ir, baseDir, sequences)

        if (sequences.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "未找到可导出的音视频轨道（请确认素材包含有效音视频流）。", stage = "render"),
            )
        }

        val compBuilder = Composition.Builder(sequences)
        val globalAudioProcs = if (applyAudioEffects && ir.audioEffects.isNotEmpty()) {
            StudioMedia3Effects.buildAudioProcessors(ir.audioEffects)
        } else {
            emptyList()
        }

        if (!container.isAudioOnly && !isPassthrough) {
            val resolvedHdrMode = resolveCompositionHdrMode(ir, plan.clipProbes, useMultiTrackCompositor)
            compBuilder.setHdrMode(resolvedHdrMode)
            if (ir.retainUltraHdr &&
                resolvedHdrMode == Composition.HDR_MODE_KEEP_HDR &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                compBuilder.experimentalSetRetainHdrFromUltraHdrImage(true)
            }

            if (useMultiTrackCompositor) {
                val hiddenOverlay = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
                val identityOverlay = StaticOverlaySettings.Builder().build()
                compBuilder.setVideoCompositorSettings(
                    object : VideoCompositorSettings {
                        override fun getOutputSize(inputSizes: List<Media3Size>): Media3Size =
                            Media3Size(ir.width, ir.height)

                        override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                            val lane = compositorLaneSpecs.getOrNull(inputId) ?: return identityOverlay
                            val ptsMs = segmentOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                            val active = lane.firstOrNull { ptsMs >= it.startMs && ptsMs < it.endMs }
                                ?: lane.lastOrNull { ptsMs >= it.endMs && abs(ptsMs - it.endMs) <= 60L }
                            return if (active != null) {
                                rectToMedia3OverlaySettings(active.clip.rect, alpha = 1f, scaleToRect = false)
                            } else {
                                if (multiTrackBackmostIsOpaqueLane && inputId == compositorLaneSpecs.lastIndex) {
                                    identityOverlay
                                } else {
                                    hiddenOverlay
                                }
                            }
                        }
                    },
                )
            }

            val globalSourceFps = plan.clipProbes.firstOrNull { it.valid && it.hasVideo && it.frameRate > 0f }?.frameRate ?: 0f
            val globalVideoEffects = ArrayList<Effect>()
            val globalPreEffects = ir.videoEffects.filter { !it.isOverlay() }
            val globalOverlays = ir.videoEffects.filter { it.isOverlay() }
            val globalSizingTypes = SIZING_EFFECT_TYPES
            val lastSizing = globalPreEffects.lastOrNull { it.type in globalSizingTypes }
            val endsWithExactCanvasLanczos = lastSizing != null &&
                lastSizing.type == "lanczos" &&
                lastSizing.width == ir.width &&
                lastSizing.height == ir.height &&
                lastSizing.startMs == null &&
                lastSizing.endMs == null
            val globalChangesSize = lastSizing != null
            val downscaleEarly = shouldDownscaleBeforeEffects(
                ir = ir,
                plan = plan,
                globalPreEffects = globalPreEffects,
                useMultiTrackCompositor = useMultiTrackCompositor,
                endsWithExactCanvasLanczos = endsWithExactCanvasLanczos,
            )
            if (downscaleEarly) {
                globalVideoEffects.add(
                    Presentation.createForWidthAndHeight(
                        ir.width,
                        ir.height,
                        Presentation.LAYOUT_SCALE_TO_FIT,
                    ),
                )
            }
            if (globalPreEffects.isNotEmpty()) {
                globalVideoEffects.addAll(StudioMedia3Effects.buildVideoEffects(context, globalPreEffects, baseDir, sourceFps = globalSourceFps))
            }
            val isStaticTier1Html = ir.hasHtmlGraphics &&
                ir.assembledHtml != null &&
                ir.htmlIsStaticPromotable &&
                (!StudioVideoDomBridge.hasVideoDomVisualStyling(ir.assembledHtml) || usePerClipDomVideoFx)
            // Pure live HTML (no real footage, no pre-effects, not Tier 1 static BitmapOverlay):
            // WebViewOesCompositeEffect configures its own output size directly to (ir.width, ir.height),
            // eliminating the redundant 16x16 -> 1080p/4K blank Presentation FBO pass on every frame.
            val skipPresentationForLivePureHtml = ir.videoClips.isEmpty() &&
                globalPreEffects.isEmpty() &&
                ir.hasHtmlGraphics &&
                ir.assembledHtml != null &&
                !isStaticTier1Html
            val skipTrailingPresentation = downscaleEarly ||
                skipPresentationForLivePureHtml ||
                canSkipIdentityPresentation(
                    ir = ir,
                    plan = plan,
                    useMultiTrackCompositor = useMultiTrackCompositor,
                    globalChangesSize = globalChangesSize,
                    endsWithExactCanvasLanczos = endsWithExactCanvasLanczos,
                    hasGapsOrImages = primarySequenceHasGapsOrImages,
                )
            if ((!useMultiTrackCompositor || globalChangesSize) && !endsWithExactCanvasLanczos && !skipTrailingPresentation) {
                globalVideoEffects.add(
                    Presentation.createForWidthAndHeight(
                        ir.width,
                        ir.height,
                        Presentation.LAYOUT_SCALE_TO_FIT,
                    ),
                )
            }

            if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
                if (isStaticTier1Html) {
                    // Tier 1 static HTML: rasterize once and hand to official Media3 OverlayEffect + BitmapOverlay
                    // (zero live WebView during Transformer encoding, zero custom GLSL!)
                    val staticBmp = StudioStillAndPdfRenderer.captureHtmlStillBitmap(
                        context = context,
                        html = ir.assembledHtml,
                        baseDir = baseDir,
                        authoredW = ir.authoredWidth,
                        authoredH = ir.authoredHeight,
                        outW = ir.width,
                        outH = ir.height,
                        timeMs = segmentOffsetMs,
                        transparentBg = ir.videoClips.isNotEmpty(),
                    )
                    globalVideoEffects.add(
                        StudioGpuEffects.createStaticBitmapOverlayEffect(
                            bitmap = staticBmp,
                            durationMs = segmentDurationMs,
                            fadeInMs = ir.staticHtmlFadeInMs,
                            fadeOutMs = ir.staticHtmlFadeOutMs,
                            timeOffsetMs = segmentOffsetMs,
                        ),
                    )
                } else {
                    // Tier 1.5 segmented-static promotion: discrete timed captions/cards with no
                    // scripts or continuous animations rasterize once into BitmapOverlay slices,
                    // eliminating per-frame live WebView work on real-footage timelines. Any
                    // uncertainty or capture failure falls back to the existing WebView OES path.
                    val segPlan = StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(ir)
                    val promotedEffect = if (segPlan != null) {
                        runCatching {
                            val bitmaps = arrayOfNulls<Bitmap>(segPlan.segmentCount)
                            StudioStillAndPdfRenderer.captureHtmlStillBatch(
                                context = context,
                                html = ir.assembledHtml,
                                baseDir = baseDir,
                                authoredW = ir.authoredWidth,
                                authoredH = ir.authoredHeight,
                                outW = ir.width,
                                outH = ir.height,
                                timesMs = segPlan.sampleTimesMs.toList(),
                                transparentBg = ir.videoClips.isNotEmpty(),
                            ) { idx, _, bmp ->
                                bitmaps[idx] = bmp
                            }
                            val slices = ArrayList<TimedBitmapSlice>(segPlan.segmentCount)
                            for (i in 0 until segPlan.segmentCount) {
                                val bmp = bitmaps[i]
                                    ?: throw IllegalStateException("Missing segmented overlay slice #$i")
                                slices.add(
                                    TimedBitmapSlice(
                                        startMs = segPlan.boundariesMs[i],
                                        endMs = segPlan.boundariesMs[i + 1],
                                        bitmap = bmp,
                                    ),
                                )
                            }
                            StudioVideoOverlayAccelerator.createSegmentedBitmapOverlayEffect(
                                slices = slices,
                                timeOffsetMs = segmentOffsetMs,
                            )
                        }.getOrNull()
                    } else {
                        null
                    }
                    if (promotedEffect != null) {
                        globalVideoEffects.add(promotedEffect)
                    } else {
                        val estTotalFrames = max(
                            1,
                            ((segmentDurationMs.coerceAtLeast(100L) * ir.fps.coerceIn(1, 120) + 500L) / 1000L).toInt(),
                        )
                        globalVideoEffects.add(
                            StudioGpuEffects.WebViewOesCompositeEffect(
                                html = ir.assembledHtml,
                                baseDir = baseDir,
                                authoredWidth = ir.authoredWidth,
                                authoredHeight = ir.authoredHeight,
                                durationMs = segmentDurationMs,
                                timeOffsetMs = segmentOffsetMs,
                                staticSinglePaint = false,
                                staticFadeInMs = 0L,
                                staticFadeOutMs = 0L,
                                transparentBackground = ir.videoClips.isNotEmpty(),
                                fps = ir.fps,
                                totalFrames = estTotalFrames,
                                bgColorArgb = ir.backgroundColorArgb,
                                videoNaturalJson = videoNaturalJson,
                                outputWidth = if (skipPresentationForLivePureHtml) ir.width else 0,
                                outputHeight = if (skipPresentationForLivePureHtml) ir.height else 0,
                                applyVideoDomFx = !usePerClipDomVideoFx,
                            ),
                        )
                    }
                }
            }

            if (globalOverlays.isNotEmpty()) {
                globalVideoEffects.addAll(StudioMedia3Effects.buildVideoEffects(context, globalOverlays, baseDir, sourceFps = globalSourceFps))
            }

            if (frameTap != null) {
                globalVideoEffects.add(frameTap)
            }

            compBuilder.setEffects(Effects(globalAudioProcs, globalVideoEffects))
        } else if (globalAudioProcs.isNotEmpty()) {
            compBuilder.setEffects(Effects(globalAudioProcs, emptyList()))
        }

        return compBuilder.build()
    }

    internal fun appendAudioTrackSequences(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        sequences: MutableList<EditedMediaItemSequence>,
    ) {
        if (ir.audioTracks.isEmpty()) return
        val hasPrimaryDurationReference = ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics
        for (track in ir.audioTracks) {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src)
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            val canLoop = track.loop && hasPrimaryDurationReference && track.timelineStartMs == 0L
            if (track.timelineStartMs > 0L) {
                seqBuilder.addGap(track.timelineStartMs * 1000L)
            }
            val remainingCompMs = (ir.durationMs - track.timelineStartMs).coerceAtLeast(100L)
            val maxAllowedDurMs = if (hasPrimaryDurationReference) {
                min(track.durationMs ?: remainingCompMs, remainingCompMs)
            } else {
                track.durationMs ?: remainingCompMs
            }
            val effectiveOutMs: Long? = when {
                track.outMs != null && track.outMs > track.inMs -> {
                    val requestedLen = track.outMs - track.inMs
                    if (hasPrimaryDurationReference && requestedLen > remainingCompMs) {
                        track.inMs + remainingCompMs
                    } else {
                        track.outMs
                    }
                }
                !canLoop && (hasPrimaryDurationReference || track.durationMs != null) ->
                    track.inMs + maxAllowedDurMs
                else -> null
            }
            val mediaBuilder = MediaItem.Builder().setUri(uri)
            if (track.inMs > 0L || effectiveOutMs != null) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(track.inMs.coerceAtLeast(0L))
                if (effectiveOutMs != null && effectiveOutMs > track.inMs) {
                    clipCfg.setEndPositionMs(effectiveOutMs)
                }
                mediaBuilder.setClippingConfiguration(clipCfg.build())
            }
            val trackDur = effectiveOutMs?.let { (it - track.inMs).coerceAtLeast(100L) }
                ?: maxAllowedDurMs
            val duckGain = Math.pow(10.0, track.duckDb.coerceIn(-36.0, 0.0) / 20.0).toFloat()
            val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                volume = track.volume,
                fadeInMs = track.fadeInMs,
                fadeOutMs = track.fadeOutMs,
                durationMs = trackDur,
                duckWindowsMs = if (track.autoDuck) track.duckWindowsMs else emptyList(),
                duckGainLinear = duckGain,
                timelineStartMs = track.timelineStartMs,
            )
            val trackProcs = ArrayList<AudioProcessor>()
            if (!gainProc.isNoOp()) trackProcs.add(gainProc)
            if (track.audioEffects.isNotEmpty()) {
                trackProcs.addAll(StudioMedia3Effects.buildAudioProcessors(track.audioEffects))
            }
            val editedAudio = EditedMediaItem.Builder(mediaBuilder.build())
                .setRemoveVideo(true)
                .apply {
                    if (trackProcs.isNotEmpty()) {
                        setEffects(Effects(trackProcs, emptyList()))
                    }
                }
                .build()
            seqBuilder.addItem(editedAudio)
            if (canLoop) seqBuilder.setIsLooping(true)
            sequences.add(seqBuilder.build())
        }
    }

    private fun isCbrBitrateModeSupported(videoMime: String): Boolean = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { t ->
                t.equals(videoMime, ignoreCase = true) &&
                    info.getCapabilitiesForType(t).encoderCapabilities
                        ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
            }
        }
    }.getOrDefault(false)

    /**
     * Checks whether Media3 `Transformer.resume(composition, outputPath, oldFilePath)` is valid
     * (MP4 output, single sequence, no speed-changing effects, existing non-empty prior file).
     */
    internal fun canResumeTransformerExport(
        ir: StudioTimelineIr.TimelineIr,
        composition: Composition,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        resumeFromFile: File?,
    ): Boolean {
        if (resumeFromFile == null || !resumeFromFile.isFile || resumeFromFile.length() <= 0L) return false
        if (resumeFromFile.canonicalPath == outFile.canonicalPath) return false
        if (container != PiMuxerFactory.OutputContainer.MP4) return false
        if (composition.sequences.size != 1) return false
        if (ir.videoClips.any { abs(it.speed - 1f) > 0.001f || it.speedSegments.isNotEmpty() }) return false
        return true
    }

    internal fun runTransformerSync(
        context: Context,
        composition: Composition,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        job: MediaJobManager.JobHandle,
        progressMin: Int,
        progressMax: Int,
        bitrateOverrideBps: Int? = null,
        resumeFromFile: File? = null,
    ) {
        val txThread = HandlerThread("PiStudioTransformer", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val txHandler = Handler(txThread.looper)
        var glExecutor: ExecutorService? = null
        val doneLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        val pollerRef = AtomicReference<Runnable?>(null)
        val cancelled = AtomicBoolean(job.isCancelled)

        fun releaseResources() {
            runCatching { txHandler.removeCallbacksAndMessages(null) }
            runCatching { glExecutor?.shutdownNow() }
            glExecutor = null
            runCatching { txThread.quitSafely() }
        }

        try {
            job.addCancelHook {
                cancelled.set(true)
                if (txThread.isAlive) {
                    txHandler.post {
                        pollerRef.getAndSet(null)?.let { txHandler.removeCallbacks(it) }
                        runCatching { transformerRef.get()?.cancel() }
                        doneLatch.countDown()
                    }
                }
            }

            if (cancelled.get()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }

            val (resolvedVideoMime, resolvedAudioMime) = PiMuxerFactory.resolveEffectiveMimes(
                container = container,
                requestedVideoMime = ir.videoMime,
                requestedAudioMime = ir.audioMime,
            )
            val isPassthrough = plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH

            if (!isPassthrough && !container.isAudioOnly) {
                glExecutor = Executors.newSingleThreadExecutor { r ->
                    Thread({
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                        r.run()
                    }, "PiStudioGl").apply { isDaemon = true }
                }
            }

            txHandler.post {
                try {
                    if (cancelled.get()) {
                        doneLatch.countDown()
                        return@post
                    }
                    val decoderFactory = DefaultDecoderFactory.Builder(context)
                        .setEnableDecoderFallback(true)
                        .setShouldConfigureOperatingRate(true)
                        .build()
                    val assetLoaderFactory = DefaultAssetLoaderFactory(
                        context,
                        decoderFactory,
                        Clock.DEFAULT,
                        /* logSessionId= */ null,
                    )
                    val builder = Transformer.Builder(context)
                        .setLooper(txThread.looper)
                        .setUsePlatformDiagnostics(false)
                        .setAssetLoaderFactory(assetLoaderFactory)
                        .setMaxDelayBetweenMuxerSamplesMs(60_000L)
                        .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(container, isPassthrough = isPassthrough))
                        .setAudioMixerFactory(
                            DefaultAudioMixer.Factory(
                                /* outputSilenceWithNoSources= */ false,
                                /* clipFloatOutput= */ false,
                                /* useConstantPowerMixingMatrices= */ true,
                            ),
                        )
                        .addListener(
                            object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    doneLatch.countDown()
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException,
                                ) {
                                    errorRef.set(exportException)
                                    doneLatch.countDown()
                                }
                            },
                        )

                    glExecutor?.let { executor ->
                        builder.setVideoFrameProcessorFactory(
                            DefaultVideoFrameProcessor.Factory.Builder()
                                .setExecutorService(executor)
                                .build(),
                        )
                    }

                    val forceAudioReencode = ir.targetSizeMb != null
                    if (!container.isAudioOnly && resolvedVideoMime != null && !isPassthrough) {
                        builder.setVideoMimeType(resolvedVideoMime)
                    }
                    if (resolvedAudioMime != null && (!plan.passthrough.canTransmuxAudio || forceAudioReencode)) {
                        builder.setAudioMimeType(resolvedAudioMime)
                    }

                    val hasAudio = hasOutputAudio(ir, plan)
                    val needAudioEncoderSettings = !plan.passthrough.canTransmuxAudio || forceAudioReencode
                    if (!isPassthrough || needAudioEncoderSettings) {
                        val useCodecDbLiteBitrate = !isPassthrough &&
                            !container.isAudioOnly &&
                            bitrateOverrideBps == null &&
                            ir.bitrate <= 0 &&
                            ir.targetSizeMb == null &&
                            ir.quality.equals("balanced", ignoreCase = true)
                        val encBuilder = DefaultEncoderFactory.Builder(context)
                            .setEnableFallback(true)
                            .setEnableFormatFallback(true)
                            .setEnableCodecDbLite(true)
                            .setEnableCodecDbLiteBitrate(useCodecDbLiteBitrate)
                        val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                            explicitAudioBitrate = ir.audioBitrate,
                            targetSizeMb = ir.targetSizeMb,
                            durationMs = ir.durationMs,
                            hasAudio = hasAudio,
                        )
                        if (!isPassthrough && !container.isAudioOnly) {
                            val iFrameSec = ir.iFrameIntervalSec ?: if (ir.targetSizeMb != null) 4.0f else 2.0f
                            val vSettingsBuilder = VideoEncoderSettings.Builder()
                                .setiFrameIntervalSeconds(iFrameSec)
                            if (!useCodecDbLiteBitrate) {
                                val targetBps = bitrateOverrideBps ?: StudioSmartPlanner.resolveTargetBitrate(
                                    width = ir.width,
                                    height = ir.height,
                                    fps = ir.fps,
                                    quality = ir.quality,
                                    explicitBitrate = ir.bitrate,
                                    targetSizeMb = ir.targetSizeMb,
                                    durationMs = ir.durationMs,
                                    audioBitrate = aBps,
                                    hasAudio = hasAudio,
                                )
                                vSettingsBuilder.setBitrate(targetBps)
                            }
                            ir.maxBFrames?.let { vSettingsBuilder.setMaxBFrames(it) }
                            if (ir.targetSizeMb != null && isCbrBitrateModeSupported(resolvedVideoMime ?: "video/avc")) {
                                vSettingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                            }
                            encBuilder.setRequestedVideoEncoderSettings(vSettingsBuilder.build())
                        }
                        if (aBps > 0) {
                            encBuilder.setRequestedAudioEncoderSettings(
                                AudioEncoderSettings.Builder().setBitrate(aBps).build(),
                            )
                        }
                        builder.setEncoderFactory(encBuilder.build())
                        if (!isPassthrough && !container.isAudioOnly) {
                            builder.setEnsureFileStartsOnVideoFrameEnabled(true)
                            if (ir.portraitEncoding) {
                                builder.setPortraitEncodingEnabled(true)
                            }
                        }
                    }
                    if (isPassthrough && plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4) {
                        builder.experimentalSetTrimOptimizationEnabled(true)
                        builder.experimentalSetMp4EditListTrimEnabled(true)
                    }

                    val transformer = builder.build()
                    transformerRef.set(transformer)
                    if (cancelled.get()) {
                        doneLatch.countDown()
                        return@post
                    }
                    if (outFile.exists()) outFile.delete()
                    if (canResumeTransformerExport(ir, composition, container, outFile, resumeFromFile) && resumeFromFile != null) {
                        transformer.resume(composition, outFile.absolutePath, resumeFromFile.absolutePath)
                    } else {
                        transformer.start(composition, outFile.absolutePath)
                    }

                    val holder = ProgressHolder()
                    val pureHtmlWithAudio = ir.videoClips.isEmpty() && !container.isAudioOnly && hasAudio
                    val seqCount = composition.sequences.size.coerceAtLeast(1)
                    val poller = object : Runnable {
                        override fun run() {
                            if (doneLatch.count == 0L || cancelled.get()) return
                            val state = runCatching { transformer.getProgress(holder) }.getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                // Media3 averages progress across sequences. For pure-HTML renders the
                                // video sequence is a single blank PNG image whose ImageAssetLoader
                                // reports ~100 immediately, while the remaining (seqCount - 1) audio
                                // sequences run 0..100, so raw progress starts at 100/seqCount.
                                // Re-map [basePct..100] linearly back to [0..100].
                                val rawPct = if (pureHtmlWithAudio && seqCount >= 2) {
                                    val basePct = 100.0 / seqCount.toDouble()
                                    (((holder.progress.toDouble() - basePct) * 100.0) / (100.0 - basePct))
                                        .roundToInt()
                                        .coerceIn(0, 100)
                                } else {
                                    holder.progress
                                }
                                val mapped = progressMin + ((progressMax - progressMin) * rawPct / 100)
                                job.updateProgress(mapped.coerceIn(progressMin, progressMax), plan.tier.id)
                            }
                            txHandler.postDelayed(this, 350L)
                        }
                    }
                    pollerRef.set(poller)
                    txHandler.postDelayed(poller, 350L)
                } catch (t: Throwable) {
                    errorRef.set(t)
                    doneLatch.countDown()
                }
            }

            val completed = try {
                doneLatch.await(15, TimeUnit.MINUTES)
            } catch (ie: InterruptedException) {
                cancelled.set(true)
                if (txThread.isAlive) txHandler.post { runCatching { transformerRef.get()?.cancel() } }
                runCatching { if (outFile.exists()) outFile.delete() }
                Thread.currentThread().interrupt()
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染线程被中断，任务已中止。", stage = "render"))
            } finally {
                pollerRef.getAndSet(null)?.let { txHandler.removeCallbacks(it) }
            }

            if (!completed) {
                cancelled.set(true)
                if (txThread.isAlive) txHandler.post { runCatching { transformerRef.get()?.cancel() } }
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "视频渲染超时。", stage = "render"))
            }
            if (cancelled.get()) {
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }
            errorRef.get()?.let { err ->
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, formatRenderError(err, plan.clipProbes), stage = "render"),
                )
            }
        } finally {
            releaseResources()
        }
    }

    internal fun formatRenderError(
        err: Throwable,
        probes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ): String {
        val code = (err as? ExportException)?.errorCode
        val codeName = (err as? ExportException)?.errorCodeName
        val rawTop = err.message?.trim().orEmpty()
        // Collect concise root causes without burying them behind giant CodecInfo{...} / MediaFormat{...} dumps
        val causes = ArrayList<String>()
        val seen = HashSet<Throwable>()
        var cur: Throwable? = err.cause
        var depth = 0
        while (cur != null && seen.add(cur) && depth < 4) {
            val cName = cur.javaClass.simpleName
            val cMsg = compactCodecDump(cur.message?.trim().orEmpty())
            if (cMsg.isNotEmpty() && cMsg != rawTop) {
                causes.add("cause($cName): $cMsg")
            }
            cur = cur.cause
            depth++
        }
        val cleanTop = compactCodecDump(rawTop)
        val joinedRaw = (rawTop + " " + causes.joinToString(" ")).lowercase(Locale.US)

        // Surface actionable diagnosis FIRST for common hardware decoder/encoder/muxer failures
        val hint = when {
            code == ExportException.ERROR_CODE_DECODING_FAILED ||
                code == ExportException.ERROR_CODE_DECODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> {
                val badProbe = probes.firstOrNull { !it.decoderSupported && !it.decoderIssue.isNullOrBlank() }
                when {
                    badProbe != null -> "${badProbe.decoderIssue} 建议：先转为 H.264 4:2:0 (yuv420p) 后重试。"
                    joinedRaw.contains("444") || joinedRaw.contains("profile=244") || joinedRaw.contains("profile=256") ->
                        "源视频疑似 H.264 4:4:4 (yuv444p)，Android 硬件与软件解码器仅支持 4:2:0 (yuv420p)。建议：用 -pix_fmt yuv420p 重新转码后重试。"
                    else ->
                        "源视频解码失败（常见原因：yuv444p/4:2:2 像素格式、高规格档位或损坏码流不被本机解码器支持）。建议：先转为标准 H.264 yuv420p 后重试。"
                }
            }
            code == ExportException.ERROR_CODE_ENCODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED ->
                "视频硬件编码器初始化或编码失败（可能超出分辨率/帧率/码率上限或编码器被占用）。建议：尝试降低分辨率或改用 H.264（--codec h264）后重试。"
            code == ExportException.ERROR_CODE_MUXING_FAILED ||
                code == ExportException.ERROR_CODE_MUXING_TIMEOUT ->
                "封装器写入失败或超时（可能是音视频轨道编码不兼容目标容器或存储空间不足）。"
            else -> null
        }

        val sb = StringBuilder("渲染失败")
        if (codeName != null && code != null) {
            sb.append(" [").append(codeName).append(" (").append(code).append(")]")
        }
        if (hint != null) {
            sb.append("：").append(hint)
            if (cleanTop.isNotEmpty() || causes.isNotEmpty()) {
                sb.append(" [详情: ")
                if (cleanTop.isNotEmpty()) sb.append(cleanTop)
                if (causes.isNotEmpty()) {
                    if (cleanTop.isNotEmpty()) sb.append(" | ")
                    sb.append(causes.first())
                }
                sb.append("]")
            }
        } else {
            if (cleanTop.isNotEmpty()) {
                sb.append("：").append(cleanTop)
            }
            if (causes.isNotEmpty()) {
                sb.append(" | ").append(causes.first())
            }
        }
        return sb.toString()
    }

    private fun compactCodecDump(msg: String): String {
        if (msg.isEmpty()) return ""
        val collapsed = msg
            .replace(Regex("CodecInfo\\{[^}]{40,}\\}"), "CodecInfo{...}")
            .replace(Regex("MediaFormat\\{[^}]{60,}\\}"), "MediaFormat{...}")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (collapsed.length > 220) collapsed.take(217) + "..." else collapsed
    }

    private fun ensureSolidCanvasPng(context: Context, colorArgb: Int): File {
        val hex = String.format(Locale.US, "%08x", colorArgb)
        val cacheDir = File(context.cacheDir, "studio_canvas").apply { mkdirs() }
        val file = File(cacheDir, "canvas_$hex.png")
        if (file.isFile && file.length() > 32L) return file
        val tmp = File(cacheDir, "canvas_${hex}_${System.nanoTime()}.tmp")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(colorArgb)
        try {
            FileOutputStream(tmp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            if (!tmp.renameTo(file) && !file.isFile) {
                tmp.copyTo(file, overwrite = true)
            }
        } finally {
            bmp.recycle()
            if (tmp.exists()) runCatching { tmp.delete() }
        }
        return file
    }

    internal fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> {
        val maxSafeMs = if (durationMs > 120L) durationMs - 80L else max(0L, durationMs)
        val explicitArr = spec.optJSONArray("verifyTimesMs")
        if (explicitArr != null && explicitArr.length() > 0) {
            val out = ArrayList<Long>()
            for (i in 0 until min(explicitArr.length(), 6)) {
                val v = explicitArr.optDouble(i, -1.0)
                if (v >= 0.0) out.add(v.toLong().coerceIn(0L, maxSafeMs))
            }
            return out.distinct().sorted()
        }
        val raw = spec.opt("verifyFrames") ?: return emptyList()
        return when (raw) {
            is Number -> {
                val count = raw.toInt().coerceIn(0, 6)
                if (count == 0 || durationMs <= 0L) emptyList()
                else if (count == 1) listOf((durationMs / 2L).coerceIn(0L, maxSafeMs))
                else (0 until count).map { i ->
                    ((durationMs.toDouble() * (i + 0.5)) / count.toDouble()).toLong().coerceIn(40L, max(40L, maxSafeMs))
                }.distinct()
            }
            is JSONArray -> {
                val out = ArrayList<Long>()
                for (i in 0 until min(raw.length(), 6)) {
                    val v = raw.optDouble(i, -1.0)
                    if (v >= 0.0) out.add(v.toLong().coerceIn(0L, maxSafeMs))
                }
                out.distinct().sorted()
            }
            is Boolean -> {
                if (!raw || durationMs <= 0L) emptyList()
                else listOf(
                    (durationMs * 0.15).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.50).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.85).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                ).distinct()
            }
            else -> emptyList()
        }
    }

    internal fun hasOutputAudio(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
    ): Boolean {
        if (ir.audioTracks.isNotEmpty()) return true
        return ir.videoClips.withIndex().any { (idx, clip) ->
            if (!clip.hasAudio || clip.isImage) return@any false
            val probe = plan.clipProbes.getOrNull(idx)
            probe == null || !probe.valid || probe.hasAudio
        }
    }

    /**
     * Collects deduplicated human-readable warnings and structured lint warning issues from IR,
     * planner notes, and runtime warnings so `render`, `preview`, and `still` never silently drop
     * deprecated fields.
     */
    internal fun collectResultWarnings(
        ir: StudioTimelineIr.TimelineIr,
        planWarnings: List<String> = emptyList(),
        runtimeWarnings: List<String> = emptyList(),
    ): Pair<List<String>, JSONArray> {
        val out = LinkedHashSet<String>()
        val issuesArr = JSONArray()
        for (iss in ir.issues) {
            if (iss.severity != "warning") continue
            val suffix = if (iss.fix.isNotBlank()) "（${iss.fix}）" else ""
            out.add("[${iss.rule}] ${iss.message}$suffix")
            issuesArr.put(iss.toJson())
        }
        for (w in planWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        for (w in runtimeWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        return out.toList() to issuesArr
    }

    internal fun attachWarnings(
        target: JSONObject,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        runtimeWarnings: List<String>,
    ) {
        val (warnings, issuesArr) = collectResultWarnings(ir, plan.warnings, runtimeWarnings)
        if (warnings.isNotEmpty()) {
            target.put("warnings", JSONArray(warnings))
        }
        if (issuesArr.length() > 0) {
            target.put("issues", issuesArr)
        }
    }

    internal fun buildResultJson(
        context: Context,
        outFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        elapsedMs: Long,
        cacheHit: Boolean,
        verifyFrames: List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>,
        parallelUsed: Int,
        runtimeWarnings: List<String> = emptyList(),
    ): JSONObject {
        val verifyArr = JSONArray()
        for (vf in verifyFrames) {
            verifyArr.put(
                JSONObject()
                    .put("requestedMs", vf.requestedMs)
                    .put("actualMs", vf.actualMs)
                    .put("path", MediaPathResolver.toGuestPath(context, vf.file))
                    .put("width", vf.width)
                    .put("height", vf.height),
            )
        }
        val guestOut = MediaPathResolver.toGuestPath(context, outFile)
        val fileLen = outFile.length()
        val result = JSONObject()
            .put("path", guestOut)
            .put("outputPath", guestOut)
            .put("hostPath", outFile.absolutePath)
            .put("bytes", fileLen)
            .put("sizeBytes", fileLen)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("fps", ir.fps)
            .put("durationMs", ir.durationMs)
            .put("container", ir.container)
            .put("tier", plan.tier.id)
            .put("passthroughReason", plan.passthrough.reason)
            .put("parallelWorkersUsed", parallelUsed)
            .put("cacheHit", cacheHit)
            .put("elapsedMs", elapsedMs)
            .put("verifyFrames", verifyArr)
        attachWarnings(result, ir, plan, runtimeWarnings)
        return result
    }

}
