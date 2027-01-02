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

    internal data class PureTopOverlayAnalysis(
        val eligible: Boolean,
        val fitMode: StudioSpanCompiler.VideoFitMode = StudioSpanCompiler.VideoFitMode.CONTAIN,
        val hasScript: Boolean = false,
        val has3dOrComplexOverlayCss: Boolean = false,
    )

    private val VIDEO_DISALLOWED_STYLE_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|clip|border-radius|perspective|backface-visibility|mix-blend-mode|backdrop-filter|-webkit-backdrop-filter|mask|mask-image|-webkit-mask|-webkit-mask-image|box-shadow|object-position|border|outline|aspect-ratio|max-width|max-height|min-width|min-height)\s*:""",
        RegexOption.IGNORE_CASE,
    )
    private val UNIVERSAL_UNSAFE_STYLE_REGEX = Regex(
        """\b(?:transform|translate|rotate|scale|filter|clip-path|clip|mask|mask-image|-webkit-mask|-webkit-mask-image|mix-blend-mode|backdrop-filter|-webkit-backdrop-filter)\s*:""",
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
    private val NEGATIVE_Z_INDEX_REGEX = Regex(
        """\bz-index\s*:\s*-\s*[1-9]\d*""",
        RegexOption.IGNORE_CASE,
    )
    private val COMPLEX_3D_OR_FILTER_OVERLAY_CSS_REGEX = Regex(
        """\b(?:preserve-3d|perspective\s*:\s*(?!none\b)|clip-path\s*:\s*(?!none\b)|mask-image\s*:\s*(?!none\b)|-webkit-mask-image\s*:\s*(?!none\b)|filter\s*:\s*(?!none\b|inherit\b|initial\b|unset\b))""",
        RegexOption.IGNORE_CASE,
    )
    private val STYLE_RULE_REGEX = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val VIDEO_SELECTOR_HINT_REGEX = Regex("""(?:^|[^a-z0-9_-])video(?:$|[^a-z0-9_-])""", RegexOption.IGNORE_CASE)
    private val DECL_PAIR_REGEX = Regex("""([a-z-]+)\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE)
    private val FULL_SIZE_DIM_REGEX = Regex("""^(?:100%|100vw|100vh)$""", RegexOption.IGNORE_CASE)
    private val ZERO_OFFSET_REGEX = Regex("""^(?:0|0px|0%|0rem|0em)$""", RegexOption.IGNORE_CASE)
    private val ZERO_OR_AUTO_Z_REGEX = Regex("""^(?:0|auto)$""", RegexOption.IGNORE_CASE)

    private val PURE_UI_SCRIPT_BASENAME_REGEX = Regex(
        """^(?:gsap|scrolltrigger|textplugin|splittext|customease|easepack|anime|lottie|dotlottie|pretext|hf-pretext|d3)(?:[.-][a-z0-9._-]+)?\.m?js$""",
        RegexOption.IGNORE_CASE,
    )
    private val SPAN_BOUNDED_SCRIPT_BASENAME_REGEX = Regex(
        """^(?:gsap|textplugin|splittext|customease|easepack|pretext|hf-pretext|d3)(?:[.-][a-z0-9._-]+)?\.m?js$""",
        RegexOption.IGNORE_CASE,
    )
    private val UNSAFE_PURE_UI_SCRIPT_REGEX = Regex(
        """\bvideo\b|<\s*(?:video|canvas|iframe|foreignobject)\b|createelement\s*\(\s*['"](?:video|canvas|iframe|style|link)|backdropfilter|backdrop-filter|mixblendmode|mix-blend-mode|\b(?:drawimage|teximage2d|createimagebitmap|getimagedata|createshader|getcontext)\s*\(|\b(?:webgl|three|shadertransitions|shader-transitions|pixi|regl|typegpu)\b|zindex\s*=\s*['"]?-|z-index\s*:\s*-|document\.write\s*\(|insertadjacenthtml\s*\(|\.\s*(?:prepend|insertbefore)\s*\(|insertrule\s*\(|document\.head|data-pi-video|data-vfx-chain|data-color-grading|data-color-group|hf-color-group|(?:document\.body|document\.documentelement)\s*\.\s*style\s*\.\s*(?:background|opacity|transform|filter|clippath|mask)""",
        RegexOption.IGNORE_CASE,
    )
    private val FONT_ONLY_STYLESHEET_HREF_REGEX = Regex(
        """(?:^https?://fonts\.googleapis\.com/|(?:^|/)fonts?(?:[._-][a-z0-9._-]+)?\.css(?:[?#].*)?$)""",
        RegexOption.IGNORE_CASE,
    )
    private val UNSAFE_SPAN_BOUNDED_SCRIPT_REGEX = Regex(
        """hf-seek|__piseek|__hfseek|__hf\s*(?:\.\s*seek|\s*=\s*\{[^}]*seek)|__hyperframes\s*\.\s*seek|__hyperframesseek|\bseekto\s*\(|registerframesource|createelement\s*\(|appendchild\s*\(|\.\s*append\s*\(|innerhtml\s*[+=]|outerhtml\s*=|insertrule\s*\(|setinterval\s*\(|settimeout\s*\(|requestanimationframe\s*\(|(?:document\.body|document\.documentelement)\s*\.\s*(?:style|classlist|classname)|['"]\s*(?:html|body|\*)\s*['"]""",
        RegexOption.IGNORE_CASE,
    )

    private fun hasInlineOpacityBelowOne(style: String): Boolean {
        val m = INLINE_OPACITY_REGEX.find(style) ?: return false
        val v = m.groupValues[1].toDoubleOrNull() ?: return false
        val norm = if (m.groupValues[2] == "%") v / 100.0 else v
        return norm.isFinite() && norm < 0.999
    }

    private data class VideoDimState(
        var sawWidth: Boolean = false,
        var sawHeight: Boolean = false,
        var sawLeft: Boolean = false,
        var sawRight: Boolean = false,
        var sawTop: Boolean = false,
        var sawBottom: Boolean = false,
    ) {
        fun isFramingComplete(): Boolean {
            val fullInset = sawLeft && sawRight && sawTop && sawBottom
            if (!sawWidth && !sawHeight) return true
            if (sawWidth && sawHeight) return true
            return fullInset
        }
    }

    /**
     * Strictly validates a CSS declaration block targeting `<video>` or one of its ancestor wrappers.
     * Allows only full-frame geometry (`width:100%` + `height:100%`, zero offsets/inset, `z-index:0|auto`)
     * and `object-fit: contain|cover`. Any visual mutation, partial width-only sizing (which top-aligns
     * instead of centering), animation, transition, or opacity < 1 fails closed.
     */
    private fun inspectFullFrameVideoDecl(
        decl: String,
        outFitModes: MutableSet<String>,
        dimState: VideoDimState,
    ): Boolean {
        if (decl.isBlank()) return true
        if (VIDEO_DISALLOWED_STYLE_REGEX.containsMatchIn(decl)) return false
        if (hasInlineOpacityBelowOne(decl)) return false
        for (m in DECL_PAIR_REGEX.findAll(decl)) {
            val prop = m.groupValues[1].trim().lowercase(Locale.US)
            val valStr = m.groupValues[2].trim().replace("!important", "", ignoreCase = true).trim()
            when (prop) {
                "width" -> {
                    if (!FULL_SIZE_DIM_REGEX.matches(valStr)) return false
                    dimState.sawWidth = true
                }
                "height" -> {
                    if (!FULL_SIZE_DIM_REGEX.matches(valStr)) return false
                    dimState.sawHeight = true
                }
                "left" -> {
                    if (!ZERO_OFFSET_REGEX.matches(valStr)) return false
                    dimState.sawLeft = true
                }
                "right" -> {
                    if (!ZERO_OFFSET_REGEX.matches(valStr)) return false
                    dimState.sawRight = true
                }
                "top" -> {
                    if (!ZERO_OFFSET_REGEX.matches(valStr)) return false
                    dimState.sawTop = true
                }
                "bottom" -> {
                    if (!ZERO_OFFSET_REGEX.matches(valStr)) return false
                    dimState.sawBottom = true
                }
                "inset" -> {
                    val parts = valStr.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { !ZERO_OFFSET_REGEX.matches(it) }) return false
                    dimState.sawLeft = true
                    dimState.sawRight = true
                    dimState.sawTop = true
                    dimState.sawBottom = true
                }
                "z-index" -> {
                    if (!ZERO_OR_AUTO_Z_REGEX.matches(valStr)) return false
                }
                "object-fit" -> {
                    val fit = valStr.lowercase(Locale.US)
                    if (fit != "contain" && fit != "cover") return false
                    outFitModes.add(fit)
                }
                "animation", "animation-name", "transition", "transition-property" -> {
                    if (!valStr.equals("none", ignoreCase = true)) return false
                }
                "margin", "margin-top", "margin-right", "margin-bottom", "margin-left",
                "padding", "padding-top", "padding-right", "padding-bottom", "padding-left" -> {
                    val parts = valStr.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { !ZERO_OFFSET_REGEX.matches(it) }) return false
                }
                "overflow", "overflow-x", "overflow-y" -> {
                    val ov = valStr.lowercase(Locale.US)
                    if (ov != "hidden" && ov != "visible" && ov != "clip") return false
                }
                "display" -> {
                    val disp = valStr.lowercase(Locale.US)
                    if (disp != "block" && disp != "inline-block" && disp != "contents") return false
                }
                "visibility" -> {
                    val vis = valStr.lowercase(Locale.US)
                    if (vis != "visible") return false
                }
            }
        }
        return true
    }

    /**
     * Strictly proves that every `<script>` tag in the document is a pure-UI overlay script that
     * CANNOT read, mutate, style, or layer behind `<video>` (and when [requireSpanBounded] is true,
     * cannot register global seek/DOM hooks outside bounded `[data-start]/[data-end]` windows).
     * Fail-closed: any unrecognized external script or suspicious token immediately returns `false`.
     */
    internal fun areScriptsStrictlyPureUi(
        scripts: List<Element>,
        videoChainTokens: Set<String>,
        requireSpanBounded: Boolean = false,
    ): Boolean {
        if (scripts.isEmpty()) return true
        val srcAllowRegex = if (requireSpanBounded) SPAN_BOUNDED_SCRIPT_BASENAME_REGEX else PURE_UI_SCRIPT_BASENAME_REGEX
        val chainPatterns = videoChainTokens.mapNotNull { tok ->
            val raw = tok.trim()
            if (raw.length < 2) return@mapNotNull null
            val prefix = raw[0]
            val ident = raw.substring(1)
            val escaped = Regex.escape(ident)
            val prefixEsc = Regex.escape(prefix.toString())
            // Match CSS selector form (`#id` / `.cls`) OR quoted JS string (`'id'` / `"id"`).
            Regex("""(?:$prefixEsc$escaped(?![a-z0-9_-])|['"]$escaped['"])""", RegexOption.IGNORE_CASE)
        }
        for (sc in scripts) {
            val typeAttr = sc.attr("type").trim().lowercase(Locale.US)
            if (typeAttr == "application/json" || typeAttr == "application/ld+json" || typeAttr == "importmap") {
                continue
            }
            val src = sc.attr("src").trim()
            if (src.isNotEmpty()) {
                val cleanPath = src.substringBefore('?').substringBefore('#')
                val basename = cleanPath.substringAfterLast('/')
                if (basename.isEmpty() || !srcAllowRegex.matches(basename)) {
                    return false
                }
            }
            val body = sc.data()
            if (body.isNotBlank()) {
                if (UNSAFE_PURE_UI_SCRIPT_REGEX.containsMatchIn(body)) return false
                if (requireSpanBounded && UNSAFE_SPAN_BOUNDED_SCRIPT_REGEX.containsMatchIn(body)) return false
                if (chainPatterns.any { it.containsMatchIn(body) }) return false
            }
        }
        return true
    }

    internal fun hasNonFontExternalStylesheet(doc: Document): Boolean {
        for (link in doc.select("link[rel~=stylesheet]")) {
            val href = link.attr("href").trim()
            if (href.isEmpty() || !FONT_ONLY_STYLESHEET_HREF_REGEX.containsMatchIn(href)) {
                return true
            }
        }
        return false
    }

    /**
     * Strictly proves when a composition's `<video>` layer(s) are unstyled full-frame opaque bottom
     * layers and HTML contains purely top-only overlays (no HTML behind `<video>`, no negative
     * `z-index`, no `backdrop-filter`, no `mix-blend-mode`, no visual CSS on `<video>` or its
     * wrappers, and — when [allowPureUiScript] is true — only strictly proven pure-UI scripts).
     */
    internal fun analyzePureTopOverlay(
        html: String?,
        videoClips: List<StudioTimelineIr.VideoClipIr>,
        parsedDoc: Document? = null,
        probes: List<StudioSmartPlanner.StreamProbe?> = emptyList(),
        allowPureUiScript: Boolean = false,
    ): PureTopOverlayAnalysis {
        if (html.isNullOrBlank()) return PureTopOverlayAnalysis(eligible = false)
        if (videoClips.any {
                (it.rect != null && !it.rect.isFullFrame()) ||
                    it.rectKeyframes.isNotEmpty() ||
                    it.alpha < 0.999f ||
                    abs(it.rotationDegrees) > 0.01f ||
                    it.videoFadeInMs > 0L ||
                    it.videoFadeOutMs > 0L
            }
        ) {
            return PureTopOverlayAnalysis(eligible = false)
        }
        if (videoClips.size > 1) {
            // Sequential non-overlapping clips only; overlapping tracks require multi-track compositor or Unified Chromium.
            val spans = ArrayList<Pair<Long, Long>>(videoClips.size)
            for (i in videoClips.indices) {
                val clip = videoClips[i]
                val probe = probes.getOrNull(i)
                val durMs = if (probe != null && probe.valid) {
                    StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe)
                } else {
                    clip.durationMs ?: return PureTopOverlayAnalysis(eligible = false)
                }
                if (durMs <= 0L) return PureTopOverlayAnalysis(eligible = false)
                val s = clip.timelineStartMs.coerceAtLeast(0L)
                spans.add(s to (s + durMs))
            }
            val sortedSpans = spans.sortedBy { it.first }
            for (i in 1 until sortedSpans.size) {
                if (sortedSpans[i].first < sortedSpans[i - 1].second - 1L) {
                    return PureTopOverlayAnalysis(eligible = false)
                }
            }
        }
        if (CROSS_LAYER_OPTICAL_CSS_REGEX.containsMatchIn(html)) return PureTopOverlayAnalysis(eligible = false)
        if (NEGATIVE_Z_INDEX_REGEX.containsMatchIn(html)) return PureTopOverlayAnalysis(eligible = false)
        val lower = html.lowercase(Locale.US)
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
            return PureTopOverlayAnalysis(eligible = false)
        }
        val hasScriptTag = lower.contains("<script")
        if (hasScriptTag && !allowPureUiScript) {
            return PureTopOverlayAnalysis(eligible = false)
        }

        val doc = parsedDoc ?: runCatching { Jsoup.parse(html) }.getOrNull()
            ?: return PureTopOverlayAnalysis(eligible = false)
        if (hasNonFontExternalStylesheet(doc)) {
            return PureTopOverlayAnalysis(eligible = false)
        }
        val styles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
        if (CROSS_LAYER_OPTICAL_CSS_REGEX.containsMatchIn(styles) || NEGATIVE_Z_INDEX_REGEX.containsMatchIn(styles)) {
            return PureTopOverlayAnalysis(eligible = false)
        }

        val hasComplexCss = COMPLEX_3D_OR_FILTER_OVERLAY_CSS_REGEX.containsMatchIn(styles) ||
            COMPLEX_3D_OR_FILTER_OVERLAY_CSS_REGEX.containsMatchIn(html) ||
            doc.selectFirst("svg filter") != null

        val scripts = if (hasScriptTag) doc.select("script") else emptyList()
        val fitModes = HashSet<String>()
        val videos = doc.select("video")
        if (videos.isEmpty()) {
            // Hybrid HTML with no <video> tag: allow pure-top-overlay fast path only if root/body
            // has no explicit opaque background and no stylesheet rule mutates the synthetic `video` element.
            val rootEl = doc.selectFirst("[data-composition-id]")
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(rootEl?.attr("style").orEmpty())) {
                return PureTopOverlayAnalysis(eligible = false)
            }
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(doc.body()?.attr("style").orEmpty())) {
                return PureTopOverlayAnalysis(eligible = false)
            }
            val synthDim = VideoDimState()
            for (m in STYLE_RULE_REGEX.findAll(styles)) {
                val sel = m.groupValues[1].lowercase(Locale.US)
                val decl = m.groupValues[2]
                if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(decl)) {
                    val hitsRoot = Regex("""(?:^|[\s,>+~])(?:html|body|#root|\[data-composition-id)""").containsMatchIn(sel)
                    if (hitsRoot || VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel)) {
                        return PureTopOverlayAnalysis(eligible = false)
                    }
                }
                if (VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel) && !inspectFullFrameVideoDecl(decl, fitModes, synthDim)) {
                    return PureTopOverlayAnalysis(eligible = false)
                }
            }
            if (!synthDim.isFramingComplete() || fitModes.size > 1) {
                return PureTopOverlayAnalysis(eligible = false)
            }
            if (scripts.isNotEmpty() && !areScriptsStrictlyPureUi(scripts, emptySet(), requireSpanBounded = false)) {
                return PureTopOverlayAnalysis(eligible = false)
            }
            val fitMode = if (fitModes.contains("cover")) {
                StudioSpanCompiler.VideoFitMode.COVER
            } else {
                StudioSpanCompiler.VideoFitMode.CONTAIN
            }
            return PureTopOverlayAnalysis(
                eligible = true,
                fitMode = fitMode,
                hasScript = scripts.isNotEmpty(),
                has3dOrComplexOverlayCss = hasComplexCss,
            )
        }

        if (videos.size != videoClips.size) {
            return PureTopOverlayAnalysis(eligible = false)
        }

        val chainTokens = HashSet<String>()
        val perVideoDimStates = ArrayList<Pair<Set<String>, VideoDimState>>(videos.size)
        for (v in videos) {
            val ownTokens = HashSet<String>()
            val dimState = VideoDimState()
            var cur: Element? = v
            while (cur != null) {
                val tag = cur.tagName().lowercase(Locale.US)
                if (tag == "html") break
                val styleAttr = cur.attr("style")
                if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(styleAttr)) {
                    return PureTopOverlayAnalysis(eligible = false)
                }
                if (tag != "body" && !cur.hasAttr("data-composition-id")) {
                    val targetDim = if (cur === v) dimState else VideoDimState()
                    if (!inspectFullFrameVideoDecl(styleAttr, fitModes, targetDim)) {
                        return PureTopOverlayAnalysis(eligible = false)
                    }
                    if (cur !== v && !targetDim.isFramingComplete()) {
                        return PureTopOverlayAnalysis(eligible = false)
                    }
                    var prev = cur.previousElementSibling()
                    while (prev != null) {
                        val pt = prev.tagName().lowercase(Locale.US)
                        if (pt != "style" && pt != "script" && pt != "meta" && pt != "link" && pt != "audio" && pt != "source" && pt != "video") {
                            return PureTopOverlayAnalysis(eligible = false)
                        }
                        prev = prev.previousElementSibling()
                    }
                } else {
                    if (hasInlineOpacityBelowOne(styleAttr)) {
                        return PureTopOverlayAnalysis(eligible = false)
                    }
                }
                val id = cur.id().trim()
                if (id.isNotEmpty()) {
                    val tok = "#${id.lowercase(Locale.US)}"
                    chainTokens.add(tok)
                    if (cur === v) ownTokens.add(tok)
                }
                for (cls in cur.classNames()) {
                    val tc = cls.trim()
                    if (tc.isNotEmpty()) {
                        val tok = ".${tc.lowercase(Locale.US)}"
                        chainTokens.add(tok)
                        if (cur === v) ownTokens.add(tok)
                    }
                }
                for (attrName in listOf("data-clip-id", "data-pi-clip-id", "data-scene-id")) {
                    val av = cur.attr(attrName).trim()
                    if (av.isNotEmpty()) {
                        val tok = "$attrName=\"${av.lowercase(Locale.US)}\""
                        chainTokens.add(tok)
                        chainTokens.add("[$attrName")
                        if (cur === v) {
                            ownTokens.add(tok)
                            ownTokens.add("[$attrName")
                        }
                    }
                }
                cur = cur.parent()
            }
            perVideoDimStates.add(ownTokens to dimState)
        }

        // Inspect stylesheet rules targeting video, root/body, or any wrapper in <video>'s ancestor chain.
        for (m in STYLE_RULE_REGEX.findAll(styles)) {
            val sel = m.groupValues[1].lowercase(Locale.US)
            val decl = m.groupValues[2]
            if (NON_TRANSPARENT_BG_REGEX.containsMatchIn(decl)) {
                val hitsRoot = Regex("""(?:^|[\s,>+~])(?:html|body|#root|\[data-composition-id)""").containsMatchIn(sel)
                if (hitsRoot || chainTokens.any { sel.contains(it) } || VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel)) {
                    return PureTopOverlayAnalysis(eligible = false)
                }
            }
            // Universal selector `*` with visual mutations (transform/filter/opacity) affects <video> too,
            // while standard `* { margin: 0; padding: 0; box-sizing: border-box; }` resets remain allowed.
            val hitsUniversal = Regex("""(?:^|[\s,>+~])\*""").containsMatchIn(sel)
            if (hitsUniversal && (UNIVERSAL_UNSAFE_STYLE_REGEX.containsMatchIn(decl) || hasInlineOpacityBelowOne(decl))) {
                return PureTopOverlayAnalysis(eligible = false)
            }
            val hitsVideoTag = VIDEO_SELECTOR_HINT_REGEX.containsMatchIn(sel)
            val hitsChain = chainTokens.any { sel.contains(it) }
            if (hitsVideoTag || hitsChain) {
                var matchedAnyOwnVideo = false
                for ((ownTokens, dimState) in perVideoDimStates) {
                    if (hitsVideoTag || ownTokens.any { sel.contains(it) }) {
                        matchedAnyOwnVideo = true
                        if (!inspectFullFrameVideoDecl(decl, fitModes, dimState)) {
                            return PureTopOverlayAnalysis(eligible = false)
                        }
                    }
                }
                if (!matchedAnyOwnVideo) {
                    val wrapperDim = VideoDimState()
                    if (!inspectFullFrameVideoDecl(decl, fitModes, wrapperDim) || !wrapperDim.isFramingComplete()) {
                        return PureTopOverlayAnalysis(eligible = false)
                    }
                }
            }
        }
        if (perVideoDimStates.any { !it.second.isFramingComplete() } || fitModes.size > 1) {
            return PureTopOverlayAnalysis(eligible = false)
        }
        if (scripts.isNotEmpty() && !areScriptsStrictlyPureUi(scripts, chainTokens, requireSpanBounded = false)) {
            return PureTopOverlayAnalysis(eligible = false)
        }

        val fitMode = if (fitModes.contains("cover")) {
            StudioSpanCompiler.VideoFitMode.COVER
        } else {
            StudioSpanCompiler.VideoFitMode.CONTAIN
        }
        return PureTopOverlayAnalysis(
            eligible = true,
            fitMode = fitMode,
            hasScript = scripts.isNotEmpty(),
            has3dOrComplexOverlayCss = hasComplexCss,
        )
    }

    /**
     * Backwards-compatible strict pure-top-overlay check (script-free, used for Tier 1 static and
     * Tier 1.5 segmented-static promotion).
     */
    internal fun canUsePureTopOverlayFastPath(
        html: String?,
        videoClips: List<StudioTimelineIr.VideoClipIr>,
        parsedDoc: Document? = null,
        probes: List<StudioSmartPlanner.StreamProbe?> = emptyList(),
    ): Boolean = analyzePureTopOverlay(
        html = html,
        videoClips = videoClips,
        parsedDoc = parsedDoc,
        probes = probes,
        allowPureUiScript = false,
    ).eligible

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
     * only the transparent HTML overlay, accelerated by Zero-IPC Hold-Horizon + 4px GL stamp) instead
     * of pushing `<video>` through WebCodecs `<canvas>` when:
     *  1. Any video clip uses a codec unsupported by WebCodecs (avoids 1-2fps `/fallback-frame` JPEG stutter), or
     *  2. Any video clip is 4K+ (`max(w, h) >= 2560`), high-throughput (`>= 1080p@50fps`), or 10-bit HDR
     *     (PQ/HLG/`bitDepth >= 10`) AND the device's VirtualDisplay preserves hardware alpha, or
     *  3. [preferStandardSdrHardwareVideo] is enabled for standard SDR (`<= 1080p`) pure-top-overlay
     *     real-footage timelines (using hardware alpha OES when preserved, or dirty-band software alpha
     *     + Zero-IPC Hold-Horizon when 2D-only overlay CSS is proven).
     *
     * Always fails closed (`false`) if `isPureTopOverlay` is false, motion blur is enabled, any clip
     * loops / is an image / extends beyond source duration (freeze-frame), or 3D/filter overlay CSS
     * would hit software alpha.
     */
    internal fun shouldPreferMedia3HardwareVideoForPureTopOverlay(
        isPureTopOverlay: Boolean,
        motionBlurEnabled: Boolean,
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?>,
        outputFps: Int,
        virtualDisplayStripsAlpha: Boolean = false,
        has3dOrComplexOverlayCss: Boolean = false,
        virtualDisplayAlphaVerified: Boolean = !virtualDisplayStripsAlpha,
        preferStandardSdrHardwareVideo: Boolean = false,
    ): Boolean {
        if (!isPureTopOverlay || motionBlurEnabled) return false
        if (clips.isEmpty() || clips.any { it.isImage || it.loop }) return false
        var hasUnsupportedWebCodecs = false
        var isHeavyOrHdr = false
        var maxClipDim = 0
        for (i in clips.indices) {
            val clip = clips[i]
            val probe = probes.getOrNull(i) ?: continue
            if (!probe.valid || !probe.hasVideo) continue
            // If HTML extends <video data-duration="..."> past source media duration, HTML freezes
            // the last frame while Media3 pads black; keep freeze-frame clips in Unified Chromium.
            if (clip.durationMs != null && probe.durationMs > 0L && clip.speed > 0.01f && clip.speedSegments.isEmpty()) {
                val availOutMs = ((probe.durationMs - clip.inMs).coerceAtLeast(0L).toDouble() / clip.speed.toDouble()).toLong()
                if (clip.durationMs > availOutMs + 150L) return false
            }
            val mime = probe.videoMime
            if (!mime.isNullOrBlank() && StudioBinaryDemuxer.buildWebCodecsCodecString(mime, null) == null) {
                hasUnsupportedWebCodecs = true
            }
            val maxDim = maxOf(probe.width, probe.height)
            if (maxDim > maxClipDim) maxClipDim = maxDim
            val effFps = maxOf(outputFps.coerceIn(1, 120), probe.frameRate.toInt().coerceAtLeast(0))
            val pixelRate = probe.width.toLong() * probe.height.toLong() * effFps.toLong()
            val isHdr = probe.colorTransfer == 6 || probe.colorTransfer == 7 || probe.bitDepth >= 10
            if (maxDim >= 2560 || pixelRate >= 1920L * 1080L * 50L || isHdr) {
                isHeavyOrHdr = true
            }
        }
        if (hasUnsupportedWebCodecs) return true
        if (has3dOrComplexOverlayCss && !virtualDisplayAlphaVerified) return false
        if (isHeavyOrHdr) return !virtualDisplayStripsAlpha
        if (preferStandardSdrHardwareVideo) {
            if (!virtualDisplayStripsAlpha) return true
            return !has3dOrComplexOverlayCss && maxClipDim <= 1920
        }
        return false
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
