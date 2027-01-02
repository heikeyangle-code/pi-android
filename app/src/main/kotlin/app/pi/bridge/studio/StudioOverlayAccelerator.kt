package app.pi.bridge.studio

import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import org.jsoup.Jsoup
import java.util.Locale
import kotlin.math.min

internal data class SegmentedStaticPlan(
    val boundariesMs: LongArray,
    val sampleTimesMs: LongArray,
) {
    val segmentCount: Int get() = boundariesMs.size - 1
}

internal data class TimedBitmapSlice(
    val startMs: Long,
    val endMs: Long,
    val bitmap: Bitmap,
    val overlaySettings: StaticOverlaySettings? = null,
)

internal data class OverlayCropBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val isEmpty: Boolean,
)

/**
 * Tier 1.5 segmented-static HTML promotion: discrete timed captions/cards with no scripts or
 * continuous animations are rasterized once per segment, cropped tightly to their non-transparent
 * bounding box (or a shared 1x1 empty sentinel with alphaScale=0), and composited via Media3
 * BitmapOverlay + pixel-exact StaticOverlaySettings so real-footage renders run at ~160-220fps
 * without waking a live WebView per frame.
 */
internal object StudioVideoOverlayAccelerator {

    private const val DEFAULT_MAX_SEGMENTED_BYTES = 96L * 1024L * 1024L
    internal const val MAX_SEGMENTED_CACHE_BYTES = DEFAULT_MAX_SEGMENTED_BYTES
    private const val MAX_CROPPED_SEGMENTS = 160
    private const val MAX_SINGLE_CAPTURE_BYTES = 36L * 1024L * 1024L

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

    private fun parseFlexibleTimeMs(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty() || s.startsWith("+") || s.startsWith("-")) return null
        val seconds = when {
            s.endsWith("ms") -> s.dropLast(2).trim().toDoubleOrNull()?.div(1000.0)
            s.endsWith("s") -> s.dropLast(1).trim().toDoubleOrNull()
            else -> s.toDoubleOrNull()
        } ?: return null
        if (!seconds.isFinite() || seconds < 0.0) return null
        return (seconds * 1000.0).toLong()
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

    internal fun isWithinCroppedSegmentedPlanLimits(
        segmentCount: Int,
        width: Int,
        height: Int,
        maxBytes: Long = DEFAULT_MAX_SEGMENTED_BYTES,
    ): Boolean {
        if (segmentCount !in 2..MAX_CROPPED_SEGMENTS || width <= 0 || height <= 0 || maxBytes <= 0L) return false
        val singleFrameBytes = width.toLong() * height.toLong() * 4L
        return singleFrameBytes in 1L..min(MAX_SINGLE_CAPTURE_BYTES, maxBytes / 2L)
    }

