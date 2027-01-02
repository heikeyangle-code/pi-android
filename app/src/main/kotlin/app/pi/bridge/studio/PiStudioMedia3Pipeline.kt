package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.media3.transformer.StudioVfrClockAssetLoader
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

    private val SIZING_EFFECT_TYPES = setOf("crop", "scale_rotate", "fit", "blur_bg", "lanczos")

    /**
     * Only pixel-independent linear color effects may run after an early downscale without
     * changing semantics: Media3 implements them as RgbMatrix (`hsl` uses Rec.709/BT.2020
     * multiplicative RgbMatrix), which commutes with bilinear resampling. Nonlinear effects
     * (`lut`), blurs, and geometric effects stay at source resolution and keep original pass order.
     */
    private val EARLY_DOWNSCALE_SAFE_EFFECT_TYPES = setOf("brightness", "contrast", "hsl", "rgb", "filter")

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
        if (ir.videoClips.any { clip -> clip.fit != ir.fit || clip.videoEffects.any { it.type in SIZING_EFFECT_TYPES || it.type == "fps" } }) {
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
        val rotationDegrees: Float = 0f,
    )

    internal fun computeMaxPipBoxFraction(clip: StudioTimelineIr.VideoClipIr): Pair<Float, Float> {
        val base = clip.rect ?: StudioTimelineIr.NormalizedRect()
        var maxW = base.w
        var maxH = base.h
        for (kf in clip.rectKeyframes) {
            if (kf.w > maxW) maxW = kf.w
            if (kf.h > maxH) maxH = kf.h
        }
        return maxW.coerceIn(0.01f, 1f) to maxH.coerceIn(0.01f, 1f)
    }

    internal fun computePipPresentationBoxPx(
        clip: StudioTimelineIr.VideoClipIr,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Pair<Int, Int> {
        val (maxW, maxH) = computeMaxPipBoxFraction(clip)
        val boxW = StudioDirectStillRenderer.roundToEvenDim((maxW * canvasWidth).roundToInt().coerceIn(16, canvasWidth))
        val boxH = StudioDirectStillRenderer.roundToEvenDim((maxH * canvasHeight).roundToInt().coerceIn(16, canvasHeight))
        return boxW to boxH
    }

    internal fun computeOverlayNdcGeometry(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float = 1f,
        scaleToRect: Boolean = false,
        rotationDegrees: Float = 0f,
    ): OverlayNdcGeometry {
        val r = rect ?: StudioTimelineIr.NormalizedRect()
        val w = r.w.coerceIn(0.01f, 4f)
        val h = r.h.coerceIn(0.01f, 4f)
        val cx = r.x + w * 0.5f
        val cy = r.y + h * 0.5f
        return OverlayNdcGeometry(
            ndcX = (cx * 2f - 1f).coerceIn(-2f, 2f),
            ndcY = (1f - cy * 2f).coerceIn(-2f, 2f),
            scaleX = if (scaleToRect) w else 1f,
            scaleY = if (scaleToRect) h else 1f,
            alpha = alpha.coerceIn(0f, 1f),
            rotationDegrees = rotationDegrees,
        )
    }

    internal fun computeDynamicPipOverlayGeometry(
        state: StudioMedia3Effects.PipKeyframe,
        presentedBoxW: Int,
        presentedBoxH: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ): OverlayNdcGeometry {
        val actualWFrac = (presentedBoxW.toFloat() / canvasWidth.coerceAtLeast(1).toFloat()).coerceAtLeast(1e-3f)
        val actualHFrac = (presentedBoxH.toFloat() / canvasHeight.coerceAtLeast(1).toFloat()).coerceAtLeast(1e-3f)
        val w = state.w.coerceIn(0.01f, 4f)
        val h = state.h.coerceIn(0.01f, 4f)
        val cx = state.x + w * 0.5f
        val cy = state.y + h * 0.5f
        return OverlayNdcGeometry(
            ndcX = (cx * 2f - 1f).coerceIn(-2f, 2f),
            ndcY = (1f - cy * 2f).coerceIn(-2f, 2f),
            scaleX = (w / actualWFrac).coerceIn(0.01f, 8f),
            scaleY = (h / actualHFrac).coerceIn(0.01f, 8f),
            alpha = state.alpha.coerceIn(0f, 1f),
            rotationDegrees = state.rotationDegrees,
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
        rotationDegrees: Float = 0f,
    ): StaticOverlaySettings {
        val g = computeOverlayNdcGeometry(rect, alpha, scaleToRect, rotationDegrees)
        return StaticOverlaySettings.Builder()
            .setScale(g.scaleX, g.scaleY)
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(g.ndcX, g.ndcY)
            .setRotationDegrees(g.rotationDegrees)
            .setAlphaScale(g.alpha)
            .build()
    }

    internal fun pipStateToMedia3OverlaySettings(
        state: StudioMedia3Effects.PipKeyframe,
        presentedBoxW: Int,
        presentedBoxH: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ): StaticOverlaySettings {
        val g = computeDynamicPipOverlayGeometry(state, presentedBoxW, presentedBoxH, canvasWidth, canvasHeight)
        return StaticOverlaySettings.Builder()
            .setScale(g.scaleX, g.scaleY)
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(g.ndcX, g.ndcY)
            .setRotationDegrees(g.rotationDegrees)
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


    /**
     * Prevents 50MP–200MP camera photos from blowing up `GL_MAX_TEXTURE_SIZE` or causing OOM in
     * Media3 `ImageAssetLoader` while leaving `retainUltraHdr` Gainmap originals and normal-sized
     * photos completely untouched.
     */
    private fun maybePresampleLargeImageUri(
        context: Context,
        uri: Uri,
        clip: StudioTimelineIr.VideoClipIr,
        ir: StudioTimelineIr.TimelineIr,
        tempFiles: MutableList<File>,
    ): Uri {
        if (!clip.isImage || ir.retainUltraHdr) return uri
        if (clip.videoEffects.any { it.type == "crop" || it.type == "scale_rotate" }) return uri
        val maxOut = max(ir.width, ir.height).coerceIn(1080, 3840)
        val threshold = maxOut * 2
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                BitmapFactory.decodeFile(uri.path, bounds)
            } else {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            }
        }
        val srcMax = max(bounds.outWidth, bounds.outHeight)
        if (srcMax <= threshold || bounds.outWidth <= 0 || bounds.outHeight <= 0) return uri

        val sourceSpec = uri.path?.takeIf { uri.scheme == "file" } ?: uri.toString()
        val bmp = runCatching {
            MediaPathResolver.decodeBitmap(
                context = context,
                rawSource = sourceSpec,
                maxSide = maxOut,
                allowHardware = false,
            )
        }.getOrNull() ?: return uri
        return try {
            val isAlpha = bmp.hasAlpha()
            val ext = if (isAlpha) "png" else "jpg"
            val tmp = File(context.cacheDir, "studio_img_${System.nanoTime()}.$ext")
            FileOutputStream(tmp).use { fos ->
                if (isAlpha) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                } else {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                }
            }
            synchronized(tempFiles) { tempFiles.add(tmp) }
            Uri.fromFile(tmp)
        } catch (_: Throwable) {
            uri
        } finally {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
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
        stripAllAudio: Boolean = false,
        onWebViewFrameProgress: ((Long) -> Unit)? = null,
        onWebViewEffectAttached: (() -> Unit)? = null,
        captureDiagnostics: StudioGpuEffects.StudioCaptureDiagnostics? = null,
    ): Composition {
        val isPassthrough = !forceNoPassthrough &&
            plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH &&
            frameTap == null
        val bakedIr = if (!stripAllAudio && !isPassthrough) {
            StudioWebAudioFxBaker.bakeIfNeeded(
                context = context,
                ir = ir,
                baseDir = baseDir,
                clipProbes = plan.clipProbes,
                tempFiles = tempFiles,
                mixAudioToM4a = { subIr ->
                    val tmpMix = File(context.cacheDir, "studio_master_mix_${System.nanoTime()}.m4a")
                    synchronized(tempFiles) { tempFiles.add(tmpMix) }
                    val audioOnlyComp = buildMedia3CompositionCore(
                        context = context,
                        ir = subIr,
                        plan = plan.copy(
                            tier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
                            passthrough = plan.passthrough.copy(
                                canTransmuxVideo = false,
                                canTransmuxAudio = false,
                                canSmartTrim = false,
                            ),
                        ),
                        baseDir = baseDir,
                        container = PiMuxerFactory.OutputContainer.M4A,
                        tempFiles = tempFiles,
                        frameTap = null,
                        segmentOffsetMs = segmentOffsetMs,
                        segmentDurationMs = segmentDurationMs,
                        isPassthrough = false,
                        stripAllAudio = false,
                        onWebViewFrameProgress = null,
                        onWebViewEffectAttached = null,
                        captureDiagnostics = null,
                    )
                    if (StudioTransformerRunner.runAudioMixToTempM4a(context, audioOnlyComp, tmpMix)) {
                        tmpMix
                    } else {
                        runCatching { tmpMix.delete() }
                        null
                    }
                },
            )
        } else {
            ir
        }
        return buildMedia3CompositionCore(
            context = context,
            ir = bakedIr,
            plan = plan,
            baseDir = baseDir,
            container = container,
            tempFiles = tempFiles,
            frameTap = frameTap,
            segmentOffsetMs = segmentOffsetMs,
            segmentDurationMs = segmentDurationMs,
            isPassthrough = isPassthrough,
            stripAllAudio = stripAllAudio,
            onWebViewFrameProgress = onWebViewFrameProgress,
            onWebViewEffectAttached = onWebViewEffectAttached,
            captureDiagnostics = captureDiagnostics,
        )
    }

    private fun buildMedia3CompositionCore(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        tempFiles: MutableList<File>,
        frameTap: InPipelineFrameTapEffect?,
        segmentOffsetMs: Long,
        segmentDurationMs: Long,
        isPassthrough: Boolean,
        stripAllAudio: Boolean,
        onWebViewFrameProgress: ((Long) -> Unit)?,
        onWebViewEffectAttached: (() -> Unit)?,
        captureDiagnostics: StudioGpuEffects.StudioCaptureDiagnostics?,
    ): Composition {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val applyAudioEffects = !stripAllAudio && (!plan.passthrough.canTransmuxAudio || !isPassthrough)

        fun buildEditedVideoClip(
            clip: StudioTimelineIr.VideoClipIr,
            probe: StudioSmartPlanner.StreamProbe?,
            forceRemoveAudio: Boolean = false,
            perClipVideoEffects: List<Effect> = emptyList(),
        ): EditedMediaItem {
            val rawUri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
            val uri = maybePresampleLargeImageUri(context, rawUri, clip, ir, tempFiles)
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
                    combinedVideoEffects.addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = preEffects,
                            baseDir = baseDir,
                            sourceFps = clipSourceFps,
                            totalDurationMs = clipDur,
                            canvasWidth = ir.width,
                            canvasHeight = ir.height,
                        ),
                    )
                }
                combinedVideoEffects.addAll(perClipVideoEffects)
                if (overlayEffects.isNotEmpty()) {
                    combinedVideoEffects.addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = overlayEffects,
                            baseDir = baseDir,
                            sourceFps = clipSourceFps,
                            totalDurationMs = clipDur,
                            canvasWidth = ir.width,
                            canvasHeight = ir.height,
                        ),
                    )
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

        val globalPreEffects = ir.videoEffects.filter { !it.isOverlay() }
        val globalOverlays = ir.videoEffects.filter { it.isOverlay() }
        val pureTopOverlayStatic = if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
            if (ir.videoClips.isEmpty()) {
                StudioUnifiedVideoHtml.PureTopOverlayAnalysis(eligible = true)
            } else {
                StudioUnifiedVideoHtml.analyzePureTopOverlay(
                    html = ir.assembledHtml,
                    videoClips = ir.videoClips,
                    probes = plan.clipProbes,
                    allowPureUiScript = false,
                )
            }
        } else {
            StudioUnifiedVideoHtml.PureTopOverlayAnalysis(eligible = false)
        }
        val pureTopOverlayLive = if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
            if (pureTopOverlayStatic.eligible) {
                pureTopOverlayStatic
            } else if (ir.videoClips.isEmpty()) {
                StudioUnifiedVideoHtml.PureTopOverlayAnalysis(eligible = true)
            } else {
                StudioUnifiedVideoHtml.analyzePureTopOverlay(
                    html = ir.assembledHtml,
                    videoClips = ir.videoClips,
                    probes = plan.clipProbes,
                    allowPureUiScript = true,
                )
            }
        } else {
            StudioUnifiedVideoHtml.PureTopOverlayAnalysis(eligible = false)
        }
        val isStaticTier1Html = ir.hasHtmlGraphics &&
            ir.assembledHtml != null &&
            ir.htmlIsStaticPromotable &&
            pureTopOverlayStatic.eligible
        val motionBlurEnabled = ir.motionBlur?.enabled == true
        val segPlan = if (ir.hasHtmlGraphics && ir.assembledHtml != null && !isStaticTier1Html && !motionBlurEnabled) {
            StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(ir, plan.clipProbes)
        } else {
            null
        }
        val hasMedia3OnlyClipFeatures = ir.videoClips.any { it.videoEffects.isNotEmpty() || it.isImage }
        // Pure-top-overlay hardware fast lane: keep real-footage <video> on Media3's zero-copy
        // hardware MediaCodec -> GL pipeline while WebView renders ONLY the transparent HTML overlay
        // (accelerated by Zero-IPC Hold-Horizon + 4px GL stamp verification). Anything that touches
        // <video> optically (backdrop-filter, mix-blend-mode, behind-video layers, video CSS/scripts,
        // WebGL transitions, loops, motion blur) routes straight to Unified Chromium + WebCodecs.
        val vdStripsAlpha = StudioWebViewRuntime.shouldUseSoftwareAlphaSurface(transparentBackground = true)
        val vdAlphaVerified = StudioWebViewRuntime.cachedVirtualDisplayPreservesAlpha == true
        val preferNativeVideoOverlay = StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
            isPureTopOverlay = pureTopOverlayLive.eligible,
            motionBlurEnabled = motionBlurEnabled,
            clips = ir.videoClips,
            probes = plan.clipProbes,
            outputFps = ir.fps,
            virtualDisplayStripsAlpha = vdStripsAlpha,
            has3dOrComplexOverlayCss = pureTopOverlayLive.has3dOrComplexOverlayCss,
            virtualDisplayAlphaVerified = vdAlphaVerified,
            preferStandardSdrHardwareVideo = true,
        )
        val useUnifiedChromiumVideo = !container.isAudioOnly &&
            !isPassthrough &&
            ir.hasHtmlGraphics &&
            ir.assembledHtml != null &&
            !isStaticTier1Html &&
            segPlan == null &&
            !preferNativeVideoOverlay &&
            ir.videoClips.any { !it.isImage } &&
            (!ir.usesOverrideClips || (!hasMedia3OnlyClipFeatures && globalPreEffects.isEmpty()))

        val spanPlan = if ((useUnifiedChromiumVideo || preferNativeVideoOverlay) && !motionBlurEnabled && segmentOffsetMs == 0L && segmentDurationMs == ir.durationMs) {
            StudioSpanCompiler.compileSpans(ir, plan.clipProbes)
        } else {
            null
        }
        val useSpanRawPassthrough = useUnifiedChromiumVideo && spanPlan != null && spanPlan.hasRawVideoSpans

        // Match main's behavior: never silently downsample 1x / slow-mo real-footage clips just
        // because HTML boilerplate declares data-fps="30". Only motion blur or speed-up clips
        // (matching main's EditedMediaItem.setFrameRate on hasSpeedUp) constrain output fps.
        val effectiveUnifiedFps = if (useUnifiedChromiumVideo && !motionBlurEnabled) {
            val maxSourceFps = sortedClipPairs
                .filter { (clip, probe) ->
                    !clip.isImage &&
                        probe != null &&
                        probe.valid &&
                        probe.hasVideo &&
                        probe.frameRate.isFinite() &&
                        probe.frameRate > 1f &&
                        !StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments) &&
                        clip.speedSegments.isEmpty()
                }
                .maxOfOrNull { (clip, probe) ->
                    val safeSpeed = if (clip.speed.isFinite() && clip.speed > 0.01f) clip.speed else 1f
                    if (safeSpeed < 0.99f) probe!!.frameRate * safeSpeed else probe!!.frameRate
                }
            if (maxSourceFps != null && maxSourceFps.isFinite() && maxSourceFps > 1f) {
                maxSourceFps.roundToInt().coerceIn(1, 120)
            } else {
                ir.fps
            }
        } else {
            ir.fps
        }

        // Native VFR PTS preservation matching main across all non-motion-blur real-footage
        // compositions (including data-fps="30" templates with 60fps video, intro/outro/inter-clip
        // gaps, image+video mixes, looped clips, slow-motion, overlapping PiP/split-screen tracks,
        // and segmented renders). Sped-up / variable-speed clip spans and non-video gaps are filled
        // cleanly at ir.fps while real-footage spans emit 1:1 native source PTS via zero-decode
        // StudioVfrClockAssetLoader.
        val canUseNativeVfrVideoTrack = useUnifiedChromiumVideo &&
            !motionBlurEnabled &&
            sortedClipPairs.any { (clip, probe) ->
                !clip.isImage &&
                    probe != null &&
                    probe.valid &&
                    probe.hasVideo &&
                    !StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments) &&
                    clip.speedSegments.isEmpty()
            }
        val nativeVfrFrameTimesUs = if (canUseNativeVfrVideoTrack) {
            StudioBinaryDemuxer.extractTimelineVideoPtsUs(
                context = context,
                baseDir = baseDir,
                sortedClipPairs = sortedClipPairs,
                totalDurationMs = ir.durationMs,
                fallbackFps = ir.fps,
                segmentOffsetMs = segmentOffsetMs,
                segmentDurationMs = segmentDurationMs,
            )
        } else {
            null
        }
        val useNativeVfrVideoTrack = nativeVfrFrameTimesUs != null && nativeVfrFrameTimesUs.size >= 2

        val videoLanes = if (useUnifiedChromiumVideo) emptyList() else assignVideoOverlayLanes(ir.videoClips, plan.clipProbes)
        val hasCustomCompositorClip = !useUnifiedChromiumVideo && ir.videoClips.any {
            !isFullFrameRect(it.rect) ||
                it.rectKeyframes.isNotEmpty() ||
                it.alpha < 0.999f ||
                abs(it.rotationDegrees) > 0.01f ||
                it.videoFadeInMs > 0L ||
                it.videoFadeOutMs > 0L
        }
        val useMultiTrackCompositor = !container.isAudioOnly &&
            !isPassthrough &&
            !useUnifiedChromiumVideo &&
            (videoLanes.size > 1 || hasCustomCompositorClip)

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
        } else if (useUnifiedChromiumVideo) {
            if (useSpanRawPassthrough) {
                // Level 1 Span-Aware Smart Rendering: feed Media3 hardware-decoded real video frames
                // (with blank clock padding for any gaps before/after clips) so clean footage spans
                // bypass WebView + WebCodecs completely at 120-180fps hardware speed!
                val blankPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val videoSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                var cursorMs = 0L
                for ((clip, probe) in sortedClipPairs) {
                    val clipStartMs = clip.timelineStartMs.coerceAtLeast(0L)
                    val gapMs = clipStartMs - cursorMs
                    if (gapMs > 1L) {
                        val gapItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(blankPng))
                            .setImageDurationMs(gapMs)
                            .build()
                        videoSeq.addItem(
                            EditedMediaItem.Builder(gapItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        cursorMs += gapMs
                    }
                    videoSeq.addItem(buildEditedVideoClip(clip = clip, probe = probe, forceRemoveAudio = true))
                    cursorMs = max(cursorMs, clipStartMs) + effectiveClipDurationMs(clip, probe)
                }
                val trailingMs = ir.durationMs - cursorMs
                if (trailingMs > 50L) {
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
            } else if (useNativeVfrVideoTrack && nativeVfrFrameTimesUs != null) {
                // Zero-decode VFR clock track: emits the exact pre-scanned source PTS array into
                // Media3 without opening a second hardware video decoder, guaranteeing 0us drift
                // between Media3 output timestamps and WebView/Tile Atlas frame sampling.
                val vfrClockDurationMs = segmentDurationMs.coerceAtLeast(100L)
                val vfrClockUri = StudioVfrClockAssetLoader.registerClock(
                    timestampsUs = nativeVfrFrameTimesUs,
                    durationUs = vfrClockDurationMs * 1000L,
                    colorArgb = ir.backgroundColorArgb,
                    frameRate = effectiveUnifiedFps.toFloat(),
                )
                val vfrClockItem = MediaItem.Builder()
                    .setUri(vfrClockUri)
                    .setImageDurationMs(vfrClockDurationMs)
                    .build()
                sequences.add(
                    EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                        .addItem(
                            EditedMediaItem.Builder(vfrClockItem)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        .build(),
                )
            } else {
                // Lightweight clock track drives exact output timestamps into WebViewOesCompositeEffect;
                // all <video> tracks are hardware-decoded via WebCodecs inside Chromium, and all <video>
                // audio tracks are decoupled cleanly into Media3's hardware AudioMixer.
                val blankPng = StudioTransformerRunner.ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val clockItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(blankPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                sequences.add(
                    EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                        .addItem(
                            EditedMediaItem.Builder(clockItem)
                                .setFrameRate(effectiveUnifiedFps)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        .build(),
                )
            }
            if (!stripAllAudio && sortedClipPairs.isNotEmpty()) {
                StudioAudioTrackSequencer.appendDecoupledClipAudioSequences(context, baseDir, sortedClipPairs, sequences)
            }
        } else if (useMultiTrackCompositor) {
            val baseLaneNeedsCanvas = videoLanes.firstOrNull().orEmpty().any { entry ->
                !isFullFrameRect(entry.clip.rect) ||
                    entry.clip.rectKeyframes.isNotEmpty() ||
                    entry.clip.alpha < 0.999f ||
                    abs(entry.clip.rotationDegrees) > 0.01f ||
                    entry.clip.videoFadeInMs > 0L ||
                    entry.clip.videoFadeOutMs > 0L
            }
            multiTrackBackmostIsOpaqueLane = !baseLaneNeedsCanvas
            val fullCanvasEffect = Effects(
                emptyList(),
                listOf(Presentation.createForWidthAndHeight(ir.width, ir.height, StudioMedia3Effects.resolvePresentationLayout(ir.fit))),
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
                    val (boxW, boxH) = computePipPresentationBoxPx(entry.clip, ir.width, ir.height)
                    val clipEffects = listOf<Effect>(
                        Presentation.createForWidthAndHeight(
                            boxW,
                            boxH,
                            StudioMedia3Effects.resolvePresentationLayout(entry.clip.fit),
                        ),
                    )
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
                    val clipFitEffects = if (!isPassthrough && clip.fit != ir.fit) {
                        listOf<Effect>(
                            Presentation.createForWidthAndHeight(
                                ir.width,
                                ir.height,
                                StudioMedia3Effects.resolvePresentationLayout(clip.fit),
                            ),
                        )
                    } else {
                        emptyList()
                    }
                    videoSeq.addItem(
                        buildEditedVideoClip(
                            clip = clip,
                            probe = probe,
                            forceRemoveAudio = decoupleAudio,
                            perClipVideoEffects = clipFitEffects,
                        ),
                    )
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

        if (!stripAllAudio) {
            StudioAudioTrackSequencer.appendAudioTrackSequences(
                context = context,
                ir = ir,
                baseDir = baseDir,
                sequences = sequences,
                clipProbes = plan.clipProbes,
            )
        }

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
                                val localMs = (ptsMs - active.startMs).coerceAtLeast(0L)
                                val clipDur = (active.endMs - active.startMs).coerceAtLeast(1L)
                                val state = StudioMedia3Effects.evaluatePipAt(active.clip, localMs, clipDur)
                                val (boxW, boxH) = computePipPresentationBoxPx(active.clip, ir.width, ir.height)
                                pipStateToMedia3OverlaySettings(state, boxW, boxH, ir.width, ir.height)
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

            if (useUnifiedChromiumVideo) {
                if (useSpanRawPassthrough && spanPlan != null) {
                    val fitLayout = if (spanPlan.fitMode == StudioSpanCompiler.VideoFitMode.COVER) {
                        Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                    } else {
                        Presentation.LAYOUT_SCALE_TO_FIT
                    }
                    globalVideoEffects.add(
                        Presentation.createForWidthAndHeight(
                            ir.width,
                            ir.height,
                            fitLayout,
                        ),
                    )
                }
                val preparedUnifiedHtml = StudioUnifiedVideoHtml.prepareUnifiedVideoHtml(
                    html = ir.assembledHtml!!,
                    clips = ir.videoClips,
                    probes = plan.clipProbes,
                )
                val demuxSession = StudioBinaryDemuxer.StudioDemuxSession(
                    context = context,
                    baseDir = baseDir,
                    clips = ir.videoClips,
                    probes = plan.clipProbes,
                )
                val estTotalFrames = if (useNativeVfrVideoTrack && nativeVfrFrameTimesUs != null) {
                    nativeVfrFrameTimesUs.size
                } else {
                    max(
                        1,
                        ((segmentDurationMs.coerceAtLeast(100L) * effectiveUnifiedFps.coerceIn(1, 120) + 500L) / 1000L).toInt(),
                    )
                }
                onWebViewEffectAttached?.invoke()
                globalVideoEffects.add(
                    StudioGpuEffects.WebViewOesCompositeEffect(
                        html = preparedUnifiedHtml,
                        baseDir = baseDir,
                        authoredWidth = ir.authoredWidth,
                        authoredHeight = ir.authoredHeight,
                        durationMs = segmentDurationMs,
                        timeOffsetMs = segmentOffsetMs,
                        staticSinglePaint = false,
                        staticFadeInMs = 0L,
                        staticFadeOutMs = 0L,
                        transparentBackground = false,
                        fps = effectiveUnifiedFps,
                        totalFrames = estTotalFrames,
                        bgColorArgb = ir.backgroundColorArgb,
                        outputWidth = ir.width,
                        outputHeight = ir.height,
                        demuxSession = demuxSession,
                        activeRangesMs = if (useSpanRawPassthrough && spanPlan != null) spanPlan.chromiumActiveRangesMs else emptyList(),
                        motionBlur = ir.motionBlur,
                        onFrameProgress = onWebViewFrameProgress,
                        nativeFrameTimesUs = if (useNativeVfrVideoTrack) nativeVfrFrameTimesUs else null,
                        diagnostics = captureDiagnostics,
                    ),
                )
                // Any global Media3 finishing effects (e.g. .cube LUT / grade) apply cleanly on top
                // of the finished unified Chromium output frame.
                if (globalPreEffects.isNotEmpty()) {
                    globalVideoEffects.addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalPreEffects,
                            baseDir = baseDir,
                            sourceFps = globalSourceFps,
                            totalDurationMs = segmentDurationMs,
                            canvasWidth = ir.width,
                            canvasHeight = ir.height,
                        ),
                    )
                }
            } else {
                val globalSizingTypes = SIZING_EFFECT_TYPES
                val lastSizing = globalPreEffects.lastOrNull { it.type in globalSizingTypes }
                val endsWithExactCanvasLanczos = lastSizing != null &&
                    lastSizing.type == "lanczos" &&
                    lastSizing.width == ir.width &&
                    lastSizing.height == ir.height &&
                    lastSizing.startMs == null &&
                    lastSizing.endMs == null
                val globalChangesSize = lastSizing != null
                val pureTopOverlayFitCover = (preferNativeVideoOverlay &&
                    pureTopOverlayLive.eligible &&
                    pureTopOverlayLive.fitMode == StudioSpanCompiler.VideoFitMode.COVER) ||
                    ((isStaticTier1Html || segPlan != null) &&
                        pureTopOverlayStatic.eligible &&
                        pureTopOverlayStatic.fitMode == StudioSpanCompiler.VideoFitMode.COVER)
                val globalFitLayout = if (pureTopOverlayFitCover) {
                    Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                } else {
                    StudioMedia3Effects.resolvePresentationLayout(ir.fit)
                }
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
                            globalFitLayout,
                        ),
                    )
                }
                if (globalPreEffects.isNotEmpty()) {
                    globalVideoEffects.addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalPreEffects,
                            baseDir = baseDir,
                            sourceFps = globalSourceFps,
                            totalDurationMs = segmentDurationMs,
                            canvasWidth = ir.width,
                            canvasHeight = ir.height,
                        ),
                    )
                }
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
                            globalFitLayout,
                        ),
                    )
                }

                if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
                    if (isStaticTier1Html) {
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
                        val promotedEffect = if (segPlan != null) {
                            val sliceSlots = arrayOfNulls<TimedBitmapSlice>(segPlan.segmentCount)
                            val emptySentinel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                            var accumulatedBytes = 0L
                            var usedEmptySentinel = false
                            val result = runCatching {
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
                                    val (slice, sliceBytes) = StudioVideoOverlayAccelerator.cropOverlayBitmapToSlice(
                                        src = bmp,
                                        startMs = segPlan.boundariesMs[idx],
                                        endMs = segPlan.boundariesMs[idx + 1],
                                        canvasW = ir.width,
                                        canvasH = ir.height,
                                        emptySentinel = emptySentinel,
                                    )
                                    if (slice.bitmap === emptySentinel) {
                                        usedEmptySentinel = true
                                    }
                                    accumulatedBytes += sliceBytes
                                    sliceSlots[idx] = slice
                                    if (accumulatedBytes > StudioVideoOverlayAccelerator.MAX_SEGMENTED_CACHE_BYTES) {
                                        throw IllegalStateException("Segmented cropped overlay exceeded byte budget")
                                    }
                                }
                                val slices = ArrayList<TimedBitmapSlice>(segPlan.segmentCount)
                                for (i in 0 until segPlan.segmentCount) {
                                    val slice = sliceSlots[i]
                                        ?: throw IllegalStateException("Missing segmented overlay slice #$i")
                                    slices.add(slice)
                                }
                                if (!usedEmptySentinel) {
                                    runCatching { if (!emptySentinel.isRecycled) emptySentinel.recycle() }
                                }
                                StudioVideoOverlayAccelerator.createSegmentedBitmapOverlayEffect(
                                    slices = slices,
                                    timeOffsetMs = segmentOffsetMs,
                                )
                            }.getOrNull()
                            if (result == null) {
                                val seen = HashSet<Bitmap>(sliceSlots.size + 1)
                                for (slice in sliceSlots) {
                                    val b = slice?.bitmap ?: continue
                                    if (seen.add(b)) {
                                        runCatching { if (!b.isRecycled) b.recycle() }
                                    }
                                }
                                if (seen.add(emptySentinel)) {
                                    runCatching { if (!emptySentinel.isRecycled) emptySentinel.recycle() }
                                }
                            }
                            result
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
                                    outputWidth = if (skipPresentationForLivePureHtml) ir.width else 0,
                                    outputHeight = if (skipPresentationForLivePureHtml) ir.height else 0,
                                    demuxSession = null,
                                    activeRangesMs = if (preferNativeVideoOverlay && spanPlan != null && spanPlan.hasRawVideoSpans) spanPlan.chromiumActiveRangesMs else emptyList(),
                                    motionBlur = ir.motionBlur,
                                    onFrameProgress = onWebViewFrameProgress,
                                    diagnostics = captureDiagnostics,
                                ),
                            )
                        }
                    }
                }
            }

            if (globalOverlays.isNotEmpty()) {
                globalVideoEffects.addAll(
                    StudioMedia3Effects.buildVideoEffects(
                        context = context,
                        specs = globalOverlays,
                        baseDir = baseDir,
                        sourceFps = globalSourceFps,
                        totalDurationMs = segmentDurationMs,
                        canvasWidth = ir.width,
                        canvasHeight = ir.height,
                    ),
                )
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
}
