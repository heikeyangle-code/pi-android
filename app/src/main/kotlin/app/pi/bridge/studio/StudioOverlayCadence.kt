package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import org.jsoup.Jsoup
import java.io.File
import java.util.Arrays
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Adaptive inter-frame cadence predictor for hardware transparent `<video>` overlays.
 *
 * Learns the actual observed PTS delta (`dtMs`) instead of blindly assuming integer `ir.fps`,
 * stays idle during static `'3'` overlay segments, skips prefetch on VFR jitter or short
 * renders, and trips a cooldown / permanent circuit breaker on repeated prediction misses.
 */
internal class ObservedCadencePredictor {
    private var lastGlobalMs = Double.NaN
    private var emaDtMs = 0.0
    private var stableSamples = 0
    private var activeSamples = 0
    private var emaRenderMs = 0.0
    private var cooldownFrames = 0
    private var totalHits = 0
    private var totalMisses = 0
    var permanentlyDisabled = false
        private set

    fun recordFrame(globalMsExact: Double, renderDurationMs: Double, unchanged: Boolean) {
        if (lastGlobalMs.isNaN()) {
            lastGlobalMs = globalMsExact
            if (!unchanged && renderDurationMs > 0.0) {
                emaRenderMs = renderDurationMs
                activeSamples = 1
            }
            return
        }
        val dt = globalMsExact - lastGlobalMs
        lastGlobalMs = globalMsExact
        if (dt !in 6.0..100.0) {
            stableSamples = 0
            activeSamples = 0
            return
        }
        if (emaDtMs <= 0.0) {
            emaDtMs = dt
            stableSamples = 1
        } else if (abs(dt - emaDtMs) <= min(1.2, emaDtMs * 0.06)) {
            emaDtMs = 0.25 * dt + 0.75 * emaDtMs
            stableSamples++
        } else {
            emaDtMs = dt
            stableSamples = 1
        }
        if (unchanged) {
            // Static overlay interval: never prefetch, keep 100% of <1ms JS '3' skips intact.
            activeSamples = 0
        } else {
            activeSamples++
            if (renderDurationMs > 0.0) {
                emaRenderMs = if (emaRenderMs <= 0.0) {
                    renderDurationMs
                } else {
                    0.35 * renderDurationMs + 0.65 * emaRenderMs
                }
            }
        }
        if (cooldownFrames > 0) {
            cooldownFrames--
        }
    }

    fun predictNextTargetMs(currentGlobalMs: Double): Double? {
        if (
            permanentlyDisabled ||
            cooldownFrames > 0 ||
            stableSamples < 3 ||
            activeSamples < 3 ||
            emaDtMs <= 0.0 ||
            emaRenderMs < 4.5
        ) {
            return null
        }
        return currentGlobalMs + emaDtMs
    }

    fun matchesPrediction(actualGlobalMs: Double, predictedMs: Double): Boolean {
        val refDt = if (emaDtMs > 0.0) emaDtMs else 33.333
        val tol = min(2.5, refDt * 0.35)
        return abs(actualGlobalMs - predictedMs) <= tol
    }

    fun onPrefetchHit() {
        totalHits++
    }

    fun onPrefetchMiss() {
        totalMisses++
        stableSamples = 0
        activeSamples = 0
        cooldownFrames = 8
        val total = totalHits + totalMisses
        if (totalMisses >= 3 && total >= 4 && totalHits.toDouble() / total.toDouble() < 0.80) {
            permanentlyDisabled = true
        }
    }
}

/**
 * Sorted, deduplicated presentation-timestamp schedule (in global composition milliseconds)
 * extracted via header-only `MediaExtractor` scanning so transparent `<video>` overlays can
 * prefetch the exact next VFR / 29.97 / 59.94 / multi-clip frame timestamp with zero guessing.
 */
