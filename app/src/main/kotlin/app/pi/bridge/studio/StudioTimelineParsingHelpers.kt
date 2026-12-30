package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.jsoup.Jsoup
import kotlin.math.min

/**
 * Pure parsing, CSS/HTML normalization, automation envelope, ducking window,
 * variable substitution, and local asset inlining helpers for [StudioTimelineIr]
 * and [StudioHyperFramesCompiler].
 */
internal object StudioTimelineParsingHelpers {

    fun alignEven(v: Int): Int {
        val c = v.coerceIn(64, 4096)
        return if (c % 2 == 0) c else c + 1
    }

    fun normalizeVideoMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "default") return null
        return when (clean) {
            "h264", "h.264", "avc", "x264", "mp4v" -> "video/avc"
            "h265", "h.265", "hevc", "x265" -> "video/hevc"
            "vp8" -> "video/x-vnd.on2.vp8"
            "vp9" -> "video/x-vnd.on2.vp9"
            "av1", "av01" -> "video/av01"
            else -> if (clean.startsWith("video/")) clean else null
        }
    }

    fun normalizeAudioMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "default") return null
        return when (clean) {
            "aac", "mp4a", "m4a" -> "audio/mp4a-latm"
            "opus" -> "audio/opus"
            "vorbis", "ogg" -> "audio/vorbis"
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            else -> if (clean.startsWith("audio/")) clean else null
        }
    }

    private val PI_VARS_SCRIPT_REGEX = Regex("""<script\b[^>]*data-pi-vars="1"[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val CSS_ANIMATION_REGEX = Regex("""(?:animation(?:-name)?|transition)\s*:""", RegexOption.IGNORE_CASE)

    /**
     * Heuristic detector for Tier-1 Static-HTML GPU Promotion:
     * returns true when an HTML overlay contains NO animation/script motion and NO timed clips
     * (`data-start`), so it can be painted ONCE into the resident OES texture and composited at full hardware speed.
     */
    fun isHtmlStaticPromotable(html: String): Boolean {
        val cleaned = PI_VARS_SCRIPT_REGEX.replace(html, "")
        val low = cleaned.lowercase(Locale.US)
        if (low.contains("data-vfx-chain") ||
            low.contains("data-color-grading") ||
            low.contains("data-color-group") ||
            low.contains("<hf-color-group") ||
            low.contains("data-motion-blur=\"on\"") ||
            low.contains("data-motion-blur=\"true\"")
        ) {
            return false
        }
        if (low.contains("data-static=\"true\"") || low.contains("data-static-overlay=\"true\"")) return true
        if (low.contains("data-dynamic=\"true\"")) return false
        if (CSS_ANIMATION_REGEX.containsMatchIn(low)) return false
        val dynamicSignals = listOf(
            "<script",
            "@keyframes",
            "gsap",
            "requestanimationframe",
            "__piseek",
            "__hfseek",
            "__hyperframesseek",
            "<canvas",
            "<animate",
            "data-start=",
            "data-clip-id=",
            "data-scene-id=",
            "data-composition-src=",
            "data-playback-start=",
        )
        if (low.contains("data-no-timeline") && dynamicSignals.none { low.contains(it) }) return true
        return dynamicSignals.none { low.contains(it) }
    }

    // ----------------------------------------- HyperFrames HTML Compiler ----


    internal fun normalizeHdrMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US).orEmpty()) {
        "keep", "keep_hdr" -> "keep"
        "tone_map", "tonemap", "sdr", "opengl" -> "tone_map"
        "tone_map_mediacodec", "mediacodec" -> "tone_map_mediacodec"
        else -> "auto"
    }

    internal fun parseOptionalNonNegativeInt(obj: JSONObject?, key: String): Int? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.optInt(key, -1)
        return if (v >= 0) v else null
    }

    internal fun warnDeprecatedVisualFields(spec: JSONObject?, issues: MutableList<StudioTimelineIr.LintIssue>) {
        if (spec == null) return
        val found = ArrayList<String>()
        if (spec.has("colorGrade") || spec.has("globalColorGrade")) found.add("colorGrade")
        if (spec.has("subtitles")) found.add("subtitles")
        if (spec.has("lottieOverlays") || spec.has("lottie") || spec.has("lottieLayers")) found.add("lottieOverlays")
        if (found.isNotEmpty()) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "字段 ${found.joinToString(", ")} 已废弃：调色/模糊/LUT/裁剪请直接使用原生 Media3 effects，复杂字幕/动效请使用 HyperFrames HTML/CSS/SVG。",
                    fix = "使用 effects: [{type: 'hsl'|'brightness'|'contrast'|'lut'|'blur_bg'|...}] 或 HyperFrames index.html。",
                ),
            )
        }
    }

    internal fun optNonNullString(obj: JSONObject?, key: String): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    internal fun optPositiveInt(obj: JSONObject?, key: String): Int? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optInt(key, 0).takeIf { it > 0 }
    }

    internal fun optPositiveLong(obj: JSONObject?, key: String): Long? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optLong(key, 0L).takeIf { it > 0L }
    }

    internal fun optPositiveDouble(obj: JSONObject?, key: String): Double? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optDouble(key, Double.NaN).takeIf { it.isFinite() && it > 0.0 }
    }


    internal data class ParsedAutomation(
        val volumePoints: List<StudioMedia3Effects.VolumeAutomationPoint> = emptyList(),
        val rateSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList(),
        val hasFxAutomation: Boolean = false,
    )

    internal fun parseAutomationRaw(
        raw: String?,
        scope: String,
        allowRate: Boolean,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): ParsedAutomation {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ParsedAutomation()
        return try {
            if (text.startsWith("[")) {
                ParsedAutomation(volumePoints = parseVolumeAutomationPoints(JSONArray(text), scope, issues))
            } else {
                parseAutomationEnvelopeObject(JSONObject(text), scope, allowRate, issues)
            }
        } catch (e: Exception) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "invalid-automation",
                    message = "$scope 的 data-automation JSON 解析失败：${e.message}，已忽略。",
                    fix = """请传入有效 JSON，例如 {"version":1,"lanes":[{"target":"volume","points":[{"t":0,"v":1},{"t":2.5,"v":0.35}]}]}。""",
                ),
            )
            ParsedAutomation()
        }
    }

    internal fun parseAutomationFromJsonObject(
        containerObj: JSONObject,
        scope: String,
        allowRate: Boolean,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): ParsedAutomation {
        var volumePoints: List<StudioMedia3Effects.VolumeAutomationPoint> = emptyList()
        var rateSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList()
        var hasFxAuto = false
        val autoVal = containerObj.opt("automation")
        when (autoVal) {
            is JSONObject -> {
                val parsed = parseAutomationEnvelopeObject(autoVal, scope, allowRate, issues)
                volumePoints = parsed.volumePoints
                rateSegments = parsed.rateSegments
                hasFxAuto = parsed.hasFxAutomation
            }
            is String -> if (autoVal.isNotBlank()) {
                val parsed = parseAutomationRaw(autoVal, scope, allowRate, issues)
                volumePoints = parsed.volumePoints
                rateSegments = parsed.rateSegments
                hasFxAuto = parsed.hasFxAutomation
            }
            is JSONArray -> {
                volumePoints = parseVolumeAutomationPoints(autoVal, scope, issues)
            }
        }
        if (volumePoints.isEmpty()) {
            val volArr = containerObj.optJSONArray("volumeAutomation")
            if (volArr != null) {
                volumePoints = parseVolumeAutomationPoints(volArr, scope, issues)
            }
        }
        return ParsedAutomation(volumePoints = volumePoints, rateSegments = rateSegments, hasFxAutomation = hasFxAuto)
    }

    internal fun parseAutomationEnvelopeObject(
        obj: JSONObject,
        scope: String,
        allowRate: Boolean,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): ParsedAutomation {
        val lanes = obj.optJSONArray("lanes") ?: return ParsedAutomation()
        var volumePoints: List<StudioMedia3Effects.VolumeAutomationPoint> = emptyList()
        var rateSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList()
        var hasFxAuto = false
        for (li in 0 until lanes.length()) {
            val lane = lanes.optJSONObject(li) ?: continue
            val target = lane.optString("target", "").trim().lowercase(Locale.US)
            val pointsArr = lane.optJSONArray("points")
            when {
                target == "volume" -> {
                    volumePoints = parseVolumeAutomationPoints(pointsArr, "$scope.lanes[$li](volume)", issues)
                }
                target == "rate" -> {
                    if (!allowRate) {
                        issues.add(
                            StudioTimelineIr.LintIssue(
                                severity = "warning",
                                rule = "unsupported-audio-rate-automation",
                                message = "$scope 的 data-automation 包含 target=\"rate\"；静态图片不支持变速曲线，已忽略。",
                            ),
                        )
                    } else if (pointsArr != null) {
                        val ratePts = ArrayList<StudioMedia3Effects.RateAutomationPoint>(pointsArr.length())
                        val limit = min(pointsArr.length(), 512)
                        for (pi in 0 until limit) {
                            val pt = pointsArr.optJSONObject(pi) ?: continue
                            val timeMs = parseAutomationTimeMs(pt) ?: continue
                            val vRaw = (pt.opt("v") as? Number ?: pt.opt("value") as? Number)?.toDouble() ?: continue
                            if (!vRaw.isFinite() || vRaw <= 0.0) continue
                            val curve = (pt.opt("curve") as? Number)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
                            ratePts.add(StudioMedia3Effects.RateAutomationPoint(timeMs = timeMs, rate = vRaw.toFloat().coerceIn(0.25f, 8f), curve = curve))
                        }
                        if (ratePts.isNotEmpty()) {
                            rateSegments = StudioMedia3Effects.buildSpeedSegmentsFromRatePoints(ratePts)
                        }
                    }
                }
                target.startsWith("fx.") -> {
                    // Handled by StudioWebAudioFxBaker (Chromium OfflineAudioContext + hf-audio-fx.js)
                    hasFxAuto = true
                }
                target.isNotEmpty() -> {
                    issues.add(
                        StudioTimelineIr.LintIssue(
                            severity = "warning",
                            rule = "unsupported-automation-target",
                            message = "$scope 的 data-automation 目标 \"$target\" 不受支持（支持 volume / rate / fx.*），已忽略。",
                        ),
                    )
                }
            }
        }
        return ParsedAutomation(volumePoints = volumePoints, rateSegments = rateSegments, hasFxAutomation = hasFxAuto)
    }

    internal fun parseAutomationTimeMs(pt: JSONObject): Long? {
        val msNum = pt.opt("timeMs") as? Number
        if (msNum != null && msNum.toDouble().isFinite()) {
            return msNum.toLong().coerceAtLeast(0L)
        }
        val tVal = pt.opt("t")
        if (tVal is Number && tVal.toDouble().isFinite()) {
            return (tVal.toDouble() * 1000.0).roundToLong().coerceAtLeast(0L)
        }
        if (tVal is String) {
            return parseDurationMs(tVal)
        }
        return null
    }

    internal fun parseVolumeAutomationPoints(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<StudioMedia3Effects.VolumeAutomationPoint> {
        if (arr == null || arr.length() == 0) return emptyList()
        if (arr.length() > 512) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "automation-points-truncated",
                    message = "$scope 的音量自动化关键帧超过 512 个，已截断至前 512 个。",
                ),
            )
        }
        val limit = min(arr.length(), 512)
        val out = ArrayList<StudioMedia3Effects.VolumeAutomationPoint>(limit)
        var warnedBoostClamp = false
        for (i in 0 until limit) {
            val pt = arr.optJSONObject(i) ?: continue
            val timeMs = parseAutomationTimeMs(pt) ?: continue
            val vNum = (pt.opt("v") as? Number ?: pt.opt("value") as? Number)?.toDouble() ?: continue
            if (!vNum.isFinite()) continue
            if (vNum > 1.001 && !warnedBoostClamp) {
                warnedBoostClamp = true
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "volume-automation-clamped",
                        message = "$scope 的 volume 曲线点 v=$vNum 超出 0..1.0（Media3 GainProcessor 仅作 0..1.0 衰减），已钳位至 1.0；如需放大音量请设置在 data-volume / volume（0..3.98）。",
                    ),
                )
            }
            val curve = (pt.opt("curve") as? Number)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
            out.add(
                StudioMedia3Effects.VolumeAutomationPoint(
                    timeMs = timeMs,
                    value = vNum.toFloat().coerceIn(0f, 1f),
                    curve = curve,
                ),
            )
        }
        return out.sortedBy { it.timeMs }
    }

    internal fun parseDuckWindowsAttr(
        raw: String?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<LongRange> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        return try {
            parseDuckWindows(JSONArray(text), scope, issues)
        } catch (e: Exception) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "invalid-duck-window",
                    message = "$scope 的 data-duck-windows JSON 解析失败：${e.message}，已忽略。",
                    fix = "请传入毫秒区间数组，例如 [[1000,4000],[6000,8500]]。",
                ),
            )
            emptyList()
        }
    }

    internal fun parseDuckWindows(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<LongRange> {
        if (arr == null) return emptyList()
        val out = ArrayList<LongRange>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i)
            if (pair != null && pair.length() >= 2) {
                val sNum = pair.opt(0) as? Number
                val eNum = pair.opt(1) as? Number
                val s = sNum?.toLong() ?: -1L
                val e = eNum?.toLong() ?: -1L
                if (s >= 0L && e > s) {
                    out.add(LongRange(s, e))
                    continue
                }
            }
            val o = arr.optJSONObject(i)
            if (o != null) {
                val sNum = o.opt("startMs") as? Number
                val eNum = o.opt("endMs") as? Number
                val s = sNum?.toLong() ?: -1L
                val e = eNum?.toLong() ?: -1L
                if (s >= 0L && e > s) {
                    out.add(LongRange(s, e))
                    continue
                }
            }
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "invalid-duck-window",
                    message = "$scope.duckWindows[$i] 格式无效（期望 [startMs, endMs] 或 {startMs, endMs} 且 0 <= startMs < endMs），已忽略。",
                ),
            )
        }
        return out
    }

    internal fun parseRectJson(obj: JSONObject?): StudioTimelineIr.NormalizedRect? {
        if (obj == null) return null
        return StudioTimelineIr.NormalizedRect(
            x = obj.optDouble("x", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            y = obj.optDouble("y", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            w = obj.optDouble("w", obj.optDouble("width", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
            h = obj.optDouble("h", obj.optDouble("height", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
        )
    }

    /**
     * Strips `src`, `poster`, and child `<source>` elements from Media3-managed `<video>` / `<audio>` tags
     * before loading HTML into the offscreen WebView overlay. This prevents Chromium from wasting bandwidth,
     * RAM, and hardware MediaCodec decoder slots decoding media that Media3 already decodes natively,
     * while preserving every DOM node, class, id, and layout box for CSS selectors.
     */
    internal fun stripManagedMediaSrcForOverlay(
        html: String,
        stripVideo: Boolean = true,
        stripAudio: Boolean = true,
    ): String {
        if (!stripVideo && !stripAudio) return html
        val lower = html.lowercase(Locale.US)
        val hasVideoTag = stripVideo && lower.contains("<video")
        val hasAudioTag = stripAudio && lower.contains("<audio")
        if (!hasVideoTag && !hasAudioTag) return html
        val doc = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)
        if (hasVideoTag) {
            for (v in doc.select("video")) {
                val orig = v.attr("src").trim()
                if (orig.isNotEmpty() && !v.hasAttr("data-pi-original-src")) {
                    v.attr("data-pi-original-src", orig)
                }
                v.removeAttr("src")
                v.removeAttr("poster")
                v.removeAttr("autoplay")
                v.attr("preload", "none")
                v.select("source").remove()
            }
        }
        if (hasAudioTag) {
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
        }
        return doc.outerHtml()
    }

    internal data class CssCanvasSize(val width: Int, val height: Int, val hasManualScale: Boolean = false)

    internal fun inferCssCanvasSize(doc: Document, compRoot: Element?): CssCanvasSize? {
        fun extractPxPair(css: String): CssCanvasSize? {
            if (css.isBlank()) return null
            val wMatch = Regex("""(?:^|[;{\s])width\s*:\s*(\d{3,4}(?:\.\d+)?)px\b""", RegexOption.IGNORE_CASE).find(css)
            val hMatch = Regex("""(?:^|[;{\s])height\s*:\s*(\d{3,4}(?:\.\d+)?)px\b""", RegexOption.IGNORE_CASE).find(css)
            val w = wMatch?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: return null
            val h = hMatch?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: return null
            if (w !in 128..4096 || h !in 128..4096) return null
            val scaled = Regex("""transform\s*:[^;]*scale\s*\(""", RegexOption.IGNORE_CASE).containsMatchIn(css)
            return CssCanvasSize(w, h, scaled)
        }
        extractPxPair(compRoot?.attr("style").orEmpty())?.let { return it }
        extractPxPair(doc.body()?.attr("style").orEmpty())?.let { return it }
        val styles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
        if (styles.isBlank()) return null
        val cleaned = styles
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""@(?:media|supports|keyframes|-[a-z]+-keyframes)[^{]*\{(?:[^{}]|\{[^{}]*\})*\}""", RegexOption.IGNORE_CASE), "")
        val compIdSel = compRoot?.id()?.trim()?.takeIf { it.isNotEmpty() }?.let { "#${it.lowercase(Locale.US)}" }
        val stageTargets = buildSet {
            add("#root"); add("#stage"); add(".stage"); add("#composition")
            if (compIdSel != null) add(compIdSel)
        }
        fun classifySelector(rawSel: String): Int {
            val tail = rawSel.trim().split(Regex("""[\s>+~]+""")).lastOrNull()?.lowercase(Locale.US).orEmpty()
            if (tail.isEmpty() || tail.contains("::")) return 0
            val base = tail.substringBefore(':')
            if (base in stageTargets || base.startsWith("[data-composition-id")) return 2
            if (base == "body" || base == "html") return 1
            return 0
        }
        var bestStage: CssCanvasSize? = null
        var bestRoot: CssCanvasSize? = null
        val blockRe = Regex("""([^{}@]+)\{([^{}]*)\}""")
        for (m in blockRe.findAll(cleaned)) {
            val prio = m.groupValues[1].split(',').maxOfOrNull { classifySelector(it) } ?: 0
            if (prio == 0) continue
            val pair = extractPxPair(m.groupValues[2]) ?: continue
            if (prio == 2) bestStage = pair else bestRoot = pair
        }
        return bestStage ?: bestRoot
    }

    internal fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s.isEmpty()) return null
        if (s.contains(':')) {
            val parts = s.split(':')
            if (parts.size == 2) {
                val mins = parts[0].trim().toDoubleOrNull()
                val secs = parts[1].trim().toDoubleOrNull()
                if (mins != null && secs != null && mins.isFinite() && secs.isFinite() && mins >= 0.0 && secs >= 0.0) {
                    return ((mins * 60.0 + secs) * 1000.0).roundToLong()
                }
            } else if (parts.size == 3) {
                val hrs = parts[0].trim().toDoubleOrNull()
                val mins = parts[1].trim().toDoubleOrNull()
                val secs = parts[2].trim().toDoubleOrNull()
                if (hrs != null && mins != null && secs != null && hrs >= 0.0 && mins >= 0.0 && secs >= 0.0) {
                    return ((hrs * 3600.0 + mins * 60.0 + secs) * 1000.0).roundToLong()
                }
            }
            return null
        }
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.roundToLong()
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).roundToLong() }
            s.endsWith("m") -> s.removeSuffix("m").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 60_000.0).roundToLong() }
            else -> s.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).roundToLong() }
        }
    }

    internal fun parsePositiveInt(raw: String?): Int? =
        raw?.trim()?.removeSuffix("px")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()?.takeIf { it > 0 }

    internal fun parseColorArgb(raw: String?, fallback: Int): Int {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return fallback
        if (s.equals("transparent", ignoreCase = true)) return 0x00000000
        if (s.startsWith("#")) {
            val hex = s.removePrefix("#")
            return when (hex.length) {
                3 -> {
                    val r = hex.substring(0, 1).toIntOrNull(16) ?: return fallback
                    val g = hex.substring(1, 2).toIntOrNull(16) ?: return fallback
                    val b = hex.substring(2, 3).toIntOrNull(16) ?: return fallback
                    (0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
                }
                6 -> hex.toLongOrNull(16)?.let { (0xFF000000L or it).toInt() } ?: fallback
                8 -> hex.toLongOrNull(16)?.toInt() ?: fallback
                else -> fallback
            }
        }
        return when (s.lowercase(Locale.US)) {
            "black" -> 0xFF000000.toInt()
            "white" -> 0xFFFFFFFF.toInt()
            "red" -> 0xFFFF0000.toInt()
            "green" -> 0xFF00FF00.toInt()
            "blue" -> 0xFF0000FF.toInt()
            "yellow" -> 0xFFFFFF00.toInt()
            "cyan" -> 0xFF00FFFF.toInt()
            "magenta" -> 0xFFFF00FF.toInt()
            "gray", "grey" -> 0xFF888888.toInt()
            else -> runCatching {
                val parsed = android.graphics.Color.parseColor(s)
                if (parsed == 0) fallback else parsed
            }.getOrDefault(fallback)
        }
    }

    internal fun isImagePath(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") ||
            low.endsWith(".webp") || low.endsWith(".bmp") || low.endsWith(".heic") || low.endsWith(".avif")
    }

    internal fun parseVariables(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!obj.isNull(k)) {
                out[k] = obj.opt(k)?.toString().orEmpty()
            }
        }
        return out
    }

    internal fun isWithinBaseDir(fileCanonical: String, baseCanonical: String): Boolean {
        val cleanBase = baseCanonical.trimEnd(File.separatorChar)
        return fileCanonical == cleanBase || fileCanonical.startsWith(cleanBase + File.separatorChar)
    }

    internal fun inlineLocalAssets(doc: Document, baseDir: File) {
        val baseCanon = runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath)
        for (link in doc.select("link[rel=stylesheet][href]")) {
            val href = link.attr("href").trim()
            if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("//")) continue
            val f = File(baseDir, href)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (isWithinBaseDir(fc, baseCanon) && f.isFile && f.length() <= 512_000L) {
                link.replaceWith(Element("style").text(f.readText(Charsets.UTF_8)))
            }
        }
        for (script in doc.select("script[src]")) {
            val src = script.attr("src").trim()
            if (src.startsWith("http://") || src.startsWith("https://") || src.startsWith("//")) continue
            val f = File(baseDir, src)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (isWithinBaseDir(fc, baseCanon) && f.isFile && f.length() <= 1_024_000L) {
                script.removeAttr("src")
                script.text(f.readText(Charsets.UTF_8))
            }
        }
    }

    internal fun escapeHtmlText(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    internal fun applyVariablesToElement(root: Element?, vars: Map<String, String>) {
        if (root == null || vars.isEmpty()) return
        for (el in root.select("[data-var-text]")) {
            val k = el.attr("data-var-text").trim()
            vars[k]?.let { el.text(it) }
        }
        for (el in root.select("[data-var-src]")) {
            val k = el.attr("data-var-src").trim()
            vars[k]?.let { el.attr("src", it) }
        }
        val html = root.html()
        if (html.contains("{{")) {
            var replaced = html
            for ((k, v) in vars) {
                replaced = replaced.replace("{{$k}}", escapeHtmlText(v))
            }
            if (replaced != html) root.html(replaced)
        }
    }

    internal fun injectVariablesIntoHead(
        doc: Document,
        vars: Map<String, String>,
        declaredSources: Map<String, String> = emptyMap(),
    ) {
        if (vars.isEmpty() && declaredSources.isEmpty()) return
        val cssVars = vars.entries.joinToString("") { (k, v) ->
            val safeKey = k.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeVal = v.replace(Regex("[;{}<>\\r\\n]"), "")
            if (safeKey.isNotEmpty()) "--$safeKey:$safeVal;--hf-$safeKey:$safeVal;" else ""
        }
        val jsonVars = JSONObject(vars).toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val jsonSources = JSONObject(declaredSources).toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val styleTag = if (cssVars.isNotEmpty()) "<style data-pi-vars=\"1\">:root{$cssVars}</style>" else ""
        doc.head().append(
            "$styleTag<script data-pi-vars=\"1\">window.__hyperframesVars=$jsonVars;window.__hfVariables=$jsonVars;window.__hfDeclaredVariableSources=$jsonSources;</script>",
        )
    }
}
