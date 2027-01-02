package app.pi.bridge.studio

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Pure-JVM Span-Aware Smart Rendering compiler for mixed real-footage + localized-HTML timelines.
 *
 * Given a `useUnifiedChromiumVideo` composition (e.g. a 60s phone video with a 4s animated intro
 * and a 5s frosted-glass outro), strictly proves which intervals `[startMs, endMs)` have ZERO
 * active non-`<video>` visual elements and ZERO CSS visual mutations on `<video>`. Those intervals
 * are classified as [SpanBackend.MEDIA3_RAW_VIDEO] so Media3 streams decoded hardware frames straight
 * through a 0.03ms GPU passthrough without waking WebView or WebCodecs.
 *
 * Safety-first invariant: whenever ANY doubt exists (scripts, `<canvas>`, unbounded persistent HUD,
 * CSS transform/filter/clip-path/border-radius on `<video>`, unsupported `object-fit`, multi-clip
 * overlap, or total savings < 3s / < 25%), returns a single [SpanBackend.UNIFIED_CHROMIUM] span.
 */
internal object StudioSpanCompiler {

    internal enum class SpanBackend(val id: String) {
        MEDIA3_RAW_VIDEO("media3_raw_video"),
        UNIFIED_CHROMIUM("unified_chromium"),
    }

    internal enum class VideoFitMode {
        CONTAIN,
        COVER,
    }