class VideoPtsSchedule(
    val timesMs: DoubleArray,
) {
    fun nextAfter(currentGlobalMs: Double, matchToleranceMs: Double = 3.0): Double? {
        if (timesMs.size < 2) return null
        val rawIdx = Arrays.binarySearch(timesMs, currentGlobalMs)
        val idx = if (rawIdx >= 0) {
            rawIdx
        } else {
            val ins = -rawIdx - 1
            val left = (ins - 1).coerceIn(0, timesMs.lastIndex)
            val right = ins.coerceIn(0, timesMs.lastIndex)
            if (abs(timesMs[left] - currentGlobalMs) <= abs(timesMs[right] - currentGlobalMs)) {
                left
            } else {
                right
            }
        }
        if (abs(timesMs[idx] - currentGlobalMs) > matchToleranceMs) return null
        val nextIdx = idx + 1
        return if (nextIdx < timesMs.size) timesMs[nextIdx] else null
    }

    fun matchesExact(actualGlobalMs: Double, predictedMs: Double): Boolean =
        abs(actualGlobalMs - predictedMs) <= 0.85
}

internal data class SegmentedStaticPlan(
    val boundariesMs: LongArray,
    val sampleTimesMs: LongArray,
) {
    val segmentCount: Int get() = sampleTimesMs.size
}

internal data class TimedBitmapSlice(
    val startMs: Long,
    val endMs: Long,
    val bitmap: Bitmap,
)

/**
 * Real-footage + HTML overlay acceleration helpers:
 * 1. Exact header-only `MediaExtractor` PTS schedule for VFR/NTSC/multi-clip async prefetch.
 * 2. Tier 1.5 segmented-static HTML promotion (pre-rasterized `BitmapOverlay` slices, zero live WebView).
 */
internal object StudioVideoOverlayAccelerator {

    private const val MAX_EXTRACTOR_SAMPLES_PER_CLIP = 36_000
    private const val DEFAULT_MAX_SEGMENTED_BYTES = 96L * 1024L * 1024L

    private val DYNAMIC_HTML_TOKENS = listOf(
        "<script",
        "@keyframes",
        "animation:",
        "animation-name:",
        "transition:",
        "transition-property:",
        "<canvas",
        "<animate",
        "<animatetransform",
        "<animatemotion",
        "requestanimationframe",
        "gsap",
        "lottie",
        "anime(",
        "anime.",
        "three.",
        "webgl",
        "hf-seek",
        "__piseek",
        "__hfseek",
        "__hyperframesseek",
        "seekto(",
        "registerframesource",
        "getanimations",
    )

    private fun mapSourceMsToOutputMs(
        sourceMs: Double,
        baseSpeed: Float,
        segments: List<StudioMedia3Effects.SpeedSegmentSpec>,
    ): Double {
        if (sourceMs <= 0.0) return 0.0
        val sorted = segments.sortedBy { it.startMs }
        val defSpeed = baseSpeed.coerceIn(0.25f, 8f).toDouble()
        var cursor = 0.0
        var outMs = 0.0
        for (seg in sorted) {
            val sStart = seg.startMs.toDouble().coerceAtLeast(cursor)
            if (sStart >= sourceMs) break
            if (sStart > cursor) {
                outMs += (sStart - cursor) / defSpeed
                cursor = sStart
            }
            val sEnd = (seg.endMs?.toDouble() ?: sourceMs).coerceAtMost(sourceMs)
            if (sEnd > cursor) {
                val spd = seg.speed.coerceIn(0.25f, 8f).toDouble()
                outMs += (sEnd - cursor) / spd
                cursor = sEnd
            }
            if (cursor >= sourceMs) break
        }
        if (cursor < sourceMs) {
            outMs += (sourceMs - cursor) / defSpeed
        }
        return outMs
    }

