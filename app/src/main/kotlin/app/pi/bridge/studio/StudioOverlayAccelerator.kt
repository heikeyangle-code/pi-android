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
)

/**
 * Tier 1.5 segmented-static HTML promotion: discrete timed captions/cards with no scripts or
 * continuous animations are rasterized once per segment into Media3 BitmapOverlay slices, so
 * real-footage renders never run a live WebView per frame. Detection is deliberately strict;
 * anything uncertain falls back to the existing live WebView OES path.
 */
internal object StudioVideoOverlayAccelerator {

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

    private fun parseFlexibleTimeMs(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.dropLast(2).trim().toDoubleOrNull()?.toLong()
            s.endsWith("s") -> s.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1000.0).toLong() }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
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

    internal fun detectSegmentedStaticPlan(ir: StudioTimelineIr.TimelineIr): SegmentedStaticPlan? {
        val html = ir.assembledHtml ?: return null
        if (ir.videoClips.isEmpty() || !ir.hasHtmlGraphics || ir.htmlIsStaticPromotable) return null
        if (ir.durationMs <= 0L) return null
        val lower = html.lowercase(Locale.US)
        if (DYNAMIC_HTML_TOKENS.any { lower.contains(it) }) return null

        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
        // Conservative: any styling that could target <video> elements means the rasterized
        // overlay could diverge from the live WebView compositing path.
        if (doc.select("video[style], video[class]").isNotEmpty()) return null
        if (StudioVideoDomBridge.hasVideoDomVisualStyling(html, doc)) return null
        val styleText = doc.select("style").joinToString("\n") { it.data() }.lowercase(Locale.US)
        if (styleText.contains("video")) return null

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
