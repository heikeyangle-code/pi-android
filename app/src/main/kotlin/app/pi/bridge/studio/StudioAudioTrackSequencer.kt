package app.pi.bridge.studio

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaAnalyzerEngine
import java.io.File
import kotlin.math.max
import kotlin.math.min
import androidx.media3.common.SpeedParameters
import kotlin.math.abs

internal data class LoopSliceSpec(
    val localOffsetMs: Long,
    val sliceDurationMs: Long,
    val clipEndMs: Long?,
)

/**
 * Multi-track Media3 audio sequence builder: decoupled clip audio, looping slice planner,
 * automatic speech ducking window resolution, and per-track Gain/Fade/Duck/DSP chaining.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioAudioTrackSequencer {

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
            val clipDur = StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe)
            StudioMedia3Effects.buildVolumeAutomationGainProcessor(clip.volumeAutomation)?.let {
                procs.add(it)
            }
            val gainProc = StudioAudioGainFadeProcessor(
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



    internal fun computeLoopSliceSpecs(
        totalDurationMs: Long,
        singleLoopDurationMs: Long,
        inMs: Long,
        explicitOutMs: Long?,
        maxLoops: Int = 64,
    ): List<LoopSliceSpec> {
        if (totalDurationMs <= 0L || singleLoopDurationMs < 200L) return emptyList()
        val loopCount = ((totalDurationMs + singleLoopDurationMs - 1L) / singleLoopDurationMs).toInt()
        if (loopCount !in 1..maxLoops) return emptyList()
        val safeIn = inMs.coerceAtLeast(0L)
        val hasExplicitOut = explicitOutMs != null && explicitOutMs > safeIn
        val out = ArrayList<LoopSliceSpec>(loopCount)
        var offset = 0L
        for (k in 0 until loopCount) {
            val remaining = (totalDurationMs - offset).coerceAtLeast(1L)
            val sliceDur = min(singleLoopDurationMs, remaining)
            val clipEndMs: Long? = when {
                sliceDur < singleLoopDurationMs -> safeIn + sliceDur
                hasExplicitOut -> explicitOutMs
                else -> null
            }
            out.add(LoopSliceSpec(localOffsetMs = offset, sliceDurationMs = sliceDur, clipEndMs = clipEndMs))
            offset += sliceDur
        }
        return out
    }

    internal fun mapClipIntervalsToTimelineWindows(
        intervals: List<AudioDspMath.TimeIntervalMs>,
        timelineStartMs: Long,
        maxTimelineDurMs: Long? = null,
        baseSpeed: Float = 1f,
        speedSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList(),
    ): List<LongRange> {
        if (intervals.isEmpty()) return emptyList()
        val clipStart = timelineStartMs.coerceAtLeast(0L)
        val clipEndLimit = maxTimelineDurMs?.takeIf { it > 0L }?.let { clipStart + it } ?: Long.MAX_VALUE
        val hasSpeedMap = abs(baseSpeed - 1f) > 0.01f || speedSegments.isNotEmpty()
        val out = ArrayList<LongRange>(intervals.size)
        for (iv in intervals) {
            val rawStart = iv.startMs.coerceAtLeast(0L)
            val rawEnd = iv.endMs
            if (rawEnd <= rawStart) continue
            val outStartOffset = if (hasSpeedMap) {
                StudioMedia3Effects.computeSpeedMappedDurationMs(rawStart, baseSpeed, speedSegments)
            } else {
                rawStart
            }
            val outEndOffset = if (hasSpeedMap) {
                StudioMedia3Effects.computeSpeedMappedDurationMs(rawEnd, baseSpeed, speedSegments)
            } else {
                rawEnd
            }
            val s = (clipStart + outStartOffset).coerceAtMost(clipEndLimit)
            val e = (clipStart + outEndOffset).coerceAtMost(clipEndLimit)
            if (e > s) out.add(LongRange(s, e))
        }
        return out
    }

    /**
     * Resolves timeline-global speech/foreground windows for `autoDuck = true` tracks that did not
     * pass explicit `duckWindows`, reusing [MediaAnalyzerEngine.analyzeAudio] (official Media3
     * `ExperimentalAnalyzerModeFactory` with fingerprint LRU caching).
     */
    private fun resolveAutoDuckWindows(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        clipProbes: List<StudioSmartPlanner.StreamProbe>,
    ): List<LongRange> {
        val speechWindows = ArrayList<LongRange>()
        val fallbackActiveWindows = ArrayList<LongRange>()

        for (other in ir.audioTracks) {
            if (other.autoDuck || other.volume <= 0.01f) continue
            val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, other.src) }.getOrNull() ?: continue
            val sourceStr = if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString()
            val startArg = if (other.inMs > 0L) other.inMs else -1L
            val endArg = if (other.outMs != null && other.outMs > other.inMs) other.outMs else -1L
            val report = runCatching {
                MediaAnalyzerEngine.analyzeAudio(
                    context = context,
                    source = sourceStr,
                    startMs = startArg,
                    endMs = endArg,
                    computeBeats = false,
                )
            }.getOrNull() ?: continue
            val remainingCompMs = (ir.durationMs - other.timelineStartMs).coerceAtLeast(100L)
            val maxDur = other.durationMs?.let { min(it, remainingCompMs) } ?: remainingCompMs
            val chosen = if (report.speechRanges.isNotEmpty()) report.speechRanges else report.activeRanges
            if (chosen.isNotEmpty()) {
                speechWindows.addAll(
                    mapClipIntervalsToTimelineWindows(chosen, other.timelineStartMs, maxDur),
                )
            }
        }

        var videoCursorMs = 0L
        val sortedClips = ir.videoClips
            .mapIndexed { idx, clip -> clip to clipProbes.getOrNull(idx) }
            .sortedBy { it.first.timelineStartMs }
        for ((clip, probe) in sortedClips) {
            val clipDur = StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe)
            val clipStartMs = if (clip.hasExplicitTimelineStart) clip.timelineStartMs else videoCursorMs
            videoCursorMs = max(videoCursorMs, clipStartMs + clipDur)
            if (clip.isImage || !clip.hasAudio || clip.volume <= 0.01f) continue
            if (probe != null && probe.valid && !probe.hasAudio) continue
            val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src) }.getOrNull() ?: continue
            val sourceStr = if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString()
            val hasExplicitTrim = clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration
            val effOutMs = if (hasExplicitTrim) {
                clip.outMs ?: clip.durationMs?.let {
                    clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(it, clip.speed, clip.speedSegments).coerceAtLeast(1L)
                }
            } else {
                null
            }
            val startArg = if (clip.inMs > 0L) clip.inMs else -1L
            val endArg = if (effOutMs != null && effOutMs > clip.inMs) effOutMs else -1L
            val report = runCatching {
                MediaAnalyzerEngine.analyzeAudio(
                    context = context,
                    source = sourceStr,
                    startMs = startArg,
                    endMs = endArg,
                    computeBeats = false,
                )
            }.getOrNull() ?: continue
            if (report.speechRanges.isNotEmpty()) {
                speechWindows.addAll(
                    mapClipIntervalsToTimelineWindows(
                        intervals = report.speechRanges,
                        timelineStartMs = clipStartMs,
                        maxTimelineDurMs = clipDur,
                        baseSpeed = clip.speed,
                        speedSegments = clip.speedSegments,
                    ),
                )
            } else if (report.activeRanges.isNotEmpty()) {
                val mapped = mapClipIntervalsToTimelineWindows(
                    intervals = report.activeRanges,
                    timelineStartMs = clipStartMs,
                    maxTimelineDurMs = clipDur,
                    baseSpeed = clip.speed,
                    speedSegments = clip.speedSegments,
                )
                if (!report.isLikelyMusic) {
                    speechWindows.addAll(mapped)
                } else {
                    fallbackActiveWindows.addAll(mapped)
                }
            }
        }

        return if (speechWindows.isNotEmpty()) speechWindows else fallbackActiveWindows
    }

    internal fun appendAudioTrackSequences(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        sequences: MutableList<EditedMediaItemSequence>,
        clipProbes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ) {
        if (ir.audioTracks.isEmpty()) return
        val hasPrimaryDurationReference = ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics
        val needsAutoDuckAnalysis = ir.audioTracks.any { it.autoDuck && it.duckWindowsMs.isEmpty() }
        val autoDuckWindows: List<LongRange> = if (needsAutoDuckAnalysis) {
            resolveAutoDuckWindows(context, ir, baseDir, clipProbes)
        } else {
            emptyList()
        }

        for (track in ir.audioTracks) {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src)
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            if (track.timelineStartMs > 0L) {
                seqBuilder.addGap(track.timelineStartMs * 1000L)
            }
            val remainingCompMs = (ir.durationMs - track.timelineStartMs).coerceAtLeast(100L)
            val maxAllowedDurMs = if (hasPrimaryDurationReference) {
                min(track.durationMs ?: remainingCompMs, remainingCompMs)
            } else {
                track.durationMs ?: remainingCompMs
            }
            val effectiveDuckWindows = when {
                !track.autoDuck -> emptyList()
                track.duckWindowsMs.isNotEmpty() -> track.duckWindowsMs
                else -> autoDuckWindows
            }
            val duckGain = Math.pow(10.0, track.duckDb.coerceIn(-36.0, 0.0) / 20.0).toFloat()

            fun buildTrackProcessors(
                itemLocalOffsetMs: Long,
                itemTimelineStartMs: Long,
                totalTrackDurMs: Long,
            ): List<AudioProcessor> {
                val trackProcs = ArrayList<AudioProcessor>()
                StudioMedia3Effects.buildVolumeAutomationGainProcessor(
                    points = track.volumeAutomation,
                    itemOffsetMs = itemLocalOffsetMs,
                )?.let { trackProcs.add(it) }
                if (effectiveDuckWindows.isNotEmpty()) {
                    StudioMedia3Effects.buildDuckingGainProcessor(
                        duckWindowsMs = effectiveDuckWindows,
                        duckGainLinear = duckGain,
                        itemTimelineStartMs = itemTimelineStartMs,
                    )?.let { trackProcs.add(it) }
                }
                val gainProc = StudioAudioGainFadeProcessor(
                    volume = track.volume,
                    fadeInMs = track.fadeInMs,
                    fadeOutMs = track.fadeOutMs,
                    durationMs = totalTrackDurMs,
                    timelineStartMs = track.timelineStartMs,
                    localStartOffsetMs = itemLocalOffsetMs,
                )
                if (!gainProc.isNoOp()) trackProcs.add(gainProc)
                if (track.audioEffects.isNotEmpty()) {
                    trackProcs.addAll(StudioMedia3Effects.buildAudioProcessors(track.audioEffects))
                }
                return trackProcs
            }

            // Unroll looped tracks into explicit sequence items so official Media3 GainProcessor
            // (volume automation + duckWindows) and edge fades stay sample-accurate across every
            // loop boundary (Media3 setIsLooping resets StreamMetadata.positionOffsetUs to 0).
            val unrolledSlices = if (track.loop && hasPrimaryDurationReference) {
                val singleLoopMs = if (track.outMs != null && track.outMs > track.inMs) {
                    track.outMs - track.inMs
                } else {
                    val probedDur = runCatching { StudioSmartPlanner.probeUri(context, uri).durationMs }.getOrDefault(0L)
                    (probedDur - track.inMs).coerceAtLeast(0L)
                }
                computeLoopSliceSpecs(
                    totalDurationMs = maxAllowedDurMs,
                    singleLoopDurationMs = singleLoopMs,
                    inMs = track.inMs,
                    explicitOutMs = track.outMs,
                )
            } else {
                emptyList()
            }

            val trackSpeedProvider = StudioMedia3Effects.buildSpeedProvider(track.speed, track.speedSegments)

            if (unrolledSlices.isNotEmpty()) {
                for (slice in unrolledSlices) {
                    val mediaBuilder = MediaItem.Builder().setUri(uri)
                    if (track.inMs > 0L || slice.clipEndMs != null) {
                        val clipCfg = MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(track.inMs.coerceAtLeast(0L))
                        if (slice.clipEndMs != null && slice.clipEndMs > track.inMs) {
                            clipCfg.setEndPositionMs(slice.clipEndMs)
                        }
                        mediaBuilder.setClippingConfiguration(clipCfg.build())
                    }
                    val trackProcs = buildTrackProcessors(
                        itemLocalOffsetMs = slice.localOffsetMs,
                        itemTimelineStartMs = track.timelineStartMs + slice.localOffsetMs,
                        totalTrackDurMs = maxAllowedDurMs,
                    )
                    val editedAudio = EditedMediaItem.Builder(mediaBuilder.build())
                        .setRemoveVideo(true)
                        .apply {
                            if (trackSpeedProvider != null) setSpeed(SpeedParameters(trackSpeedProvider, track.maintainPitch))
                            if (trackProcs.isNotEmpty()) {
                                setEffects(Effects(trackProcs, emptyList()))
                            }
                        }
                        .build()
                    seqBuilder.addItem(editedAudio)
                }
                sequences.add(seqBuilder.build())
                continue
            }

            val canLoop = track.loop && hasPrimaryDurationReference && track.timelineStartMs == 0L
            val effectiveOutMs: Long? = when {
                track.outMs != null && track.outMs > track.inMs -> {
                    val mappedLen = StudioMedia3Effects.computeSpeedMappedDurationMs(
                        rawDurationMs = (track.outMs - track.inMs).coerceAtLeast(1L),
                        baseSpeed = track.speed,
                        segments = track.speedSegments,
                    )
                    if (hasPrimaryDurationReference && mappedLen > remainingCompMs) {
                        track.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                            outputLocalMs = remainingCompMs,
                            baseSpeed = track.speed,
                            segments = track.speedSegments,
                        ).coerceAtLeast(1L)
                    } else {
                        track.outMs
                    }
                }
                !canLoop && (hasPrimaryDurationReference || track.durationMs != null) ->
                    track.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                        outputLocalMs = maxAllowedDurMs,
                        baseSpeed = track.speed,
                        segments = track.speedSegments,
                    ).coerceAtLeast(1L)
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
            val trackDur = effectiveOutMs?.let {
                StudioMedia3Effects.computeSpeedMappedDurationMs(
                    rawDurationMs = (it - track.inMs).coerceAtLeast(1L),
                    baseSpeed = track.speed,
                    segments = track.speedSegments,
                ).coerceAtLeast(100L)
            } ?: maxAllowedDurMs
            val trackProcs = buildTrackProcessors(
                itemLocalOffsetMs = 0L,
                itemTimelineStartMs = track.timelineStartMs,
                totalTrackDurMs = trackDur,
            )
            val editedAudio = EditedMediaItem.Builder(mediaBuilder.build())
                .setRemoveVideo(true)
                .apply {
                    if (trackSpeedProvider != null) setSpeed(SpeedParameters(trackSpeedProvider, track.maintainPitch))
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
}