    /**
     * Pure-JVM tight non-transparent bounding-box detector for ARGB_8888 pixel buffers.
     * Expands by [padPx] for anti-aliasing safety and aligns bounds to even pixels.
     */
    internal fun findAlphaCropBounds(
        pixels: IntArray,
        width: Int,
        height: Int,
        padPx: Int = 4,
        alphaThreshold: Int = 2,
    ): OverlayCropBounds {
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return OverlayCropBounds(0, 0, 1, 1, isEmpty = true)
        }
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        var idx = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val a = pixels[idx++] ushr 24
                if (a > alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return OverlayCropBounds(0, 0, 1, 1, isEmpty = true)
        }
        val pad = padPx.coerceAtLeast(0)
        val rawLeft = (minX - pad).coerceIn(0, width - 1)
        val rawTop = (minY - pad).coerceIn(0, height - 1)
        val rawRight = (maxX + 1 + pad).coerceIn(rawLeft + 1, width)
        val rawBottom = (maxY + 1 + pad).coerceIn(rawTop + 1, height)
        val left = rawLeft and 1.inv()
        val top = rawTop and 1.inv()
        val right = ((rawRight + 1) and 1.inv()).coerceIn((left + 2).coerceAtMost(width), width)
        val bottom = ((rawBottom + 1) and 1.inv()).coerceIn((top + 2).coerceAtMost(height), height)
        return OverlayCropBounds(
            x = left,
            y = top,
            width = (right - left).coerceAtLeast(1),
            height = (bottom - top).coerceAtLeast(1),
            isEmpty = false,
        )
    }

    /**
     * Maps a cropped slice's pixel bounds `(x, y, width, height)` in top-left Android coordinates
     * to Media3 `StaticOverlaySettings.backgroundFrameAnchor` OpenGL NDC `[-1, 1]`.
     * Because Media3's `OverlayMatrixProvider` automatically scales by `(overlayW/bgW, overlayH/bgH)`,
     * `scale = (1f, 1f)` + `overlayFrameAnchor = (0f, 0f)` places the cropped bitmap at exact pixels.
     */
    internal fun computeCroppedSliceNdcAnchor(
        bounds: OverlayCropBounds,
        canvasW: Int,
        canvasH: Int,
    ): Pair<Float, Float> {
        val safeW = canvasW.coerceAtLeast(1).toFloat()
        val safeH = canvasH.coerceAtLeast(1).toFloat()
        val cx = bounds.x.toFloat() + bounds.width.toFloat() * 0.5f
        val cy = bounds.y.toFloat() + bounds.height.toFloat() * 0.5f
        val ndcX = ((cx / safeW) * 2f - 1f).coerceIn(-1f, 1f)
        val ndcY = (1f - (cy / safeH) * 2f).coerceIn(-1f, 1f)
        return ndcX to ndcY
    }

    @OptIn(UnstableApi::class)
    internal fun cropOverlayBitmapToSlice(
        src: Bitmap,
        startMs: Long,
        endMs: Long,
        canvasW: Int,
        canvasH: Int,
        emptySentinel: Bitmap,
    ): Pair<TimedBitmapSlice, Long> {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) {
            runCatching { if (src !== emptySentinel && !src.isRecycled) src.recycle() }
            val hidden = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
            return TimedBitmapSlice(startMs, endMs, emptySentinel, hidden) to 0L
        }
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val bounds = findAlphaCropBounds(pixels, w, h)
        if (bounds.isEmpty) {
            runCatching { if (src !== emptySentinel && !src.isRecycled) src.recycle() }
            val hidden = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
            return TimedBitmapSlice(startMs, endMs, emptySentinel, hidden) to 0L
        }
        if (bounds.x == 0 && bounds.y == 0 && bounds.width == w && bounds.height == h) {
            val bytes = w.toLong() * h.toLong() * 4L
            return TimedBitmapSlice(startMs, endMs, src, StaticOverlaySettings.Builder().build()) to bytes
        }
        val cropped = Bitmap.createBitmap(src, bounds.x, bounds.y, bounds.width, bounds.height)
        if (cropped !== src) {
            runCatching { if (!src.isRecycled) src.recycle() }
        }
        val (ndcX, ndcY) = computeCroppedSliceNdcAnchor(bounds, w, h)
        val settings = StaticOverlaySettings.Builder()
            .setScale(1f, 1f)
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(ndcX, ndcY)
            .setAlphaScale(1f)
            .build()
        val bytes = bounds.width.toLong() * bounds.height.toLong() * 4L
        return TimedBitmapSlice(startMs, endMs, cropped, settings) to bytes
    }

    internal fun detectSegmentedStaticPlan(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StudioSmartPlanner.StreamProbe?> = emptyList(),
    ): SegmentedStaticPlan? {
        val html = ir.assembledHtml ?: return null
        if (ir.videoClips.isEmpty() || !ir.hasHtmlGraphics || ir.htmlIsStaticPromotable) return null
        if (ir.durationMs <= 0L) return null
        val lower = html.lowercase(Locale.US)
        if (DYNAMIC_HTML_TOKENS.any { lower.contains(it) }) return null

        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
        // Strict: only promote when HTML is strictly a top-only caption/card overlay over unstyled
        // full-frame sequential video(s) (no HTML behind video, no backdrop-filter, no mix-blend-mode).
        if (!StudioUnifiedVideoHtml.analyzePureTopOverlay(html, ir.videoClips, doc, probes, allowPureUiScript = false).eligible) {
            return null
        }

        val timedEls = doc.select("[data-start],[data-duration],[data-end]")
        if (timedEls.isEmpty()) return null
        val rootComp = doc.selectFirst("[data-composition-id]")
        // Fail closed on nested timed sub-compositions whose child data-start values are local offsets.
        for (comp in doc.select("[data-composition-id]")) {
            if (comp !== rootComp && (comp.hasAttr("data-start") || comp.hasAttr("data-duration") || comp.hasAttr("data-end"))) {
                return null
            }
        }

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
            val startMs = if (startRaw.isEmpty()) {
                0L
            } else {
                parseFlexibleTimeMs(startRaw) ?: return null
            }
            val endMs = when {
                endRaw.isNotEmpty() -> parseFlexibleTimeMs(endRaw) ?: return null
                durRaw.isNotEmpty() -> startMs + (parseFlexibleTimeMs(durRaw) ?: return null)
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
        if (!isWithinCroppedSegmentedPlanLimits(segCount, ir.width, ir.height)) return null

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

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                val globalMs = timeOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                return selectSliceForTimeMs(slices, globalMs).overlaySettings ?: identity
            }

            override fun release() {
                super.release()
                val seen = HashSet<Bitmap>(slices.size)
                for (slice in slices) {
                    if (seen.add(slice.bitmap)) {
                        runCatching { if (!slice.bitmap.isRecycled) slice.bitmap.recycle() }
                    }
                }
            }
        }
        return OverlayEffect(listOf(overlay))
    }
}