    internal fun mapRawPtsToTimelineMs(
        rawSourcePtsUs: LongArray,
        inMs: Long,
        outMs: Long?,
        explicitDurationMs: Long?,
        baseSpeed: Float,
        speedSegments: List<StudioMedia3Effects.SpeedSegmentSpec>,
        timelineCursorMs: Double,
    ): DoubleArray {
        if (rawSourcePtsUs.isEmpty()) return DoubleArray(0)
        val sortedUs = rawSourcePtsUs.copyOf()
        Arrays.sort(sortedUs)

        val inUs = inMs.coerceAtLeast(0L) * 1000L
        val effectiveOutMs = outMs ?: explicitDurationMs?.let {
            inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(it, baseSpeed, speedSegments).coerceAtLeast(1L)
        }
        val outUs = effectiveOutMs?.let { it * 1000L } ?: Long.MAX_VALUE
        val originUs = if (inUs > 0L) inUs else sortedUs[0].coerceAtLeast(0L)
        val clampedBaseSpeed = baseSpeed.coerceIn(0.25f, 8f).toDouble()

        val mapped = ArrayList<Double>(sortedUs.size)
        for (ptsUs in sortedUs) {
            if (ptsUs < inUs) continue
            if (ptsUs > outUs) break
            val localSourceMs = (ptsUs - originUs).coerceAtLeast(0L).toDouble() / 1000.0
            val localOutMs = if (speedSegments.isEmpty()) {
                localSourceMs / clampedBaseSpeed
            } else {
                mapSourceMsToOutputMs(localSourceMs, baseSpeed, speedSegments)
            }
            if (explicitDurationMs != null && localOutMs > explicitDurationMs.toDouble() + 1.0) break
            mapped.add(timelineCursorMs + localOutMs)
        }
        val out = DoubleArray(mapped.size)
        for (i in mapped.indices) out[i] = mapped[i]
        return out
    }

    internal fun buildSortedDeduplicatedSchedule(
        rawGlobalMs: List<Double>,
        minStepMs: Double = 0.15,
    ): VideoPtsSchedule? {
        if (rawGlobalMs.size < 2) return null
        val sorted = rawGlobalMs.toDoubleArray()
        Arrays.sort(sorted)
        val dedup = DoubleArray(sorted.size)
        var count = 0
        for (t in sorted) {
            if (!t.isFinite()) continue
            if (count == 0 || (t - dedup[count - 1]) >= minStepMs) {
                dedup[count++] = t
            }
        }
        if (count < 2) return null
        return VideoPtsSchedule(if (count == dedup.size) dedup else dedup.copyOf(count))
    }

    private fun appendCfrRange(out: MutableList<Double>, startMs: Double, durationMs: Double, stepMs: Double) {
        if (durationMs <= 0.0 || stepMs <= 0.0) return
        val endMs = startMs + durationMs
        var t = startMs
        while (t < endMs - 0.5) {
            out.add(t)
            t += stepMs
        }
    }

