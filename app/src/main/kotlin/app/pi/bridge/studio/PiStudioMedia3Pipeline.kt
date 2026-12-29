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
import androidx.media3.effect.ScaleAndRotateTransformation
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
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaAnalyzerEngine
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


    internal fun buildMedia3Composition(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        tempFiles: MutableList<File>,
        frameTap: InPipelineFrameTapEffect? = null,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        forceNoPassthrough: Boolean = false,
        onWebViewFrameProgress: ((Long) -> Unit)? = null,
        onWebViewEffectAttached: (() -> Unit)? = null,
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
                StudioMedia3Effects.buildVolumeAutomationGainProcessor(clip.volumeAutomation)?.let {
                    clipAudioProcs.add(it)
                }
                val gainProc = StudioAudioGainFadeProcessor(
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
            ir.videoClips.size >= 2 &&
            ir.assembledHtml.contains("<video", ignoreCase = true)
        ) {
            StudioVideoDomPresampler.presampleMultiVideoDomStates(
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
                StudioAudioTrackSequencer.appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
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
                val spacerPng = StudioTransformerRunner.ensureSolidCanvasPng(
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
                    val boxW = StudioDirectStillRenderer.roundToEvenDim((effRect.w * ir.width).roundToInt().coerceIn(16, ir.width))
                    val boxH = StudioDirectStillRenderer.roundToEvenDim((effRect.h * ir.height).roundToInt().coerceIn(16, ir.height))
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
                            StudioPerVideoDomFxEffect(
                                clipId = entry.clip.id,
                                clipIndex = origIdx,
                                clipStartMs = entry.startMs,
                                segmentOffsetMs = segmentOffsetMs,
                                fxTable = multiVideoFxTable,
                                authoredHeight = ir.authoredHeight,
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
                val bgPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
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
            StudioAudioTrackSequencer.appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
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
                        val blankPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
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
                    val blankPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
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
                    StudioAudioTrackSequencer.appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
                }
            } else {
                val blankPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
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

        StudioAudioTrackSequencer.appendAudioTrackSequences(
            context = context,
            ir = ir,
            baseDir = baseDir,
            sequences = sequences,
            clipProbes = plan.clipProbes,
        )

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
                        StudioStaticOverlayEffects.createStaticBitmapOverlayEffect(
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
                        onWebViewEffectAttached?.invoke()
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
                                onFrameProgress = onWebViewFrameProgress,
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

    /**
     * Unified M2/M3 multi-layer compositor for OpenFilm `film.html`:
     * allows arbitrary HTML/Page `<section>` layers **behind**, **between**, or **above**
     * hardware-decoded `<video>` tracks using Media3 `EditedMediaItemSequence` ordering
     * (inputId 0 = frontmost, last = backmost) and `WebViewOesCompositeEffect(layerMode = true)`.
     *
     * Legacy HyperFrames `buildComposition()` stays completely untouched (zero regression).
     */
    fun buildMultiLayerComposition(
        context: Context,
        plan: app.pi.film.render.FilmRenderPlan,
        projectDir: File,
        outputWidth: Int = plan.width,
        outputHeight: Int = plan.height,
        backgroundColorArgb: Int = Color.BLACK,
        pageHtmlResolver: (app.pi.film.doc.FilmClip) -> String? = { clip ->
            val f = if (clip.src.startsWith("/")) File(clip.src) else File(projectDir, clip.src)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        },
        onWebViewFrameProgress: ((localMs: Long) -> Unit)? = null,
        previewOnly: Boolean = false,
    ): Composition {
        val outW = outputWidth.coerceIn(64, 4096)
        val outH = outputHeight.coerceIn(64, 4096)
        val evenW = if (outW % 2 == 0) outW else outW - 1
        val evenH = if (outH % 2 == 0) outH else outH - 1
        val sequences = ArrayList<EditedMediaItemSequence>()
        val totalDurMs = (plan.totalDurationSec * 1000.0).toLong().coerceAtLeast(100L)
        val transparentPng = StudioTransformerRunner.ensureSolidCanvasPng(context, Color.TRANSPARENT)
        val bgPng = StudioTransformerRunner.ensureSolidCanvasPng(context, backgroundColorArgb)
        val fullCanvasPresentation = Presentation.createForWidthAndHeight(
            evenW,
            evenH,
            Presentation.LAYOUT_SCALE_TO_FIT,
        )

        data class MultiLayerSpan(
            val startMs: Long,
            val endMs: Long,
            val rect: StudioTimelineIr.NormalizedRect?,
            val alpha: Float,
            val fadeInMs: Long = 0L,
            val fadeOutMs: Long = 0L,
            val clip: app.pi.film.doc.FilmClip? = null,
        )
        val filmKeyframes = app.pi.film.render.FilmKeyframesParser.parseAll(plan.headCss)
        // Mirrors sequence inputId order (null = full-frame identity layer such as HTML or backmost bg).
        val compositorSpansByInputId = ArrayList<List<MultiLayerSpan>?>()
        val lutCache = HashMap<String, app.pi.film.color.CubeLut>()
        fun appendColorEffects(target: MutableList<Effect>, grade: app.pi.film.color.FilmColorGrade) {
            if (grade.isIdentity()) return
            val chain = grade.effectiveLutChain()
            val inlineGradeOnly = grade.copy(lutPath = null, lutChain = emptyList())
            if (!inlineGradeOnly.isIdentity()) {
                target.add(app.pi.film.color.FilmColorGlEffect(inlineGradeOnly))
            }
            for (rawEntry in chain) {
                val f = if (rawEntry.startsWith("/")) File(rawEntry) else File(projectDir, rawEntry)
                if (!f.isFile) continue
                val isCtf = f.extension.equals("ctf", ignoreCase = true) || f.extension.equals("clf", ignoreCase = true)
                if (isCtf) {
                    val parsed = runCatching {
                        app.pi.film.color.FilmCtfParser.parseAdjustGrade(f.readText(Charsets.UTF_8))
                    }.getOrNull()
                    if (parsed != null && !parsed.isIdentity()) {
                        target.add(app.pi.film.color.FilmColorGlEffect(parsed))
                    }
                } else {
                    val lut = lutCache.getOrPut(f.absolutePath) {
                        app.pi.film.color.CubeLutParser.parse(f.readText(Charsets.UTF_8))
                    }
                    target.add(app.pi.film.color.CubeLutGlEffect(lut, grade.lutStrength))
                }
            }
        }

        // Iterate front-to-back: zGroupIndex 0 is topmost (Media3 inputId 0).
        for (group in plan.layerGroups.sortedBy { it.zGroupIndex }) {
            when (group.kind) {
                app.pi.film.render.FilmLayerGroupKind.PAGE_STACK -> {
                    if (previewOnly) continue
                    for (pageLayer in group.layers) {
                        val rawHtml = pageHtmlResolver(pageLayer.clip) ?: continue
                        val pageClip = pageLayer.clip
                        val pageSize = app.pi.film.render.FilmCompiler.pageAuthoredSize(projectDir, pageClip, plan.width, plan.height)
                        val placement = app.pi.film.render.FilmCompiler.parseClipPlacement(
                            pageClip, plan.width, plan.height, ownSize = pageSize,
                        )
                        val boxW = (placement.width * evenW).roundToInt().coerceIn(16, evenW).let { if (it % 2 == 0) it else it - 1 }
                        val boxH = (placement.height * evenH).roundToInt().coerceIn(16, evenH).let { if (it % 2 == 0) it else it - 1 }
                        val rect = if (placement.isFullFrameOpaque()) null else StudioTimelineIr.NormalizedRect(
                            x = placement.x,
                            y = placement.y,
                            w = placement.width,
                            h = placement.height,
                        )
                        val pageStartMs = (pageClip.atSec * 1000.0).toLong().coerceAtLeast(0L)
                        val pageDurMs = (pageLayer.durationSec * 1000.0).toLong().coerceAtLeast(100L)
                            .coerceAtMost((totalDurMs - pageStartMs).coerceAtLeast(100L))
                        val pageOffsetMs = ((pageClip.fragment.startSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                        val pageSpeed = pageClip.speed.coerceIn(0.1, 100.0)
                        val estFrames = max(1, ((pageDurMs * plan.fps + 500L) / 1000L).toInt())
                        val bootstrap = app.pi.film.render.FilmOverridesRuntime.buildFilmHostBootstrapJs(
                            previewMode = false,
                            loop = pageClip.loopsPage,
                            keyframesJson = app.pi.film.render.FilmOverridesRuntime.extractKeyframesJson(plan.headCss),
                        )
                        val ovJson = app.pi.film.render.FilmOverridesRuntime.buildOverridesJson(pageClip.overrides)
                        val preScript = "<script>window.__piFilmInMs=$pageOffsetMs;window.__piFilmSpeed=$pageSpeed;</script>" +
                            "<script>$bootstrap;window.__piFilmOverrides=$ovJson;</script>"
                        val headInject = "<meta name=\"viewport\" content=\"width=${pageSize.first}, height=${pageSize.second}\">" +
                            "<style>html,body{margin:0;padding:0;background:transparent!important;}" +
                            plan.headCss.replace("</style", "") + "</style>" + preScript
                        val injectedHtml = injectBeforeScripts(rawHtml, headInject)
                        val fade = pageClip.overrides.firstOrNull { it.isClipLevel }?.fade
                        val fadeInMs = ((fade?.first ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                        val fadeOutMs = ((fade?.second ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)

                        val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                        if (pageStartMs > 16L) {
                            seqBuilder.addItem(
                                EditedMediaItem.Builder(
                                    MediaItem.Builder()
                                        .setUri(Uri.fromFile(transparentPng))
                                        .setImageDurationMs(pageStartMs)
                                        .build(),
                                )
                                    .setFrameRate(plan.fps)
                                    .setRemoveAudio(true)
                                    .build(),
                            )
                        }
                        val spacerItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(transparentPng))
                            .setImageDurationMs(pageDurMs)
                            .build()
                        val layerEffect = StudioGpuEffects.WebViewOesCompositeEffect(
                            html = injectedHtml,
                            baseDir = projectDir,
                            authoredWidth = pageSize.first,
                            authoredHeight = pageSize.second,
                            durationMs = pageDurMs,
                            timeOffsetMs = pageOffsetMs,
                            staticSinglePaint = pageLayer.isStaticHint,
                            transparentBackground = true,
                            fps = plan.fps,
                            totalFrames = estFrames,
                            bgColorArgb = Color.TRANSPARENT,
                            outputWidth = boxW,
                            outputHeight = boxH,
                            applyVideoDomFx = false,
                            layerMode = true,
                            onFrameProgress = onWebViewFrameProgress,
                        )
                        val pageEffects = ArrayList<Effect>(4)
                        pageEffects.add(layerEffect)
                        appendColorEffects(pageEffects, pageLayer.colorGrade)
                        val pageFilter = app.pi.film.treat.FilmCssFilterParser.parse(pageClip.style)
                        val pageFilterEffect = app.pi.film.treat.FilmCssFilterGlEffect(parsed = pageFilter)
                        if (!pageFilterEffect.isNoOp()) pageEffects.add(pageFilterEffect)
                        val edited = EditedMediaItem.Builder(spacerItem)
                            .setFrameRate(plan.fps)
                            .setRemoveAudio(true)
                            .setEffects(Effects(emptyList(), pageEffects))
                            .build()
                        seqBuilder.addItem(edited)

                        val tailMs = totalDurMs - (pageStartMs + pageDurMs)
                        if (tailMs > 16L) {
                            seqBuilder.addItem(
                                EditedMediaItem.Builder(
                                    MediaItem.Builder()
                                        .setUri(Uri.fromFile(transparentPng))
                                        .setImageDurationMs(tailMs)
                                        .build(),
                                )
                                    .setFrameRate(plan.fps)
                                    .setRemoveAudio(true)
                                    .build(),
                            )
                        }
                        sequences.add(seqBuilder.build())
                        compositorSpansByInputId.add(
                            listOf(MultiLayerSpan(pageStartMs, pageStartMs + pageDurMs, rect, placement.alpha, fadeInMs, fadeOutMs, pageClip)),
                        )
                    }
                }

                app.pi.film.render.FilmLayerGroupKind.VIDEO_OR_STILL -> {
                    val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    val spans = ArrayList<MultiLayerSpan>()
                    var cursorMs = 0L
                    for (layer in group.layers.sortedBy { it.clip.atSec }) {
                        val c = layer.clip
                        val startMs = (c.atSec * 1000.0).toLong().coerceAtLeast(0L)
                        val gapMs = startMs - cursorMs
                        if (gapMs > 16L) {
                            val gapItem = MediaItem.Builder()
                                .setUri(Uri.fromFile(transparentPng))
                                .setImageDurationMs(gapMs)
                                .build()
                            val gapEdited = EditedMediaItem.Builder(gapItem)
                                .setFrameRate(plan.fps)
                                .setRemoveAudio(true)
                            if (previewOnly) gapEdited.setDurationUs(gapMs * 1000L)
                            seqBuilder.addItem(gapEdited.build())
                            cursorMs += gapMs
                        }
                        val srcFile = if (c.src.startsWith("/")) File(c.src) else File(projectDir, c.src)
                        val inMs = ((c.fragment.startSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                        val outMs = c.fragment.endSec?.let { (it * 1000.0).toLong() }
                        val clipDurMs = (layer.durationSec * 1000.0).toLong().coerceAtLeast(100L)
                        val itemBuilder = MediaItem.Builder().setUri(Uri.fromFile(srcFile))
                        if (c.kind == app.pi.film.doc.FilmClipKind.STILL) {
                            itemBuilder.setImageDurationMs(clipDurMs)
                        } else if (outMs != null || inMs > 0L) {
                            val clipCfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(inMs)
                            if (outMs != null && outMs > inMs) clipCfg.setEndPositionMs(outMs)
                            itemBuilder.setClippingConfiguration(clipCfg.build())
                        }
                        val fillSpec = if (c.kind != app.pi.film.doc.FilmClipKind.PAGE) {
                            app.pi.film.treat.FilmFillParser.parse(c.style)
                        } else null
                        val finishLayers = if (c.kind != app.pi.film.doc.FilmClipKind.PAGE) {
                            app.pi.film.treat.FilmFinishParser.parseLayers(c.style)
                        } else emptyList()
                        val needsProbeSize = c.kind != app.pi.film.doc.FilmClipKind.PAGE &&
                            (fillSpec != null ||
                                finishLayers.any { kotlin.math.abs(it.vignette) > 1e-4f } ||
                                c.style.orEmpty().contains("width", ignoreCase = true) != c.style.orEmpty().contains("height", ignoreCase = true))
                        val ownSize = if (needsProbeSize) probeMediaSize(srcFile) else null
                        val placement = app.pi.film.render.FilmCompiler.parseClipPlacement(c, plan.width, plan.height, ownSize = ownSize)
                        val clipFade = c.overrides.firstOrNull { it.isClipLevel }?.fade
                        val clipFadeInMs = ((clipFade?.first ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                        val clipFadeOutMs = ((clipFade?.second ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                        val videoEffects = ArrayList<Effect>(7)
                        val boxW = ((placement.width * evenW).toInt().coerceIn(2, evenW)).let { if (it % 2 == 0) it else it - 1 }
                        val boxH = ((placement.height * evenH).toInt().coerceIn(2, evenH)).let { if (it % 2 == 0) it else it - 1 }
                        val layoutMode = if (placement.coverFit) {
                            Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                        } else {
                            Presentation.LAYOUT_SCALE_TO_FIT
                        }
                        val srcAspect = ownSize?.let { it.first.toFloat() / it.second.coerceAtLeast(1) }
                            ?: (boxW.toFloat() / boxH.coerceAtLeast(1))
                        val pictureRectInBox = run {
                            val boxAspect = (placement.width * evenW) / (placement.height * evenH).coerceAtLeast(1e-4f)
                            if (placement.coverFit) {
                                floatArrayOf(0f, 0f, 1f, 1f)
                            } else if (srcAspect > boxAspect) {
                                val chh = boxAspect / srcAspect
                                floatArrayOf(0f, (1f - chh) * 0.5f, 1f, chh)
                            } else {
                                val cww = srcAspect / boxAspect
                                floatArrayOf((1f - cww) * 0.5f, 0f, cww, 1f)
                            }
                        }
                        // Upstream fillPlan: a plain axis-aligned picture whose own rectangle already covers the
                        // whole stage has nothing to fill (no background pass needed).
                        val fillPlain = kotlin.math.abs(placement.rotateDeg) < 0.01f
                        val fillCoversStage = fillSpec != null && fillPlain && run {
                            val px = placement.x + pictureRectInBox[0] * placement.width
                            val py = placement.y + pictureRectInBox[1] * placement.height
                            px <= 0.001f && py <= 0.001f &&
                                px + pictureRectInBox[2] * placement.width >= 0.999f &&
                                py + pictureRectInBox[3] * placement.height >= 0.999f
                        }
                        val useFill = fillSpec != null && !fillCoversStage
                        val normRect: StudioTimelineIr.NormalizedRect? = if (useFill) {
                            // --of-fill: picture in its box, full stage composite built by FilmFillGlEffect.
                            videoEffects.add(Presentation.createForWidthAndHeight(boxW, boxH, layoutMode))
                            null
                        } else if (!placement.isFullFrameOpaque()) {
                            videoEffects.add(Presentation.createForWidthAndHeight(boxW, boxH, layoutMode))
                            StudioTimelineIr.NormalizedRect(
                                x = placement.x,
                                y = placement.y,
                                w = placement.width,
                                h = placement.height,
                            )
                        } else {
                            videoEffects.add(fullCanvasPresentation)
                            null
                        }
                        if (c.kind == app.pi.film.doc.FilmClipKind.VIDEO && srcFile.isFile) {
                            val treat = app.pi.film.treat.FilmTreatPlanner.parse(c)
                            if (treat.stabilizeStrength > 0f || treat.deflickerStrength > 0f || treat.denoiseStrength > 0f ||
                                treat.slowMotionMode != null || treat.motionBlurStrength > 0f || treat.reverse) {
                                val analysis = app.pi.film.treat.FilmMotionAnalyzer.analyze(
                                    videoFile = srcFile,
                                    inSec = inMs / 1000.0,
                                    outSec = outMs?.let { it / 1000.0 },
                                    cacheDir = File(projectDir, ".openfilm/cache"),
                                )
                                if (analysis != null) {
                                    if (treat.stabilizeStrength > 0f) {
                                        val strengthInt = treat.stabilizeStrength.toInt().coerceIn(1, 100)
                                        val steadyPlan = app.pi.film.treat.FilmStabilizer.steadyPlan(
                                            analysis.motion,
                                            app.pi.film.treat.FilmStabilizer.SteadyConfig(strengthInt, crop = treat.stabilizeCrop),
                                        )
                                        videoEffects.add(
                                            app.pi.film.treat.FilmStabilizeGlEffect(
                                                plan = steadyPlan,
                                                width = analysis.motion.width,
                                                height = analysis.motion.height,
                                                timesSec = analysis.motion.timesSec,
                                                startOffsetSec = inMs / 1000.0,
                                            ),
                                        )
                                    }
                                    if (treat.deflickerStrength > 0f && analysis.deflickerBands.size >= 4) {
                                        val frameGains = List(analysis.deflickerBands.size) { idx ->
                                            val raw = app.pi.film.treat.FilmDeflicker.evenGains(analysis.deflickerBands, idx)
                                            val k = treat.deflickerStrength.coerceIn(0f, 1f)
                                            FloatArray(raw.size) { b -> 1f + (raw[b] - 1f) * k }
                                        }
                                        videoEffects.add(
                                            app.pi.film.treat.FilmDeflickerGlEffect(
                                                frameBandGains = frameGains,
                                                timesSec = analysis.motion.timesSec,
                                                startOffsetSec = inMs / 1000.0,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        val treatSpec = app.pi.film.treat.FilmTreatPlanner.parse(c)
                        if (!useFill && (treatSpec.flipX || treatSpec.flipY)) {
                            videoEffects.add(
                                ScaleAndRotateTransformation.Builder()
                                    .setScale(if (treatSpec.flipX) -1f else 1f, if (treatSpec.flipY) -1f else 1f)
                                    .build(),
                            )
                        }
                        if (!useFill && kotlin.math.abs(placement.rotateDeg) > 0.01f) {
                            videoEffects.add(
                                ScaleAndRotateTransformation.Builder()
                                    .setRotationDegrees(placement.rotateDeg)
                                    .build(),
                            )
                        }
                        val colorResolved = app.pi.film.color.FilmColorPipeline.resolve(projectDir, c)
                        if (colorResolved != null) {
                            videoEffects.add(app.pi.film.color.FilmColorLutGlEffect(colorResolved.baked))
                        } else {
                            appendColorEffects(videoEffects, layer.colorGrade)
                        }
                        val cssFilter = app.pi.film.treat.FilmCssFilterParser.parse(c.style)
                        if (useFill) {
                            // Fill composite: foreground finish + CSS filter, background blur/color, one layer.
                            videoEffects.add(
                                app.pi.film.treat.FilmFillGlEffect(
                                    inW = boxW,
                                    inH = boxH,
                                    outW = evenW,
                                    outH = evenH,
                                    boxX = placement.x,
                                    boxY = placement.y,
                                    boxW = placement.width,
                                    boxH = placement.height,
                                    srcAspect = srcAspect,
                                    coverFit = placement.coverFit,
                                    rotateDeg = placement.rotateDeg,
                                    flipX = treatSpec.flipX,
                                    flipY = treatSpec.flipY,
                                    fill = fillSpec!!,
                                    finishLayers = finishLayers,
                                    cssFilter = cssFilter,
                                ),
                            )
                        } else {
                            if (finishLayers.isNotEmpty()) {
                                videoEffects.add(
                                    app.pi.film.treat.FilmFinishGlEffect(
                                        layers = finishLayers,
                                        pictureRect = pictureRectInBox,
                                        stageWidth = plan.width.toFloat(),
                                        stageHeight = plan.height.toFloat(),
                                    ),
                                )
                            }
                            val cssFilterEffect = app.pi.film.treat.FilmCssFilterGlEffect(parsed = cssFilter)
                            if (!cssFilterEffect.isNoOp()) videoEffects.add(cssFilterEffect)
                        }
                        val editedBuilder = EditedMediaItem.Builder(itemBuilder.build())
                            .setFrameRate(plan.fps)
                            .setRemoveAudio(true)
                            .setEffects(Effects(emptyList(), videoEffects))
                        if (previewOnly) {
                            val srcDurUs = if (c.kind == app.pi.film.doc.FilmClipKind.STILL) {
                                clipDurMs * 1000L
                            } else {
                                val inU = ((c.fragment.startSec ?: 0.0) * 1_000_000.0).toLong()
                                val outU = c.fragment.endSec?.let { (it * 1_000_000.0).toLong() }
                                    ?: (inU + (clipDurMs * 1000.0 * c.speed.coerceAtLeast(0.1)).toLong())
                                (outU - inU).coerceAtLeast(1000L)
                            }
                            editedBuilder.setDurationUs(srcDurUs.coerceAtLeast(1000L))
                        }
                        if (c.kind == app.pi.film.doc.FilmClipKind.VIDEO) {
                            val inSecV = inMs / 1000.0
                            val outSecV = c.fragment.endSec ?: (inSecV + clipDurMs / 1000.0 * c.speed.coerceAtLeast(0.1))
                            val speedProvider = if (c.speedCurve.size >= 2) {
                                app.pi.film.audio.FilmSpeedProvider.build(c.speedCurve, inSecV, outSecV, c.speed)
                            } else {
                                StudioMedia3Effects.buildSpeedProvider(c.speed.toFloat(), emptyList())
                            }
                            speedProvider?.let {
                                editedBuilder.setSpeed(SpeedParameters(it, true))
                            }
                        }
                        seqBuilder.addItem(editedBuilder.build())
                        spans.add(MultiLayerSpan(startMs, startMs + clipDurMs, normRect, placement.alpha, clipFadeInMs, clipFadeOutMs, c))
                        cursorMs = startMs + clipDurMs
                    }
                    val tailMs = totalDurMs - cursorMs
                    if (tailMs > 16L) {
                        val tailItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(transparentPng))
                            .setImageDurationMs(tailMs)
                            .build()
                        val tailEdited = EditedMediaItem.Builder(tailItem)
                            .setFrameRate(plan.fps)
                            .setRemoveAudio(true)
                        if (previewOnly) tailEdited.setDurationUs(tailMs * 1000L)
                        seqBuilder.addItem(tailEdited.build())
                    }
                    sequences.add(seqBuilder.build())
                    compositorSpansByInputId.add(spans)
                }
            }
        }

        // Caption track overlay (topmost): build one WebView page with all WebVTT cues.
        val captionHtml = if (previewOnly) null else buildCaptionOverlayHtml(projectDir, plan)
        if (captionHtml != null) {
            val capBootstrap = "<script>window.__piSeek = function(ms){var t=ms/1000.0;var els=document.querySelectorAll('.pi-cue');for(var i=0;i<els.length;i++){var e=els[i];var s=parseFloat(e.getAttribute('data-s')||'0');var en=parseFloat(e.getAttribute('data-e')||'0');e.style.display=(t>=s&&t<en)?'block':'none';}};</script>"
            val capInjected = injectBeforeScripts(captionHtml, "<style>html,body{margin:0;padding:0;background:transparent!important;}</style>" + capBootstrap)
            val capEstFrames = max(1, ((totalDurMs * plan.fps + 500L) / 1000L).toInt())
            val capEffect = StudioGpuEffects.WebViewOesCompositeEffect(
                html = capInjected,
                baseDir = projectDir,
                authoredWidth = evenW,
                authoredHeight = evenH,
                durationMs = totalDurMs,
                timeOffsetMs = 0L,
                staticSinglePaint = false,
                transparentBackground = true,
                fps = plan.fps,
                totalFrames = capEstFrames,
                bgColorArgb = Color.TRANSPARENT,
                outputWidth = evenW,
                outputHeight = evenH,
                applyVideoDomFx = false,
                layerMode = true,
                onFrameProgress = onWebViewFrameProgress,
            )
            val capSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                .addItem(
                    EditedMediaItem.Builder(
                        MediaItem.Builder()
                            .setUri(Uri.fromFile(transparentPng))
                            .setImageDurationMs(totalDurMs)
                            .build(),
                    )
                        .setFrameRate(plan.fps)
                        .setRemoveAudio(true)
                        .setEffects(Effects(emptyList(), listOf<Effect>(capEffect)))
                        .build(),
                )
                .build()
            // Insert at the very front so captions composite above all tracks (inputId 0 = topmost).
            sequences.add(0, capSeq)
            compositorSpansByInputId.add(0, listOf(MultiLayerSpan(0L, totalDurMs, null, 1f)))
        }

        // Backmost opaque canvas guarantees deterministic background below transparent bottom HTML layers,
        // gaps and faded/positioned clips. A single full-frame opaque clip covering the whole film (with only
        // GL effects such as grade/finish/CSS filter/fill) needs none: it renders as ONE sequence on the
        // Media3 single-input fast path instead of a 2-sequence compositor pass.
        val videoLikeLayers = plan.layers.filter {
            it.kind != app.pi.film.doc.FilmClipKind.SOUND && it.kind != app.pi.film.doc.FilmClipKind.PAGE
        }
        val hasPageStack = !previewOnly && plan.layerGroups.any { it.kind == app.pi.film.render.FilmLayerGroupKind.PAGE_STACK }
        val singleFullCover = !hasPageStack && captionHtml == null && videoLikeLayers.size == 1 && run {
            val l = videoLikeLayers[0]
            val c = l.clip
            val fill = app.pi.film.treat.FilmFillParser.parse(c.style)
            val placement = app.pi.film.render.FilmCompiler.parseClipPlacement(c, plan.width, plan.height)
            val hasFade = c.overrides.firstOrNull { it.isClipLevel }?.fade != null
            c.atSec <= 0.001 && l.durationSec >= plan.totalDurationSec - 0.02 &&
                !hasFade && (fill != null || placement.isFullFrameOpaque())
        }
        if (!singleFullCover) {
            val bgEdited = EditedMediaItem.Builder(
                MediaItem.Builder()
                    .setUri(Uri.fromFile(bgPng))
                    .setImageDurationMs(totalDurMs)
                    .build(),
            )
                .setFrameRate(plan.fps)
                .setRemoveAudio(true)
                .setEffects(Effects(emptyList(), listOf(fullCanvasPresentation)))
            if (previewOnly) bgEdited.setDurationUs(totalDurMs * 1000L)
            sequences.add(
                EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    .addItem(bgEdited.build())
                    .build(),
            )
            compositorSpansByInputId.add(null)
        }

        // Resolve speech/active ducking windows only when at least one clip asks for duckDb > 0.
        val needsDuck = plan.audioClips.any { it.duckDb != null && it.duckDb > 0.0 }
        val autoDuckWindows: List<LongRange> = if (needsDuck) {
            val speech = ArrayList<LongRange>()
            for (other in plan.audioClips) {
                if (other.duckDb != null && other.duckDb > 0.0) continue
                if (other.role != app.pi.film.audio.SoundRole.VOICE && other.role != app.pi.film.audio.SoundRole.MIXED) continue
                val f = if (other.src.startsWith("/")) File(other.src) else File(projectDir, other.src)
                if (!f.isFile) continue
                val startArg = (other.inSec * 1000.0).toLong().takeIf { it > 0L } ?: -1L
                val endArg = other.outSec?.let { (it * 1000.0).toLong() }?.takeIf { startArg < 0L || it > startArg } ?: -1L
                val report = runCatching {
                    MediaAnalyzerEngine.analyzeAudio(
                        context = context,
                        source = f.absolutePath,
                        startMs = startArg,
                        endMs = endArg,
                        computeBeats = false,
                    )
                }.getOrNull() ?: continue
                val chosen = if (report.speechRanges.isNotEmpty()) report.speechRanges else report.activeRanges
                if (chosen.isNotEmpty()) {
                    val clipDurMs = other.outSec?.let { ((it - other.inSec) / other.speed.coerceAtLeast(0.1) * 1000.0).toLong() }
                    speech.addAll(
                        StudioAudioTrackSequencer.mapClipIntervalsToTimelineWindows(
                            intervals = chosen,
                            timelineStartMs = (other.atSec * 1000.0).toLong().coerceAtLeast(0L),
                            maxTimelineDurMs = clipDurMs,
                            baseSpeed = other.speed.toFloat(),
                        ),
                    )
                }
            }
            speech
        } else {
            emptyList()
        }

        // Attach audio tracks with timeline gaps, FilmAudioDsp, fades, keyframe volume automation, and ducking.
        val audioStreamCache = HashMap<String, Boolean>()
        fun hasAudioStream(file: File): Boolean = audioStreamCache.getOrPut(file.absolutePath) {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                !mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO).isNullOrBlank()
            } catch (_: Exception) {
                true
            } finally {
                runCatching { mmr.release() }
            }
        }
        for (a in plan.audioClips) {
            val clipObj = plan.layers.firstOrNull { it.clip.id == a.clipId }?.clip
                ?: app.pi.film.doc.FilmClip(a.clipId, app.pi.film.doc.FilmClipKind.SOUND, a.src)
            val repairFile = app.pi.film.audio.FilmAudioVoices.audioRepairFile(clipObj, projectDir)
            val f = repairFile ?: (if (a.src.startsWith("/")) File(a.src) else File(projectDir, a.src))
            if (!f.isFile) continue
            if (clipObj.kind == app.pi.film.doc.FilmClipKind.VIDEO && !hasAudioStream(f)) continue
            val itemBuilder = MediaItem.Builder().setUri(Uri.fromFile(f))
            val inMs = (a.inSec * 1000.0).toLong().coerceAtLeast(0L)
            val outMs = a.outSec?.let { (it * 1000.0).toLong() }
            if (outMs != null || inMs > 0L) {
                val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(inMs)
                if (outMs != null && outMs > inMs) cfg.setEndPositionMs(outMs)
                itemBuilder.setClippingConfiguration(cfg.build())
            }
            val atMs = (a.atSec * 1000.0).toLong().coerceAtLeast(0L)
            val approxDurMs = if (outMs != null && outMs > inMs) {
                if (a.speedCurve.size >= 2) {
                    (app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(a.speedCurve, inMs / 1000.0, outMs / 1000.0) * 1000.0).toLong()
                } else {
                    ((outMs - inMs) / a.speed.coerceAtLeast(0.1)).toLong()
                }
            } else {
                (totalDurMs - atMs).coerceAtLeast(100L)
            }
            val audioProcs = ArrayList<AudioProcessor>(4)
            val dspProc = app.pi.film.audio.FilmAudioDspProcessor(
                gainLinear = a.gainLinear,
                audio = a.audioDsp,
                voiceCleanAmount = a.voiceCleanAmount,
            )
            if (!dspProc.isNoOp()) audioProcs.add(dspProc)
            val pitchFactor = app.pi.film.audio.FilmAudioVoices.pitchFactor(a.audioDsp)
            if (kotlin.math.abs(pitchFactor - 1f) > 0.005f) {
                val sonic = androidx.media3.common.audio.SonicAudioProcessor()
                sonic.setPitch(pitchFactor)
                sonic.setSpeed(1f)
                audioProcs.add(sonic)
            }
            if (a.volumeKeys.isNotEmpty()) {
                // Upstream clipLevels: source-second volume points mapped onto the film (speed curve / reverse aware),
                // then evaluated with the exact cube-root level line + named easings (film-doc.mjs levelAt).
                val levels = app.pi.film.audio.FilmDucking.clipLevels(
                    keys = a.volumeKeys,
                    inSec = a.inSec,
                    outSec = a.outSec,
                    speed = a.speed,
                    speedCurve = a.speedCurve,
                    reverse = a.reverse,
                )
                app.pi.film.audio.FilmDucking.buildGainProvider(levels)?.let { gp ->
                    audioProcs.add(androidx.media3.common.audio.GainProcessor(gp))
                }
            }
            if (a.duckDb != null && a.duckDb > 0.0 && autoDuckWindows.isNotEmpty()) {
                // Upstream ducking.mjs: BEFORE=0.18 s, AFTER=0.65 s, HOLD=1.2 s dips merge, ease-in-out ramps.
                val wordsSec = autoDuckWindows.map { it.first / 1000.0 to it.last / 1000.0 }
                val heard = app.pi.film.audio.FilmDucking.Heard(
                    src = a.src,
                    at = a.atSec,
                    from = a.inSec,
                    to = a.outSec ?: (a.inSec + (approxDurMs / 1000.0) * a.speed.coerceAtLeast(0.1)),
                    speed = a.speed,
                    speedCurve = a.speedCurve,
                    reverse = a.reverse,
                )
                val levels = app.pi.film.audio.FilmDucking.duckedLevels(heard, wordsSec, a.duckDb)
                app.pi.film.audio.FilmDucking.buildGainProvider(levels)?.let { gp ->
                    audioProcs.add(androidx.media3.common.audio.GainProcessor(gp))
                }
            }
            val fadeInMs = (a.fadeInSec * 1000.0).toLong().coerceAtLeast(0L)
            val fadeOutMs = (a.fadeOutSec * 1000.0).toLong().coerceAtLeast(0L)
            if (fadeInMs > 0L || fadeOutMs > 0L) {
                val fadeProc = StudioAudioGainFadeProcessor(
                    volume = 1f,
                    fadeInMs = fadeInMs,
                    fadeOutMs = fadeOutMs,
                    durationMs = approxDurMs,
                    timelineStartMs = atMs,
                )
                if (!fadeProc.isNoOp()) audioProcs.add(fadeProc)
            }
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            if (atMs > 0L) seqBuilder.addGap(atMs * 1000L)
            val audioEditedBuilder = EditedMediaItem.Builder(itemBuilder.build())
                .setRemoveVideo(true)
                .apply {
                    if (audioProcs.isNotEmpty()) setEffects(Effects(audioProcs, emptyList()))
                    if (previewOnly) {
                        val srcDurUs = if (outMs != null && outMs > inMs) (outMs - inMs) * 1000L
                        else (approxDurMs * 1000.0 * a.speed.coerceAtLeast(0.1)).toLong()
                        setDurationUs(srcDurUs.coerceAtLeast(1000L))
                    }
                }
            val audioSpeedProvider = if (a.speedCurve.size >= 2) {
                val inSecA = inMs / 1000.0
                val outSecA = outMs?.let { it / 1000.0 } ?: (inSecA + approxDurMs / 1000.0 * a.speed.coerceAtLeast(0.1))
                app.pi.film.audio.FilmSpeedProvider.build(a.speedCurve, inSecA, outSecA, a.speed)
            } else {
                StudioMedia3Effects.buildSpeedProvider(a.speed.toFloat(), emptyList())
            }
            audioSpeedProvider?.let {
                audioEditedBuilder.setSpeed(SpeedParameters(it, a.audioDsp?.preservesPitch ?: true))
            }
            seqBuilder.addItem(audioEditedBuilder.build())
            sequences.add(seqBuilder.build())
        }

        val compBuilder = Composition.Builder(sequences)
        // Only install VideoCompositorSettings when it actually does something: multiple video sequences
        // (overlay/stacking) or a span with non-identity rect/alpha/fade/keyframes. A single full-frame opaque
        // sequence without compositor settings stays on Media3's single-input fast path.
        val videoSequenceCount = compositorSpansByInputId.size
        val anySpanNeedsCompositor = compositorSpansByInputId.any { list ->
            list != null && list.any { sp ->
                sp.rect != null || sp.alpha < 0.999f || sp.fadeInMs > 0L || sp.fadeOutMs > 0L ||
                    (sp.clip != null && filmKeyframes.isNotEmpty() &&
                        app.pi.film.render.FilmKeyframesParser.parseAnimation(sp.clip.style) != null)
            }
        }
        if (videoSequenceCount > 1 || anySpanNeedsCompositor) {
            val hiddenOverlay = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
            val identityOverlay = StaticOverlaySettings.Builder().build()
            compBuilder.setVideoCompositorSettings(
                object : VideoCompositorSettings {
                    override fun getOutputSize(inputSizes: List<Media3Size>): Media3Size = Media3Size(evenW, evenH)

                    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                        val spans = compositorSpansByInputId.getOrNull(inputId) ?: return identityOverlay
                        val tMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                        val active = spans.firstOrNull { tMs in it.startMs..it.endMs } ?: return hiddenOverlay
                        var a = active.alpha
                        if (active.fadeInMs > 0L && tMs - active.startMs < active.fadeInMs) {
                            a *= ((tMs - active.startMs).toFloat() / active.fadeInMs.toFloat()).coerceIn(0f, 1f)
                        }
                        if (active.fadeOutMs > 0L && active.endMs - tMs < active.fadeOutMs) {
                            a *= ((active.endMs - tMs).toFloat() / active.fadeOutMs.toFloat()).coerceIn(0f, 1f)
                        }
                        var rect = active.rect
                        val clip = active.clip
                        if (clip != null) {
                            val anim = app.pi.film.render.FilmKeyframesParser.stateForClip(
                                clip = clip,
                                keyframes = filmKeyframes,
                                timeSec = tMs / 1000.0,
                                stageWidth = plan.width.toFloat(),
                                stageHeight = plan.height.toFloat(),
                            )
                            if (kotlin.math.abs(anim.translateX) > 0.01f || kotlin.math.abs(anim.translateY) > 0.01f ||
                                kotlin.math.abs(anim.scaleX - 1f) > 1e-4f || kotlin.math.abs(anim.scaleY - 1f) > 1e-4f) {
                                val base = rect ?: StudioTimelineIr.NormalizedRect()
                                val cx = base.x + base.w * 0.5f + anim.translateX / plan.width.toFloat()
                                val cy = base.y + base.h * 0.5f + anim.translateY / plan.height.toFloat()
                                val nw = (base.w * anim.scaleX).coerceAtLeast(0.001f)
                                val nh = (base.h * anim.scaleY).coerceAtLeast(0.001f)
                                rect = StudioTimelineIr.NormalizedRect(
                                    x = cx - nw * 0.5f,
                                    y = cy - nh * 0.5f,
                                    w = nw,
                                    h = nh,
                                )
                            }
                            a *= anim.opacity.coerceIn(0f, 1f)
                        }
                        if (rect == null && a >= 0.999f) return identityOverlay
                        return rectToMedia3OverlaySettings(rect, alpha = a, scaleToRect = false)
                    }
                },
            )
        }
        return compBuilder.build()
    }

    private fun probeMediaSize(file: File): Pair<Int, Int>? {
        if (!file.isFile) return null
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) w to h else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun injectBeforeScripts(rawHtml: String, snippet: String): String {
        val headOpen = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(rawHtml)
        if (headOpen != null) {
            val idx = headOpen.range.last + 1
            return rawHtml.substring(0, idx) + snippet + rawHtml.substring(idx)
        }
        val htmlOpen = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(rawHtml)
        if (htmlOpen != null) {
            val idx = htmlOpen.range.last + 1
            return rawHtml.substring(0, idx) + "<head>$snippet</head>" + rawHtml.substring(idx)
        }
        return snippet + rawHtml
    }

    private fun buildCaptionOverlayHtml(projectDir: File, plan: app.pi.film.render.FilmRenderPlan): String? {
        if (plan.captionFiles.isEmpty()) return null
        val cues = ArrayList<app.pi.film.audio.CaptionCue>()
        val styles = ArrayList<String>()
        for (src in plan.captionFiles) {
            val f = if (src.startsWith("/")) File(src) else File(projectDir, src)
            if (!f.isFile) continue
            val doc = runCatching { app.pi.film.audio.FilmCaptions.parseVtt(f.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            cues.addAll(doc.cues)
            styles.addAll(doc.styles)
        }
        if (cues.isEmpty()) return null
        val css = styles.joinToString("\n").replace("::cue", ".pi-cue")
        fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = cues.joinToString("\n") { cue ->
            val settings = cue.settings.orEmpty()
            val align = Regex("align:(\\w+)").find(settings)?.groupValues?.get(1) ?: "center"
            val line = Regex("line:([0-9.]+%?)").find(settings)?.groupValues?.get(1)
            val pos = Regex("position:([0-9.]+%?)").find(settings)?.groupValues?.get(1)
            val extra = buildString {
                if (line != null) append("bottom:${if (line.endsWith("%")) (100.0 - line.removeSuffix("%").toDoubleOrNull().let { it ?: 10.0 }).coerceIn(0.0, 90.0) else 8.0}%;")
                if (pos != null) append("left:${pos};transform:translateX(-50%);")
            }
            "<div class=\"pi-cue\" data-s=\"${cue.startSec}\" data-e=\"${cue.endSec}\" style=\"display:none;position:absolute;left:50%;bottom:8%;transform:translateX(-50%);max-width:86%;text-align:center;color:#fff;font-size:42px;font-family:sans-serif;text-shadow:0 2px 6px rgba(0,0,0,.85);$extra\">${esc(cue.text.replace("\n", "<br>"))}</div>"
        }
        return "<!doctype html><html><head><meta name=\"viewport\" content=\"width=${plan.width}, height=${plan.height}\"><style>$css .pi-cue{box-sizing:border-box;}</style></head><body style=\"margin:0;background:transparent;\">$body</body></html>"
    }
}
