package app.pi.bridge.studio

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-JVM HTML/CSS preparer and fast-path classifier for Unified Chromium + WebCodecs video
 * compositing.
 *
 * Responsibilities:
 *  1. Strictly prove when a composition can take the zero-WebView Media3 static/segmented top-overlay
 *     fast path without losing any visual fidelity (`canUsePureTopOverlayFastPath`).
 *  2. Upgrade `<video>` tags in-place to GPU-accelerated `<canvas data-pi-video="1">` surfaces while
 *     rewriting CSS `video` tag selectors to specificity-identical `:is(video,canvas:where([data-pi-video="1"]))`
 *     so 100% of CSS (`z-index`, `object-fit`, `backdrop-filter`, `mix-blend-mode`, `clip-path`,
 *     `mask-image`, `box-shadow`, `preserve-3d`) and WebGL/Canvas APIs work natively inside Blink.
 *  3. Synthesize backing video surfaces for Hybrid JSON `clips` + `htmlPath` specs when clips have
 *     no Media3-only GPU effects, letting Hybrid renders also run 100% opaque in Unified Chromium.
 */
internal object StudioUnifiedVideoHtml {

    private val VIDEO_TAG_STYLE_EFFECT_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|border-radius|perspective|backface-visibility|mix-blend-mode|backdrop-filter|-webkit-backdrop-filter|mask-image|-webkit-mask-image|box-shadow|object-fit|object-position|z-index|overflow|width|height|left|top|right|bottom|inset|margin|padding|animation|animation-name|transition|transition-property)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_OPACITY_REGEX = Regex(
        """\bopacity\s*:\s*([0-9]*\.?[0-9]+)(%?)""",
        RegexOption.IGNORE_CASE,
    )
    private val CROSS_LAYER_OPTICAL_CSS_REGEX = Regex(
        """\b(?:backdrop-filter|-webkit-backdrop-filter)\s*:\s*(?!none\b|inherit\b|initial\b|unset\b)|\bmix-blend-mode\s*:\s*(?!normal\b|inherit\b|initial\b|unset\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_TRANSPARENT_BG_REGEX = Regex(
        """\bbackground(?:-color|-image)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\)|inherit\b|initial\b|unset\b)[^;}\n]+""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_RULE_REGEX = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val VIDEO_SELECTOR_HINT_REGEX = Regex("""(?:^|[^a-z0-9_-])video(?:$|[^a-z0-9_-])""", RegexOption.IGNORE_CASE)

    private fun hasInlineOpacityBelowOne(style: String): Boolean {
        val m = INLINE_OPACITY_REGEX.find(style) ?: return false
        val v = m.groupValues[1].toDoubleOrNull() ?: return false
        val norm = if (m.groupValues[2] == "%") v / 100.0 else v
        return norm.isFinite() && norm < 0.999
    }

    private fun hasStyleVisualOnVideoChain(style: String): Boolean {
        if (style.isBlank()) return false
        if (VIDEO_TAG_STYLE_EFFECT_REGEX.containsMatchIn(style)) return true
        return hasInlineOpacityBelowOne(style)
    }

    /**
     * Returns true ONLY when it is strictly provable that `<video>` is a single unstyled full-frame
     * opaque bottom layer and HTML contains purely top-only overlays (no HTML behind video, no
     * `backdrop-filter`, no `mix-blend-mode`, no CSS styling on `<video>` or its wrappers, and no
     * scripts/canvas that may read `<video>`).
     *
     * When this returns `false`, the pipeline MUST route through Unified Chromium + WebCodecs so
     * zero visual effects are compromised.
     */
    internal fun canUsePureTopOverlayFastPath(
        html: String?,
        videoClips: List<StudioTimelineIr.VideoClipIr>,
        parsedDoc: Document? = null,
    ): Boolean {
        if (html.isNullOrBlank()) return false
        if (videoClips.size > 1) return false
        if (videoClips.any { it.rect != null && !it.rect.isFullFrame() }) return false
        if (CROSS_LAYER_OPTICAL_CSS_REGEX.containsMatchIn(html)) return false
        val lower = html.lowercase(Locale.US)
        if (lower.contains("<canvas") ||
            lower.contains("<script") ||
            lower.contains("data-vfx-chain") ||
            lower.contains("data-color-grading") ||
            lower.contains("data-color-group") ||
            lower.contains("<hf-color-group") ||
            lower.contains("data-motion-blur=\"on\"") ||
            lower.contains("data-motion-blur=\"true\"")
        ) return false

        val doc = parsedDoc ?: runCatching { Jsoup.parse(html) }.getOrNull() ?: return false
        val styles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
        if (CROSS_LAYER_OPTICAL_CSS_REGEX.containsMatchIn(styles)) return false

        val videos = doc.select("video")
        if (videos.size > 1) return false
        if (videos.isEmpty()) {
            // Hybrid HTML with no <video> tag: allow pure-top-overlay fast path only if root/body
            // has no explicit opaque background and no stylesheet rule styles the synthetic `video` element.
            val rootEl = doc.selectFirst("[data-composition-id]")
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(rootEl?.attr("style").orEmpty())) return false
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(doc.body()?.attr("style").orEmpty())) return false
            for (m in STYLE_RULE_REGEX.findAll(styles)) {
                val sel = m.groupValues[1].lowercase(Locale.US)
                val decl = m.groupValues[2]
                if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(decl)) {
                    val hitsRoot = Regex("""(?:^|[\s,>+~])(?:html|body|#root|\[data-composition-id)""").containsMatchIn(sel)
                    if (hitsRoot || VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel)) return false
                }
                if (VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel) && hasStyleVisualOnVideoChain(decl)) {
                    return false
                }
            }
            return true
        }

        val v = videos.first() ?: return false
        // Any sibling before <video> inside its parent or an ancestor could paint behind <video>.
        val chainTokens = HashSet<String>()
        var cur: Element? = v
        while (cur != null) {
            val tag = cur.tagName().lowercase(Locale.US)
            if (tag == "html") break
            val styleAttr = cur.attr("style")
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(styleAttr)) return false
            if (tag != "body" && !cur.hasAttr("data-composition-id")) {
                if (hasStyleVisualOnVideoChain(styleAttr)) return false
                var prev = cur.previousElementSibling()
                while (prev != null) {
                    val pt = prev.tagName().lowercase(Locale.US)
                    if (pt != "style" && pt != "script" && pt != "meta" && pt != "link" && pt != "audio") {
                        return false
                    }
                    prev = prev.previousElementSibling()
                }
            } else {
                if (hasInlineOpacityBelowOne(styleAttr)) return false
            }
            val id = cur.id().trim()
            if (id.isNotEmpty()) chainTokens.add("#${id.lowercase(Locale.US)}")
            for (cls in cur.classNames()) {
                val tc = cls.trim()
                if (tc.isNotEmpty()) chainTokens.add(".${tc.lowercase(Locale.US)}")
            }
            cur = cur.parent()
        }

        // Inspect stylesheet rules targeting video, root/body, or any wrapper in <video>'s ancestor chain.
        for (m in STYLE_RULE_REGEX.findAll(styles)) {
            val sel = m.groupValues[1].lowercase(Locale.US)
            val decl = m.groupValues[2]
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(decl)) {
                val hitsRoot = Regex("""(?:^|[\s,>+~])(?:html|body|#root|\[data-composition-id)""").containsMatchIn(sel)
                if (hitsRoot || chainTokens.any { sel.contains(it) } || VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel)) {
                    return false
                }
            }
            val hitsVideo = VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel) || chainTokens.any { sel.contains(it) }
            if (hitsVideo && hasStyleVisualOnVideoChain(decl)) {
                return false
            }
        }
        return true
    }

    /**
     * Returns true when a composition contains `<video>` tags that have visual CSS styling
     * (transform/filter/clip-path/border-radius/mask/blend/shadow/opacity/layout), or elements
     * positioned behind `<video>`, or cross-layer `backdrop-filter` / `mix-blend-mode`.
     */
    internal fun hasVideoOrCrossLayerStyling(
        html: String?,
        videoClips: List<StudioTimelineIr.VideoClipIr>,
        parsedDoc: Document? = null,
    ): Boolean = videoClips.isNotEmpty() && !canUsePureTopOverlayFastPath(html, videoClips, parsedDoc)

    /**
     * Pure-JVM hardware-routing guard for proven pure-top-overlay compositions (`isPureTopOverlay == true`).
     *
     * Keeps `<video>` on Media3's zero-copy hardware MediaCodec -> GL pipeline (with WebView rendering
     * only the transparent HTML overlay) instead of pushing `<video>` through WebCodecs `<canvas>` when:
     *  1. Any video clip uses a codec unsupported by WebCodecs (avoids 1-2fps `/fallback-frame` JPEG stutter), or
     *  2. Any video clip is 4K+ (`max(w, h) >= 2560`), high-throughput (`>= 1080p@50fps`), or 10-bit HDR
     *     (PQ/HLG/`bitDepth >= 10`) AND the device's VirtualDisplay preserves hardware alpha.
     *
     * Always returns `false` if `isPureTopOverlay` is false, motion blur is enabled, or any clip loops.
     */
    internal fun shouldPreferMedia3HardwareVideoForPureTopOverlay(
        isPureTopOverlay: Boolean,
        motionBlurEnabled: Boolean,
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?>,
        outputFps: Int,
        virtualDisplayStripsAlpha: Boolean = false,
    ): Boolean {
        if (!isPureTopOverlay || motionBlurEnabled) return false
        if (clips.isEmpty() || clips.any { it.isImage || it.loop }) return false
        var hasUnsupportedWebCodecs = false
        var isHeavyOrHdr = false
        for (i in clips.indices) {
            val probe = probes.getOrNull(i) ?: continue
            if (!probe.valid || !probe.hasVideo) continue
            val mime = probe.videoMime
            if (!mime.isNullOrBlank() && StudioBinaryDemuxer.buildWebCodecsCodecString(mime, null) == null) {
                hasUnsupportedWebCodecs = true
            }
            val maxDim = maxOf(probe.width, probe.height)
            val effFps = maxOf(outputFps.coerceIn(1, 120), probe.frameRate.toInt().coerceAtLeast(0))
            val pixelRate = probe.width.toLong() * probe.height.toLong() * effFps.toLong()
            val isHdr = probe.colorTransfer == 6 || probe.colorTransfer == 7 || probe.bitDepth >= 10
            if (maxDim >= 2560 || pixelRate >= 1920L * 1080L * 50L || isHdr) {
                isHeavyOrHdr = true
            }
        }
        if (hasUnsupportedWebCodecs) return true
        return isHeavyOrHdr && !virtualDisplayStripsAlpha
    }

    /**
     * Rewrites standalone CSS type selector `video` to `:is(video,canvas:where([data-pi-video="1"]))`
     * with ZERO specificity drift (`(0,0,1)` == `(0,0,1)`), while strictly preserving comments,
     * quoted strings, attribute selectors `[...]`, `@keyframes`, and property declaration blocks.
     */
    internal fun rewriteCssVideoTagSelectors(css: String): String {
        if (css.isEmpty() || !css.contains("video", ignoreCase = true)) return css
        val out = StringBuilder(css.length + 64)
        var i = 0
        val n = css.length
        // Stack tracking active block kind: true = rule-list block (e.g. @media/@supports/@layer),
        // false = declaration or @keyframes block whose interior must be copied verbatim.
        val blockIsRuleList = ArrayList<Boolean>(4)

        fun inDeclarationBlock(): Boolean = blockIsRuleList.isNotEmpty() && !blockIsRuleList.last()

        val selectorBuf = StringBuilder()

        fun flushSelectorBuf() {
            if (selectorBuf.isNotEmpty()) {
                out.append(rewriteSelectorText(selectorBuf.toString()))
                selectorBuf.setLength(0)
            }
        }

        while (i < n) {
            val ch = css[i]
            // Comments
            if (ch == '/' && i + 1 < n && css[i + 1] == '*') {
                val end = css.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                if (inDeclarationBlock()) {
                    out.append(css, i, end)
                } else {
                    flushSelectorBuf()
                    out.append(css, i, end)
                }
                i = end
                continue
            }
            // Quoted strings
            if (ch == '"' || ch == '\'') {
                val quote = ch
                var j = i + 1
                while (j < n) {
                    val cj = css[j]
                    if (cj == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (cj == quote) {
                        j++
                        break
                    }
                    j++
                }
                if (inDeclarationBlock()) {
                    out.append(css, i, j)
                } else {
                    selectorBuf.append(css, i, j)
                }
                i = j
                continue
            }
            if (ch == '{') {
                val rawHeader = selectorBuf.toString()
                val trimmedHeader = rawHeader.trimStart()
                if (inDeclarationBlock()) {
                    // Nested brace inside @keyframes (e.g. `from { ... }`) or CSS nesting declaration
                    out.append('{')
                    blockIsRuleList.add(false)
                } else if (trimmedHeader.startsWith("@")) {
                    val atName = trimmedHeader.substring(1).takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase(Locale.US)
                    val isConditionalGroup = atName in setOf("media", "supports", "layer", "container", "document", "scope")
                    out.append(rawHeader)
                    selectorBuf.setLength(0)
                    out.append('{')
                    blockIsRuleList.add(isConditionalGroup)
                } else {
                    flushSelectorBuf()
                    out.append('{')
                    blockIsRuleList.add(false)
                }
                i++
                continue
            }
            if (ch == '}') {
                if (inDeclarationBlock()) {
                    out.append('}')
                } else {
                    flushSelectorBuf()
                    out.append('}')
                }
                if (blockIsRuleList.isNotEmpty()) {
                    blockIsRuleList.removeAt(blockIsRuleList.lastIndex)
                }
                i++
                continue
            }
            if (ch == ';' && !inDeclarationBlock()) {
                // Top-level at-rule statement like `@import ...;` or `@charset ...;`
                out.append(selectorBuf)
                selectorBuf.setLength(0)
                out.append(';')
                i++
                continue
            }
            if (inDeclarationBlock()) {
                out.append(ch)
            } else {
                selectorBuf.append(ch)
            }
            i++
        }
        if (selectorBuf.isNotEmpty()) {
            out.append(selectorBuf)
        }
        return out.toString()
    }

    private fun isIdentChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '-' || ch == '_'

    internal fun rewriteSelectorText(selector: String): String {
        if (!selector.contains("video", ignoreCase = true)) return selector
        val out = StringBuilder(selector.length + 32)
        var i = 0
        val n = selector.length
        var attrDepth = 0
        while (i < n) {
            val ch = selector[i]
            if (ch == '"' || ch == '\'') {
                val quote = ch
                var j = i + 1
                while (j < n) {
                    if (selector[j] == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (selector[j] == quote) {
                        j++
                        break
                    }
                    j++
                }
                out.append(selector, i, j)
                i = j
                continue
            }
            if (ch == '[') {
                attrDepth++
                out.append(ch)
                i++
                continue
            }
            if (ch == ']') {
                if (attrDepth > 0) attrDepth--
                out.append(ch)
                i++
                continue
            }
            if (attrDepth == 0 && i + 5 <= n && selector.regionMatches(i, "video", 0, 5, ignoreCase = true)) {
                val prev = if (i > 0) selector[i - 1] else ' '
                val next = if (i + 5 < n) selector[i + 5] else ' '
                val prevBlocks = isIdentChar(prev) || prev == '.' || prev == '#' || prev == ':' || prev == '@' || prev == '|'
                val nextBlocks = isIdentChar(next) || next == '('
                if (!prevBlocks && !nextBlocks) {
                    out.append(":is(video,canvas:where([data-pi-video=\"1\"]))")
                    i += 5
                    continue
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    /**
     * Prepares an HTML composition for Unified Chromium + WebCodecs rendering:
     *  - Strips `<audio>` sources so Media3 owns 100% of audio decoding & mixing.
     *  - Rewrites `<style>` blocks via [rewriteCssVideoTagSelectors] (specificity-exact).
     *  - Replaces every `<video>` in-place with a GPU-accelerated `<canvas data-pi-video="1">`
     *    carrying exact clip binding (`data-pi-clip-id`), all author attributes/classes/styles,
     *    and intrinsic post-rotation display dimensions so CSS `object-fit` / `aspect-ratio` /
     *    layout work identically from frame 0.
     */
    internal fun prepareUnifiedVideoHtml(
        html: String,
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?> = emptyList(),
    ): String {
        val doc = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)

        // Strip <audio> sources so Chromium never competes with Media3 AudioMixer.
        for (a in doc.select("audio")) {
            val orig = a.attr("src").trim()
            if (orig.isNotEmpty() && !a.hasAttr("data-pi-original-src")) {
                a.attr("data-pi-original-src", orig)
            }
            a.removeAttr("src")
            a.removeAttr("autoplay")
            a.attr("preload", "none")
            a.select("source").remove()
        }

        // Rewrite CSS `video` tag selectors inside every <style> element using DataNode so
        // quotes (`"1"`) and combinators (`>`) are emitted verbatim without HTML escaping.
        for (st in doc.select("style")) {
            val data = st.data()
            val rewritten = rewriteCssVideoTagSelectors(data)
            if (rewritten != data) {
                st.empty()
                st.appendChild(org.jsoup.nodes.DataNode(rewritten))
            }
        }

        val clipById = HashMap<String, Pair<StudioTimelineIr.VideoClipIr, StudioSmartPlanner.StreamProbe?>>(clips.size)
        for ((idx, clip) in clips.withIndex()) {
            val key = clip.id.ifBlank { "video_$idx" }
            clipById[key] = clip to probes.getOrNull(idx)
        }

        val videos = doc.select("video")
        if (videos.isNotEmpty()) {
            val strippedAttrs = setOf("src", "poster", "autoplay", "controls", "preload", "playsinline", "webkit-playsinline", "muted", "loop", "width", "height")
            for ((idx, v) in videos.withIndex()) {
                val clipId = v.attr("data-pi-clip-id").trim()
                    .ifBlank { v.id().trim() }
                    .ifBlank { "video_$idx" }
                val matched = clipById[clipId] ?: clips.getOrNull(idx)?.let { it to probes.getOrNull(idx) }
                val effectiveId = matched?.first?.id?.ifBlank { clipId } ?: clipId
                val probe = matched?.second
                val canvas = Element("canvas")
                for (attr in v.attributes()) {
                    val key = attr.key
                    if (key.lowercase(Locale.US) in strippedAttrs) continue
                    canvas.attr(key, attr.value)
                }
                val origSrc = v.attr("src").ifBlank { v.selectFirst("source")?.attr("src").orEmpty() }.trim()
                if (origSrc.isNotEmpty() && !canvas.hasAttr("data-pi-original-src")) {
                    canvas.attr("data-pi-original-src", origSrc)
                }
                canvas.attr("data-pi-video", "1")
                canvas.attr("data-pi-clip-id", effectiveId)
                if (v.hasAttr("loop") || v.attr("data-loop").equals("true", ignoreCase = true) || matched?.first?.loop == true) {
                    canvas.attr("data-pi-loop", "true")
                }
                if (probe != null && probe.valid && probe.hasVideo && probe.width > 0 && probe.height > 0) {
                    val (dw, dh) = StudioMedia3Pipeline.probeDisplayDimensions(probe)
                    canvas.attr("width", dw.toString())
                    canvas.attr("height", dh.toString())
                } else {
                    val attrW = StudioTimelineParsingHelpers.parsePositiveInt(v.attr("width"))
                    val attrH = StudioTimelineParsingHelpers.parsePositiveInt(v.attr("height"))
                    if (attrW != null && attrH != null) {
                        canvas.attr("width", attrW.toString())
                        canvas.attr("height", attrH.toString())
                    }
                }
                v.replaceWith(canvas)
            }
        } else if (clips.any { !it.isImage }) {
            // Hybrid JSON clips + HTML without <video> tag: synthesize backing <canvas data-pi-video>
            // elements underneath the composition so backdrop-filter, mix-blend-mode, and opaque
            // VirtualDisplay rendering work seamlessly for Hybrid renders too.
            val host = doc.selectFirst("[data-composition-id]") ?: doc.body()
            if (host != null) {
                val ordered = clips.withIndex()
                    .filter { !it.value.isImage }
                    .sortedWith(compareBy<IndexedValue<StudioTimelineIr.VideoClipIr>> { it.value.zIndex }.thenBy { it.value.timelineStartMs })
                // Prepend in reverse so lowest z-index sits earliest in DOM order underneath HTML.
                for (entry in ordered.asReversed()) {
                    val idx = entry.index
                    val clip = entry.value
                    val probe = probes.getOrNull(idx)
                    val clipId = clip.id.ifBlank { "video_$idx" }
                    val r = clip.rect
                    val posStyle = if (r != null && !r.isFullFrame()) {
                        val lx = String.format(Locale.US, "%.4f%%", r.x * 100f)
                        val ty = String.format(Locale.US, "%.4f%%", r.y * 100f)
                        val rw = String.format(Locale.US, "%.4f%%", r.w * 100f)
                        val rh = String.format(Locale.US, "%.4f%%", r.h * 100f)
                        "position:fixed;left:$lx;top:$ty;width:$rw;height:$rh;object-fit:contain;pointer-events:none;z-index:${clip.zIndex - 1000};"
                    } else {
                        "position:fixed;left:0;top:0;width:100%;height:100%;object-fit:contain;pointer-events:none;z-index:${clip.zIndex - 1000};"
                    }
                    val canvas = Element("canvas")
                        .attr("data-pi-video", "1")
                        .attr("data-pi-clip-id", clipId)
                        .attr("data-pi-synth", "1")
                        .attr("data-start", "${clip.timelineStartMs}ms")
                        .attr("style", posStyle)
                    val durMs = StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe)
                    if (durMs > 0L) {
                        canvas.attr("data-duration", "${durMs}ms")
                    }
                    if (clip.loop) {
                        canvas.attr("data-pi-loop", "true")
                    }
                    if (probe != null && probe.valid && probe.hasVideo && probe.width > 0 && probe.height > 0) {
                        val (dw, dh) = StudioMedia3Pipeline.probeDisplayDimensions(probe)
                        canvas.attr("width", dw.toString())
                        canvas.attr("height", dh.toString())
                    }
                    host.prependChild(canvas)
                }
            }
        }
        return doc.outerHtml()
    }
}