    private fun extractRawVideoPtsUs(
        context: Context,
        uri: android.net.Uri,
        maxStopUs: Long?,
    ): LongArray? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    break
                }
            }
            if (videoTrack < 0) return null
            extractor.selectTrack(videoTrack)
            val samples = ArrayList<Long>(512)
            while (samples.size < MAX_EXTRACTOR_SAMPLES_PER_CLIP) {
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) break
                samples.add(ptsUs)
                if (maxStopUs != null && ptsUs > maxStopUs && samples.size >= 8) {
                    // Allow a small reorder margin for trailing B-frames, then stop early.
                    if (ptsUs > maxStopUs + 500_000L) break
                }
                if (!extractor.advance()) break
            }
            if (samples.size >= MAX_EXTRACTOR_SAMPLES_PER_CLIP) return null
            LongArray(samples.size) { samples[it] }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun buildVideoPtsSchedule(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        useMultiTrackCompositor: Boolean = false,
    ): VideoPtsSchedule? {
        if (ir.videoClips.isEmpty() || useMultiTrackCompositor) return null
        val hasCadenceMutation = ir.videoEffects.any { it.type == "frame_drop" } ||
            ir.videoClips.any { c -> c.flattenSlowMotion || c.videoEffects.any { it.type == "frame_drop" } }
        if (hasCadenceMutation) return null

        val safeFps = ir.fps.coerceIn(1, 120)
        val stepMs = 1000.0 / safeFps.toDouble()
        val sortedClips = ir.videoClips.sortedBy { it.timelineStartMs }
        val allGlobalMs = ArrayList<Double>(512)
        val offsetMs = segmentOffsetMs.toDouble()
        var cursorMs = 0L

        for (clip in sortedClips) {
            val gapMs = clip.timelineStartMs - cursorMs
            if (gapMs > 16L) {
                appendCfrRange(allGlobalMs, offsetMs + cursorMs.toDouble(), gapMs.toDouble(), stepMs)
                cursorMs += gapMs
            }
            val clipStartMs = cursorMs.toDouble()
            val explicitDur = if (clip.hasExplicitDuration) clip.durationMs else null
            val clipDurMs = (clip.durationMs ?: max(0L, clip.outMs?.minus(clip.inMs) ?: 3000L)).coerceAtLeast(1L)
            if (clip.isImage || StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments)) {
                appendCfrRange(allGlobalMs, offsetMs + clipStartMs, clipDurMs.toDouble(), stepMs)
                cursorMs += clipDurMs
            } else {
                val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src) }.getOrNull()
                    ?: return null
                val effOutMs = clip.outMs ?: explicitDur?.let {
                    clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(it, clip.speed, clip.speedSegments).coerceAtLeast(1L)
                }
                val rawPtsUs = extractRawVideoPtsUs(context, uri, effOutMs?.let { it * 1000L }) ?: return null
                val mapped = mapRawPtsToTimelineMs(
                    rawSourcePtsUs = rawPtsUs,
                    inMs = clip.inMs,
                    outMs = clip.outMs,
                    explicitDurationMs = explicitDur,
                    baseSpeed = clip.speed,
                    speedSegments = clip.speedSegments,
                    timelineCursorMs = offsetMs + clipStartMs,
                )
                if (mapped.isEmpty()) return null
                for (t in mapped) allGlobalMs.add(t)
                val clipStepMs = if (mapped.size >= 2) {
                    ((mapped.last() - mapped.first()) / (mapped.size - 1).toDouble()).coerceIn(4.0, 100.0)
                } else {
                    stepMs
                }
                val explicitSpanMs = when {
                    explicitDur != null && explicitDur > 0L -> explicitDur
                    clip.outMs != null && clip.outMs > clip.inMs -> StudioMedia3Effects.computeSpeedMappedDurationMs(
                        rawDurationMs = clip.outMs - clip.inMs,
                        baseSpeed = clip.speed,
                        segments = clip.speedSegments,
                    )
                    else -> null
                }
                val nextCursorMs = if (explicitSpanMs != null) {
                    cursorMs + explicitSpanMs
                } else {
                    (mapped.last() - offsetMs + clipStepMs).toLong()
                }
                cursorMs = max(cursorMs + 1L, nextCursorMs)
            }
        }
        val trailingMs = segmentDurationMs - cursorMs
        if (trailingMs > 50L) {
            appendCfrRange(allGlobalMs, offsetMs + cursorMs.toDouble(), trailingMs.toDouble(), stepMs)
        }
        return buildSortedDeduplicatedSchedule(allGlobalMs)
    }

    internal fun isWithinSegmentedBitmapBudget(
        segmentCount: Int,
        width: Int,
        height: Int,
        maxBytes: Long = DEFAULT_MAX_SEGMENTED_BYTES,
    ): Boolean {
        if (segmentCount !in 2..20 || width <= 0 || height <= 0) return false
        val totalBytes = segmentCount.toLong() * width.toLong() * height.toLong() * 4L
        return totalBytes in 1L..maxBytes
    }

    private fun parseFlexibleTimeMs(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.dropLast(2).trim().toDoubleOrNull()?.toLong()
            s.endsWith("s") -> s.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1000.0).toLong() }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
    }

    internal fun detectSegmentedStaticPlan(ir: StudioTimelineIr.TimelineIr): SegmentedStaticPlan? {
        val html = ir.assembledHtml ?: return null
        if (ir.videoClips.isEmpty() || !ir.hasHtmlGraphics || ir.htmlIsStaticPromotable) return null
        if (ir.durationMs <= 0L) return null
        val lower = html.lowercase(Locale.US)
        if (DYNAMIC_HTML_TOKENS.any { lower.contains(it) }) return null

        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
        if (StudioVideoDomBridge.hasVideoDomVisualStyling(html, doc)) return null
        val timedEls = doc.select("[data-start],[data-duration],[data-end]")
        if (timedEls.isEmpty()) return null

        val cuts = sortedSetOf<Long>()
        cuts.add(0L)
        cuts.add(ir.durationMs)
        var foundTimed = false

        for (el in timedEls) {
            if (el.hasAttr("data-composition-id")) continue
            val tag = el.tagName().lowercase(Locale.US)
            if (tag == "video" || tag == "audio") continue
            val startRaw = el.attr("data-start").trim()
            val durRaw = el.attr("data-duration").trim()
            val endRaw = el.attr("data-end").trim()
            if (startRaw.isEmpty() && durRaw.isEmpty() && endRaw.isEmpty()) continue
            val startMs = parseFlexibleTimeMs(startRaw) ?: 0L
            val endMs = when {
                endRaw.isNotEmpty() -> parseFlexibleTimeMs(endRaw) ?: ir.durationMs
                durRaw.isNotEmpty() -> startMs + (parseFlexibleTimeMs(durRaw) ?: 0L)
                else -> ir.durationMs
            }
            val s = startMs.coerceIn(0L, ir.durationMs)
            val e = endMs.coerceIn(s, ir.durationMs)
            if (s > 0L) cuts.add(s)
            if (e < ir.durationMs) cuts.add(e)
            foundTimed = true
        }

        if (!foundTimed || cuts.size < 3) return null
        val boundaries = cuts.toLongArray()
        val segCount = boundaries.size - 1
        if (!isWithinSegmentedBitmapBudget(segCount, ir.width, ir.height)) return null

        val samples = LongArray(segCount) { i ->
            val segStart = boundaries[i]
            val segEnd = boundaries[i + 1]
            min(segStart + 25L, segStart + (segEnd - segStart) / 2L)
        }
        return SegmentedStaticPlan(boundariesMs = boundaries, sampleTimesMs = samples)
    }

    internal fun selectSliceForTimeMs(
        slices: List<TimedBitmapSlice>,
        globalMs: Long,
    ): TimedBitmapSlice {
        var lo = 0
        var hi = slices.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = slices[mid]
            when {
                globalMs < s.startMs -> hi = mid - 1
                globalMs >= s.endMs -> lo = mid + 1
                else -> return s
            }
        }
        return slices[lo.coerceIn(0, slices.lastIndex)]
    }

    @OptIn(UnstableApi::class)
    internal fun createSegmentedBitmapOverlayEffect(
        slices: List<TimedBitmapSlice>,
        timeOffsetMs: Long = 0L,
    ): OverlayEffect {
        require(slices.isNotEmpty()) { "slices must not be empty" }
        val identity = StaticOverlaySettings.Builder().build()
        val overlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap {
                val globalMs = timeOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                return selectSliceForTimeMs(slices, globalMs).bitmap
            }

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = identity

            override fun release() {
                super.release()
                for (slice in slices) {
                    runCatching { if (!slice.bitmap.isRecycled) slice.bitmap.recycle() }
                }
            }
        }
        return OverlayEffect(listOf(overlay))
    }
}