    internal data class RenderSpan(
        val startMs: Long,
        val endMs: Long,
        val backend: SpanBackend,
        val videoClipIndex: Int = -1,
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    internal data class SpanPlan(
        val spans: List<RenderSpan>,
        val chromiumActiveRangesMs: List<LongRange>,
        val fitMode: VideoFitMode = VideoFitMode.CONTAIN,
    ) {
        val hasRawVideoSpans: Boolean
            get() = spans.size > 1 && spans.any { it.backend == SpanBackend.MEDIA3_RAW_VIDEO }
    }

    private const val MIN_RAW_SPAN_MS = 3_000L
    private const val MIN_TOTAL_RAW_FRACTION = 0.25

    private val NON_VISUAL_TAGS = setOf("style", "script", "meta", "link", "audio", "source", "track", "title", "head")

    private val VIDEO_DISALLOWED_STYLE_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|backface-visibility|mix-blend-mode|backdrop-filter|-webkit-backdrop-filter|mask-image|-webkit-mask-image|box-shadow|object-position|margin|padding|border)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_OPACITY_REGEX = Regex(
        """\bopacity\s*:\s*([0-9]*\.?[0-9]+)(%?)""",
        RegexOption.IGNORE_CASE,
    )
    private val OBJECT_FIT_REGEX = Regex(
        """\bobject-fit\s*:\s*([a-z-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val VISUAL_OWN_STYLE_REGEX = Regex(
        """\b(?:background(?:-color|-image)?|border(?:-top|-right|-bottom|-left|-width)?|box-shadow|backdrop-filter|-webkit-backdrop-filter|outline)\s*:\s*(?!none\b|transparent\b|0(?:px)?\b|inherit\b|initial\b|unset\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))[^;}\n]+""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_RULE_REGEX = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val VIDEO_SELECTOR_HINT_REGEX = Regex("""(?:^|[^a-z0-9_-])video(?:$|[^a-z0-9_-])""", RegexOption.IGNORE_CASE)
    private val FULL_SIZE_DIM_REGEX = Regex("""^(?:100%|100vw|100vh|auto)$""", RegexOption.IGNORE_CASE)
    private val ZERO_OFFSET_REGEX = Regex("""^(?:0|0px|0%|0rem|0em|auto)$""", RegexOption.IGNORE_CASE)
    private val DECL_PAIR_REGEX = Regex("""([a-z-]+)\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE)

    private fun parseFlexibleTimeMs(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.dropLast(2).trim().toDoubleOrNull()?.roundToLong()
            s.endsWith("s") -> s.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1000.0).roundToLong() }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).roundToLong() }
        }
    }

    private fun singleChromiumPlan(durationMs: Long): SpanPlan {
        val dur = durationMs.coerceAtLeast(1L)
        return SpanPlan(
            spans = listOf(RenderSpan(0L, dur, SpanBackend.UNIFIED_CHROMIUM)),
            chromiumActiveRangesMs = listOf(0L..dur),
        )
    }

    private fun hasOpacityBelowOne(decl: String): Boolean {
        val m = INLINE_OPACITY_REGEX.find(decl) ?: return false
        val v = m.groupValues[1].toDoubleOrNull() ?: return false
        val norm = if (m.groupValues[2] == "%") v / 100.0 else v
        return norm.isFinite() && norm < 0.999
    }

    /**
     * Checks that a style block on `<video>` or its ancestor wrapper does not alter geometry,
     * framing, color, or compositing (allows only full-frame 100% sizing and `contain`/`cover`).
     */
    private fun inspectVideoChainDecl(decl: String, outFitModes: MutableSet<String>): Boolean {
        if (decl.isBlank()) return true
        if (VIDEO_DISALLOWED_STYLE_REGEX.containsMatchIn(decl)) return false
        if (hasOpacityBelowOne(decl)) return false
        for (m in DECL_PAIR_REGEX.findAll(decl)) {
            val prop = m.groupValues[1].trim().lowercase(Locale.US)
            val valStr = m.groupValues[2].trim().replace("!important", "", ignoreCase = true).trim()
            when (prop) {
                "width", "height" -> {
                    if (!FULL_SIZE_DIM_REGEX.matches(valStr)) return false
                }
                "left", "top", "right", "bottom" -> {
                    if (!ZERO_OFFSET_REGEX.matches(valStr)) return false
                }
                "inset" -> {
                    val parts = valStr.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { !ZERO_OFFSET_REGEX.matches(it) }) return false
                }
                "object-fit" -> {
                    val fit = valStr.lowercase(Locale.US)
                    if (fit != "contain" && fit != "cover") return false
                    outFitModes.add(fit)
                }
                "animation", "animation-name", "transition", "transition-property" -> {
                    if (!valStr.equals("none", ignoreCase = true)) return false
                }
            }
        }
        return true
    }

    private fun alignToFrameMs(ms: Long, fps: Int, durationMs: Long): Long {
        val safeFps = fps.coerceIn(1, 120)
        val clamped = ms.coerceIn(0L, durationMs)
        if (clamped == 0L || clamped == durationMs) return clamped
        val frameIdx = ((clamped.toDouble() * safeFps.toDouble()) / 1000.0).roundToLong().coerceAtLeast(0L)
        val alignedUs = ((frameIdx * 1_000_000.0) / safeFps.toDouble()).roundToLong()
        return (alignedUs / 1000L).coerceIn(0L, durationMs)
    }

    private data class ExplicitWindowParse(
        val present: Boolean,
        val valid: Boolean,
        val range: LongRange? = null,
    )

    private fun elementExplicitWindow(
        el: Element,
        durationMs: Long,
        inheritedOffsetMs: Long = 0L,
    ): ExplicitWindowParse {
        if (el.hasAttr("data-composition-id")) return ExplicitWindowParse(present = false, valid = true)
        val startRaw = el.attr("data-start").trim()
        val durRaw = el.attr("data-duration").trim()
        val endRaw = el.attr("data-end").trim()
        if (startRaw.isEmpty() && durRaw.isEmpty() && endRaw.isEmpty()) {
            return ExplicitWindowParse(present = false, valid = true)
        }
        // Fail closed on unparseable / relative expressions (e.g. "+=1s", "after:intro")
        // instead of silently collapsing data-start to 0L.
        val parsedStart = if (startRaw.isEmpty()) {
            0L
        } else {
            parseFlexibleTimeMs(startRaw) ?: return ExplicitWindowParse(present = true, valid = false)
        }
        val s = (inheritedOffsetMs + parsedStart).coerceIn(0L, durationMs)
        val e = when {
            endRaw.isNotEmpty() -> {
                val parsedEnd = parseFlexibleTimeMs(endRaw)
                    ?: return ExplicitWindowParse(present = true, valid = false)
                (inheritedOffsetMs + parsedEnd).coerceIn(s, durationMs)
            }
            durRaw.isNotEmpty() -> {
                val parsedDur = parseFlexibleTimeMs(durRaw)
                    ?: return ExplicitWindowParse(present = true, valid = false)
                (s + parsedDur).coerceIn(s, durationMs)
            }
            else -> durationMs
        }
        return ExplicitWindowParse(present = true, valid = true, range = s..e)
    }

    private fun hasOwnVisualContent(el: Element): Boolean {
        val tag = el.tagName().lowercase(Locale.US)
        if (tag in setOf("img", "svg", "iframe", "canvas", "hr", "input", "button", "textarea", "select")) {
            return true
        }
        if (el.ownText().isNotBlank()) return true
        if (VISUAL_OWN_STYLE_REGEX.containsMatchIn(el.attr("style"))) return true
        return false
    }

    /**
     * Walks visual elements under `[data-composition-id]` to prove every non-`<video>` visual
     * element is bounded by an explicit `[data-start, data-duration/data-end]` window.
     * Returns `null` if ANY unbounded persistent element is detected (forcing full Chromium render).
     */
    private fun collectOverlayWindows(
        root: Element,
        durationMs: Long,
        stylesClean: String,
    ): List<LongRange>? {
        val windows = ArrayList<LongRange>()

        fun classHasVisualCss(el: Element): Boolean {
            if (stylesClean.isBlank()) return false
            val tokens = ArrayList<String>(4)
            val id = el.id().trim()
            if (id.isNotEmpty()) tokens.add("#${id.lowercase(Locale.US)}")
            for (c in el.classNames()) {
                val tc = c.trim()
                if (tc.isNotEmpty()) tokens.add(".${tc.lowercase(Locale.US)}")
            }
            if (tokens.isEmpty()) return false
            for (m in STYLE_RULE_REGEX.findAll(stylesClean)) {
                val sel = m.groupValues[1].lowercase(Locale.US)
                val decl = m.groupValues[2]
                if (tokens.any { sel.contains(it) } && VISUAL_OWN_STYLE_REGEX.containsMatchIn(decl)) {
                    return true
                }
            }
            return false
        }

        fun walk(el: Element, inheritedOffsetMs: Long): Boolean {
            val tag = el.tagName().lowercase(Locale.US)
            if (tag in NON_VISUAL_TAGS) return true
            if (tag == "video") return true

            val explicit = elementExplicitWindow(el, durationMs, inheritedOffsetMs)
            if (explicit.present) {
                if (!explicit.valid) return false
                val range = explicit.range ?: return false
                // Bounded timed overlay subtree (unless it wraps a <video>, which we reject to stay safe).
                if (el.selectFirst("video") != null) return false
                if (range.last > range.first) {
                    windows.add(range)
                }
                return true
            }

            // Unbounded element: ONLY allowed if it is a pure transparent layout wrapper
            // containing children (e.g. a stage wrapper around <video> + timed overlays).
            if (hasOwnVisualContent(el) || classHasVisualCss(el)) {
                return false
            }
            val children = el.children()
            if (children.isEmpty()) {
                // Empty unbounded <div> with potential CSS pseudo-elements or sizing -> reject conservatively
                // unless it has neither id nor class nor style.
                if (el.id().isNotBlank() || el.classNames().isNotEmpty() || el.attr("style").isNotBlank()) {
                    return false
                }
                return true
            }
            for (child in children) {
                if (!walk(child, inheritedOffsetMs)) return false
            }
            return true
        }

        for (child in root.children()) {
            if (!walk(child, 0L)) return null
        }
        return windows
    }

    private fun mergeRanges(ranges: List<LongRange>): List<LongRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val out = ArrayList<LongRange>(sorted.size)
        var curStart = sorted[0].first
        var curEnd = sorted[0].last
        for (i in 1 until sorted.size) {
            val r = sorted[i]
            if (r.first <= curEnd) {
                curEnd = max(curEnd, r.last)
            } else {
                out.add(curStart..curEnd)
                curStart = r.first
                curEnd = r.last
            }
        }
        out.add(curStart..curEnd)
        return out
    }

    internal fun compileSpans(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StudioSmartPlanner.StreamProbe?>,
        parsedDoc: Document? = null,
    ): SpanPlan {
        val durMs = ir.durationMs.coerceAtLeast(1L)
        val html = ir.assembledHtml
        if (!ir.hasHtmlGraphics || html.isNullOrBlank() || ir.videoClips.isEmpty() || durMs < MIN_RAW_SPAN_MS * 2L) {
            return singleChromiumPlan(durMs)
        }
        if (ir.motionBlur?.enabled == true ||
            ir.videoEffects.isNotEmpty() ||
            ir.videoClips.any { it.flattenSlowMotion }
        ) {
            return singleChromiumPlan(durMs)
        }
        val lower = html.lowercase(Locale.US)
        // <canvas>, VFX, color grading, shader transitions, or motion blur apply across
        // video frames inside Chromium and MUST NOT jump to ungraded raw Media3 footage.
        // Pure-UI scripts (e.g. localized GSAP intro/outro animations) are validated strictly
        // below via StudioUnifiedVideoHtml.areScriptsStrictlyPureUi(requireSpanBounded = true).
        if (lower.contains("<canvas") ||
            lower.contains("data-vfx-chain") ||
            lower.contains("data-color-grading") ||
            lower.contains("data-color-group") ||
            lower.contains("<hf-color-group") ||
            lower.contains("data-transition") ||
            lower.contains("data-hf-transition") ||
            lower.contains("shader-transitions") ||
            lower.contains("data-motion-blur=\"on\"") ||
            lower.contains("data-motion-blur='on'") ||
            lower.contains("data-motion-blur=\"true\"") ||
            lower.contains("data-motion-blur='true'")
        ) {
            return singleChromiumPlan(durMs)
        }
        val doc = parsedDoc ?: runCatching { Jsoup.parse(html) }.getOrNull() ?: return singleChromiumPlan(durMs)
        val root = doc.selectFirst("[data-composition-id]") ?: doc.body() ?: return singleChromiumPlan(durMs)
        val stylesClean = doc.select("style:not([data-pi-vars=1])")
            .joinToString("\n") { it.data() }
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")

        // Inspect all <video> elements + their ancestor chains to verify unstyled full-frame framing.
        val videoEls = doc.select("video")
        if (videoEls.isEmpty()) {
            // Hybrid JSON clips + HTML without <video> tag: ensure root/body has no opaque background
            // that would paint behind/over synthesized video canvas differently from raw Media3 clip.
            if (VISUAL_OWN_STYLE_REGEX.containsMatchIn(root.attr("style")) ||
                VISUAL_OWN_STYLE_REGEX.containsMatchIn(doc.body()?.attr("style").orEmpty())
            ) {
                return singleChromiumPlan(durMs)
            }
            for (m in STYLE_RULE_REGEX.findAll(stylesClean)) {
                val sel = m.groupValues[1].lowercase(Locale.US)
                val decl = m.groupValues[2]
                val hitsRoot = Regex("""(?:^|[\s,>+~])(?:html|body|#root|\[data-composition-id)""").containsMatchIn(sel)
                if (hitsRoot && VISUAL_OWN_STYLE_REGEX.containsMatchIn(decl)) {
                    return singleChromiumPlan(durMs)
                }
            }
        }
        val fitModes = HashSet<String>()
        val videoChainTokens = HashSet<String>()
        for (v in videoEls) {
            var cur: Element? = v
            while (cur != null) {
                val tag = cur.tagName().lowercase(Locale.US)
                if (tag == "html") break
                if (tag != "body" && !cur.hasAttr("data-composition-id")) {
                    if (!inspectVideoChainDecl(cur.attr("style"), fitModes)) {
                        return singleChromiumPlan(durMs)
                    }
                    val id = cur.id().trim()
                    if (id.isNotEmpty()) videoChainTokens.add("#${id.lowercase(Locale.US)}")
                    for (cls in cur.classNames()) {
                        val tc = cls.trim()
                        if (tc.isNotEmpty()) videoChainTokens.add(".${tc.lowercase(Locale.US)}")
                    }
                }
                cur = cur.parent()
            }
        }
        for (m in STYLE_RULE_REGEX.findAll(stylesClean)) {
            val sel = m.groupValues[1].lowercase(Locale.US)
            val decl = m.groupValues[2]
            val hitsVideo = VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel) ||
                videoChainTokens.any { sel.contains(it) }
            if (hitsVideo && !inspectVideoChainDecl(decl, fitModes)) {
                return singleChromiumPlan(durMs)
            }
        }
        if (fitModes.size > 1) {
            // Mixed contain + cover across videos cannot be represented by a single uniform Presentation.
            return singleChromiumPlan(durMs)
        }
        if (StudioUnifiedVideoHtml.hasNonFontExternalStylesheet(doc)) {
            return singleChromiumPlan(durMs)
        }
        val scripts = doc.select("script")
        if (scripts.isNotEmpty() && !StudioUnifiedVideoHtml.areScriptsStrictlyPureUi(scripts, videoChainTokens, requireSpanBounded = true)) {
            return singleChromiumPlan(durMs)
        }
        val fitMode = if (fitModes.contains("cover")) VideoFitMode.COVER else VideoFitMode.CONTAIN

        // Collect all bounded overlay windows; fail closed to single UNIFIED_CHROMIUM on any unbounded overlay.
        val rawOverlayWindows = collectOverlayWindows(root, durMs, stylesClean)
            ?: return singleChromiumPlan(durMs)
        if (rawOverlayWindows.isEmpty()) {
            return singleChromiumPlan(durMs)
        }

        // Pad overlay windows by 1 frame on each edge so boundary frames never flicker on transitions.
        val padMs = max(34L, (1000L / ir.fps.coerceIn(1, 120)) + 2L)
        val paddedOverlays = mergeRanges(
            rawOverlayWindows.map { r ->
                val s = alignToFrameMs((r.first - padMs).coerceAtLeast(0L), ir.fps, durMs)
                val e = alignToFrameMs((r.last + padMs).coerceAtMost(durMs), ir.fps, durMs)
                s..e
            },
        )

        // Build candidate clean gaps = [0, durMs] \ paddedOverlays.
        val cleanGaps = ArrayList<LongRange>()
        var cursor = 0L
        for (ov in paddedOverlays) {
            if (ov.first > cursor) {
                cleanGaps.add(cursor..ov.first)
            }
            cursor = max(cursor, ov.last)
        }
        if (cursor < durMs) {
            cleanGaps.add(cursor..durMs)
        }

        // Verify each candidate raw gap is backed by a single unstyled full-frame video clip
        // with matching aspect ratio (or safe Presentation layout) and no overlaps/images/effects.
        data class ClipSpanInfo(val idx: Int, val startMs: Long, val endMs: Long)
        val clipSpans = ir.videoClips.mapIndexed { idx, clip ->
            val p = probes.getOrNull(idx)
            val s = clip.timelineStartMs.coerceAtLeast(0L)
            val e = s + StudioMedia3Pipeline.effectiveClipDurationMs(clip, p).coerceAtLeast(1L)
            ClipSpanInfo(idx, s, e)
        }
        // Raw passthrough feeds all clips into a single sequential Media3 EditedMediaItemSequence:
        // ANY global overlap anywhere on the timeline would push subsequent clips out of A/V sync.
        val sortedClipSpans = clipSpans.sortedBy { it.startMs }
        for (i in 1 until sortedClipSpans.size) {
            if (sortedClipSpans[i].startMs < sortedClipSpans[i - 1].endMs - 1L) {
                return singleChromiumPlan(durMs)
            }
        }

        val approvedRawSpans = ArrayList<RenderSpan>()
        for (gap in cleanGaps) {
            if (gap.last - gap.first < MIN_RAW_SPAN_MS) continue
            val overlapping = clipSpans.filter { it.startMs < gap.last && it.endMs > gap.first }
            if (overlapping.size != 1) continue
            val cs = overlapping[0]
            if (cs.startMs > gap.first || cs.endMs < gap.last) continue
            val clip = ir.videoClips[cs.idx]
            val probe = probes.getOrNull(cs.idx)
            if (clip.isImage || clip.loop || clip.videoEffects.isNotEmpty()) continue
            if (clip.rect != null && !clip.rect.isFullFrame()) continue
            if (abs(clip.speed - 1f) > 0.001f || clip.speedSegments.isNotEmpty()) continue
            if (probe == null || !probe.valid || !probe.hasVideo || probe.width <= 0 || probe.height <= 0) continue
            // 10-bit HDR (PQ=6 / HLG=7 / >=10-bit) uses different tone-mapping curves in Chromium vs
            // Media3 GL; keep the entire clip in Unified Chromium to prevent brightness jumps at span edges.
            if (probe.colorTransfer == 6 || probe.colorTransfer == 7 || probe.bitDepth >= 10) continue
            approvedRawSpans.add(
                RenderSpan(
                    startMs = gap.first,
                    endMs = gap.last,
                    backend = SpanBackend.MEDIA3_RAW_VIDEO,
                    videoClipIndex = cs.idx,
                ),
            )
        }

        val totalRawMs = approvedRawSpans.sumOf { it.durationMs }
        if (approvedRawSpans.isEmpty() ||
            totalRawMs < MIN_RAW_SPAN_MS ||
            totalRawMs.toDouble() < durMs.toDouble() * MIN_TOTAL_RAW_FRACTION
        ) {
            return singleChromiumPlan(durMs)
        }

        // Assemble final alternating spans covering [0, durMs] with zero gaps.
        val finalSpans = ArrayList<RenderSpan>()
        val chromiumRanges = ArrayList<LongRange>()
        var pos = 0L
        for (raw in approvedRawSpans.sortedBy { it.startMs }) {
            if (raw.startMs > pos) {
                finalSpans.add(RenderSpan(pos, raw.startMs, SpanBackend.UNIFIED_CHROMIUM))
                chromiumRanges.add(pos..raw.startMs)
            }
            finalSpans.add(raw)
            pos = raw.endMs
        }
        if (pos < durMs) {
            finalSpans.add(RenderSpan(pos, durMs, SpanBackend.UNIFIED_CHROMIUM))
            chromiumRanges.add(pos..durMs)
        }
        if (chromiumRanges.isEmpty()) {
            return singleChromiumPlan(durMs)
        }
        return SpanPlan(
            spans = finalSpans,
            chromiumActiveRangesMs = chromiumRanges,
            fitMode = fitMode,
        )
    }

    internal fun isTimeInRanges(timeMs: Long, ranges: List<LongRange>): Boolean {
        if (ranges.isEmpty()) return true
        for (r in ranges) {
            if (timeMs in r) return true
        }
        return false
    }

    internal fun isBatchOverlappingRanges(
        batchStartFrame: Int,
        batchCount: Int,
        fps: Int,
        timeOffsetMs: Long,
        ranges: List<LongRange>,
    ): Boolean {
        if (ranges.isEmpty()) return true
        val firstMs = StudioTileAtlas.frameTimeMs(batchStartFrame, fps, timeOffsetMs).roundToLong()
        val lastMs = StudioTileAtlas.frameTimeMs(batchStartFrame + (batchCount - 1).coerceAtLeast(0), fps, timeOffsetMs).roundToLong()
        for (r in ranges) {
            if (firstMs <= r.last && lastMs >= r.first) return true
        }
        return false
    }
}
