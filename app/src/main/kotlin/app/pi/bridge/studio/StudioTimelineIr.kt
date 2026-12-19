package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pi Media Architecture v4 (Streamlined Media3 + HyperFrames) — Unified Strongly-Typed
 * Intermediate Representation ([TimelineIr]) + HyperFrames HTML compiler + declarative
 * Media3 Timeline JSON parser.
 *
 * Clear separation of responsibilities:
 * - **Media3 hardware pipeline**: lossless passthrough cutting/concat, `<video>` hardware decode
 *   (trim/speed/scale), multi-track `<audio>` mixing (gain/fade/loop/duck), zero-copy WebView OES
 *   overlay, and `MediaCodec` H.264/HEVC encoding.
 * - **HyperFrames (HTML/CSS/SVG/GSAP/Lottie/WebGL + 456 offline components)**: all visual
 *   typography, captions, color looks (CSS filters/blend modes), transitions, cards, and motion.
 */
object StudioTimelineIr {

    enum class RenderTier(val id: String) {
        /** Media3 lossless stream copy / concat / remux (zero re-encode). */
        TIER_0_PASSTHROUGH("tier0_passthrough"),
        /** Media3 hardware `<video>` decode + audio mix + optional single-paint static HTML texture + MediaCodec encode. */
        TIER_1_MEDIA3_HARDWARE("tier1_media3_hardware"),
        /** Media3 hardware `<video>` decode + audio mix + deterministic zero-copy WebView OES HyperFrames overlay + MediaCodec encode. */
        TIER_2_HYPERFRAMES_OES("tier2_hyperframes_oes"),
    }

    data class NormalizedRect(
        val x: Float = 0f,
        val y: Float = 0f,
        val w: Float = 1f,
        val h: Float = 1f,
    ) {
        fun isFullFrame(): Boolean =
            abs(x) < 0.002f && abs(y) < 0.002f && abs(w - 1f) < 0.002f && abs(h - 1f) < 0.002f

        fun toJson(): JSONObject = JSONObject()
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("w", w.toDouble())
            .put("h", h.toDouble())
    }

    enum class VideoObjectFit(val id: String) {
        CONTAIN("contain"),
        COVER("cover"),
        FILL("fill"),
    }

    data class VideoStyleIr(
        val objectFit: VideoObjectFit = VideoObjectFit.CONTAIN,
        val objectPositionX: Float = 0.5f,
        val objectPositionY: Float = 0.5f,
        val translateXNorm: Float = 0f,
        val translateYNorm: Float = 0f,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotateDeg: Float = 0f,
        val opacity: Float = 1f,
        val borderRadiusPx: Float = 0f,
        val brightness: Float = 1f,
        val contrast: Float = 1f,
        val saturate: Float = 1f,
        val grayscale: Float = 0f,
        val sepia: Float = 0f,
        val hasDynamicAnimation: Boolean = false,
    ) {
        fun hasTransform(): Boolean =
            abs(translateXNorm) > 0.0005f ||
                abs(translateYNorm) > 0.0005f ||
                abs(scaleX - 1f) > 0.001f ||
                abs(scaleY - 1f) > 0.001f ||
                abs(rotateDeg) > 0.05f

        fun hasFilter(): Boolean =
            abs(brightness - 1f) > 0.002f ||
                abs(contrast - 1f) > 0.002f ||
                abs(saturate - 1f) > 0.002f ||
                grayscale > 0.002f ||
                sepia > 0.002f

        fun isIdentity(): Boolean =
            objectFit == VideoObjectFit.CONTAIN &&
                abs(objectPositionX - 0.5f) < 0.002f &&
                abs(objectPositionY - 0.5f) < 0.002f &&
                !hasTransform() &&
                abs(opacity - 1f) < 0.002f &&
                borderRadiusPx <= 0.25f &&
                !hasFilter() &&
                !hasDynamicAnimation
    }

    data class VideoClipIr(
        val id: String,
        val src: String,
        val isImage: Boolean = false,
        val timelineStartMs: Long = 0L,
        val hasExplicitTimelineStart: Boolean = false,
        val inMs: Long = 0L,
        val outMs: Long? = null,
        val durationMs: Long? = null,
        val hasExplicitDuration: Boolean = false,
        val speed: Float = 1f,
        val hasAudio: Boolean = true,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val rect: NormalizedRect? = null,
        val zIndex: Int = 0,
        val style: VideoStyleIr = VideoStyleIr(),
    )

    data class AudioTrackIr(
        val id: String,
        val src: String,
        val timelineStartMs: Long = 0L,
        val inMs: Long = 0L,
        val outMs: Long? = null,
        val durationMs: Long? = null,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val loop: Boolean = false,
        val autoDuck: Boolean = false,
        val duckDb: Double = -14.0,
        val duckWindowsMs: List<LongRange> = emptyList(),
    )

    data class SceneSlotIr(
        val id: String,
        val startMs: Long,
        val durationMs: Long,
    )

    data class LintIssue(
        val severity: String,
        val rule: String,
        val message: String,
        val fix: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("severity", severity)
            .put("rule", rule)
            .put("message", message)
            .apply { if (fix.isNotBlank()) put("fix", fix) }
    }

    data class TimelineIr(
        val compositionId: String = "root",
        val width: Int = 1080,
        val height: Int = 1920,
        val authoredWidth: Int = 1080,
        val authoredHeight: Int = 1920,
        val fps: Int = 30,
        val durationMs: Long = 3000L,
        val container: String = "mp4",
        val hasExplicitContainer: Boolean = false,
        val videoMime: String? = null,
        val audioMime: String? = null,
        val quality: String = "balanced",
        val bitrate: Int = 0,
        val audioBitrate: Int = 0,
        val targetSizeMb: Double? = null,
        val backgroundColorArgb: Int = 0xFF000000.toInt(),
        val videoClips: List<VideoClipIr> = emptyList(),
        val audioTracks: List<AudioTrackIr> = emptyList(),
        val assembledHtml: String? = null,
        val hasHtmlGraphics: Boolean = false,
        val htmlIsStaticPromotable: Boolean = false,
        val staticHtmlFadeInMs: Long = 0L,
        val staticHtmlFadeOutMs: Long = 0L,
        val sceneSlots: List<SceneSlotIr> = emptyList(),
        val variables: Map<String, String> = emptyMap(),
        val issues: List<LintIssue> = emptyList(),
        val sourceKind: String = "timeline",
        val hasExplicitSize: Boolean = false,
    ) {
        fun hasBlockingErrors(): Boolean = issues.any { it.severity == "error" }

        fun contentFingerprint(): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun feed(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
            feed("$compositionId|$width|$height|$fps|$durationMs|$container|$videoMime|$audioMime|$quality|$bitrate|$audioBitrate|$targetSizeMb|$backgroundColorArgb|$hasHtmlGraphics|$htmlIsStaticPromotable|$staticHtmlFadeInMs|$staticHtmlFadeOutMs|")
            for (c in videoClips) {
                feed("V:${c.id}:${c.src}:${c.isImage}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.hasAudio}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.rect}:${c.zIndex}:${c.style}|")
            }
            for (a in audioTracks) {
                feed("A:${a.id}:${a.src}:${a.timelineStartMs}:${a.inMs}:${a.outMs}:${a.durationMs}:${a.volume}:${a.fadeInMs}:${a.fadeOutMs}:${a.loop}:${a.autoDuck}:${a.duckDb}:${a.duckWindowsMs}|")
            }
            assembledHtml?.let {
                feed("H:${it.length}:")
                md.update(it.toByteArray(Charsets.UTF_8))
                feed("|")
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(24)
        }
    }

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
        )
        return dynamicSignals.none { low.contains(it) }
    }

    // ----------------------------------------- HyperFrames HTML Compiler ----

    /**
     * Compiles a HyperFrames HTML document into [TimelineIr].
     * Extracts `<video>` clips for Media3 hardware decoding and `<audio>` tracks for Media3 mixing,
     * while routing all HTML/CSS/SVG/GSAP/Lottie/WebGL visuals through the zero-copy WebView OES layer.
     */
    fun compileHyperFramesHtml(
        html: String,
        baseDir: File? = null,
        overrides: JSONObject? = null,
    ): TimelineIr {
        val doc: Document = Jsoup.parse(html)
        val issues = ArrayList<LintIssue>()
        val vars = parseVariables(overrides?.optJSONObject("variables") ?: overrides?.optJSONObject("vars"))

        // Inline relative <script src> and <link rel="stylesheet"> if baseDir exists
        if (baseDir != null) {
            inlineLocalAssets(doc, baseDir)
        }
        val authoredHtmlForStaticCheck = doc.outerHtml()
        if (vars.isNotEmpty()) {
            applyVariablesToElement(doc.body(), vars)
            injectVariablesIntoHead(doc, vars)
        }

        val outObjEarly = overrides?.optJSONObject("output")
        val compRoot = doc.selectFirst("[data-composition-id]") ?: doc.body()
        val compId = compRoot?.attr("data-composition-id")?.ifBlank { "root" } ?: "root"
        val authoredW = parsePositiveInt(compRoot?.attr("data-width"))
            ?: parsePositiveInt(optNonNullString(overrides, "width")) ?: 1080
        val authoredH = parsePositiveInt(compRoot?.attr("data-height"))
            ?: parsePositiveInt(optNonNullString(overrides, "height")) ?: 1920
        val outW = alignEven(
            outObjEarly?.optInt("width", 0)?.takeIf { it > 0 }
                ?: overrides?.optInt("width", 0)?.takeIf { it > 0 }
                ?: authoredW,
        )
        val outH = alignEven(
            outObjEarly?.optInt("height", 0)?.takeIf { it > 0 }
                ?: overrides?.optInt("height", 0)?.takeIf { it > 0 }
                ?: authoredH,
        )
        if (authoredW != outW || authoredH != outH) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "dimension-mismatch",
                    message = "HTML 设计尺寸 ${authoredW}x${authoredH} 与输出尺寸 ${outW}x${outH} 不一致（渲染时将自动缩放适配）。",
                    fix = "建议将输出 width/height 与 data-width/data-height 保持一致或同比例缩放。",
                ),
            )
        }
        val fps = (outObjEarly?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: parsePositiveInt(compRoot?.attr("data-fps"))
            ?: 30).coerceIn(1, 120)

        var declaredDurMs = parseDurationMs(compRoot?.attr("data-duration")) ?: 0L

        // Scene / clip slots
        val sceneSlots = ArrayList<SceneSlotIr>()
        var sceneCursor = 0L
        for (el in doc.select("[data-scene-id],[data-clip-id],.clip[data-start]")) {
            if (el == compRoot) continue
            val sid = el.attr("data-scene-id")
                .ifBlank { el.attr("data-clip-id") }
                .ifBlank { el.id() }
                .ifBlank { "scene_${sceneSlots.size}" }
            val startMs = parseDurationMs(el.attr("data-start")) ?: sceneCursor
            val durMs = parseDurationMs(el.attr("data-duration")) ?: 3000L
            sceneSlots.add(SceneSlotIr(sid, startMs, durMs))
            sceneCursor = max(sceneCursor, startMs + durMs)
        }

        // Extract <video> elements for Media3 hardware decode (supports parent .clip inheritance + full CSS/GPU style)
        val combinedStylesheetCss = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
        val combinedScriptsText = doc.select("script:not([data-pi-vars=1])").joinToString("\n") { it.data() }
        val videoClips = ArrayList<VideoClipIr>()
        for ((idx, el) in doc.select("video").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) {
                issues.add(LintIssue("warning", "empty-video-src", "第 ${idx + 1} 个 <video> 缺少 src 属性。"))
                continue
            }
            val parentClip = el.parents().firstOrNull { p ->
                p != compRoot && (p.hasClass("clip") || p.hasAttr("data-clip-id") || p.hasAttr("data-scene-id"))
            }
            fun attrOrParent(vararg names: String): String? {
                for (name in names) {
                    val v = el.attr(name).trim()
                    if (v.isNotEmpty()) return v
                }
                if (parentClip != null) {
                    for (name in names) {
                        val v = parentClip.attr(name).trim()
                        if (v.isNotEmpty()) return v
                    }
                }
                return null
            }
            val rawStart = attrOrParent("data-start")
            val startMs = parseDurationMs(rawStart) ?: 0L
            val speed = (el.attr("data-speed").ifBlank { el.attr("data-playback-rate") }).toFloatOrNull()?.coerceIn(0.25f, 8f) ?: 1f
            val inMs = parseDurationMs(attrOrParent("data-in", "in", "data-media-start", "data-trim-start", "data-source-start", "data-src-start")) ?: 0L
            val rawOutMs = parseDurationMs(attrOrParent("data-out", "out", "data-trim-end", "data-source-end", "data-src-end"))
            val rawDurMs = parseDurationMs(attrOrParent("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + (it * speed.toDouble()).roundToLong().coerceAtLeast(1L) }
            val durMs = rawDurMs ?: rawOutMs?.let { ((it - inMs).coerceAtLeast(0L) / speed.toDouble()).roundToLong() }
            val muted = el.hasAttr("muted") || el.attr("data-muted") == "true" || el.attr("data-has-audio") == "false"
            val rawVolAttr = el.attr("data-volume").trim()
            if (rawVolAttr.isNotEmpty()) {
                val parsedVol = rawVolAttr.toFloatOrNull()
                if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "media-invalid-data-volume",
                            message = "<video id=\"${el.id().ifBlank { "video_$idx" }}\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                            fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.8 或 1.0）。",
                        ),
                    )
                }
            }
            val vol = rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val zIdx = el.attr("data-z").toIntOrNull() ?: 0
            val (rect, videoStyle, unsupportedCssProps) = parseVideoCssStyleAndRect(
                el = el,
                compRoot = compRoot,
                stylesheetsCss = combinedStylesheetCss,
                scriptsText = combinedScriptsText,
                authoredW = authoredW,
                authoredH = authoredH,
            )
            if (unsupportedCssProps.isNotEmpty()) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "video-unsupported-css-effect",
                        message = "<video id=\"${el.id().ifBlank { "video_$idx" }}\"> 使用了 Media3 GPU 着色器暂未直接执行的 CSS 属性：${unsupportedCssProps.joinToString(", ")}（object-fit / rect / transform / opacity / border-radius / brightness / contrast / saturate / grayscale / sepia 已由硬件 GPU 原生支持）。",
                        fix = "建议改用 border-radius、opacity、transform 或标准滤镜，或把复杂遮罩放到独立 HTML 叠加层元素上。",
                    ),
                )
            }
            videoClips.add(
                VideoClipIr(
                    id = el.id().ifBlank { "video_$idx" },
                    src = src,
                    isImage = false,
                    timelineStartMs = startMs,
                    hasExplicitTimelineStart = rawStart != null,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    hasExplicitDuration = rawDurMs != null,
                    speed = speed,
                    hasAudio = !muted,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    rect = rect,
                    zIndex = zIdx,
                    style = videoStyle,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Extract <audio> elements for Media3 hardware audio mixing
        val audioTracks = ArrayList<AudioTrackIr>()
        for ((idx, el) in doc.select("audio").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) continue
            val startMs = parseDurationMs(el.attr("data-start")) ?: 0L
            val inMs = parseDurationMs(el.attr("data-in").ifBlank { el.attr("data-media-start") }) ?: 0L
            val rawOutMs = parseDurationMs(el.attr("data-out"))
            val rawDurMs = parseDurationMs(el.attr("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + it }
            val durMs = rawDurMs ?: rawOutMs?.let { (it - inMs).coerceAtLeast(0L) }
            val rawVolAttr = el.attr("data-volume").trim()
            if (rawVolAttr.isNotEmpty()) {
                val parsedVol = rawVolAttr.toFloatOrNull()
                if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "media-invalid-data-volume",
                            message = "<audio id=\"${el.id().ifBlank { "audio_$idx" }}\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                            fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.35 或 1.0）。",
                        ),
                    )
                }
            }
            val vol = rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val loop = el.hasAttr("loop") || el.attr("data-loop") == "true"
            val autoDuck = el.attr("data-auto-duck") == "true"
            val duckDb = el.attr("data-duck-db").toDoubleOrNull()?.coerceIn(-36.0, 0.0) ?: -14.0
            audioTracks.add(
                AudioTrackIr(
                    id = el.id().ifBlank { "audio_$idx" },
                    src = src,
                    timelineStartMs = startMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    loop = loop,
                    autoDuck = autoDuck,
                    duckDb = duckDb,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Optional override audioTracks
        overrides?.optJSONArray("audioTracks")?.let { arr ->
            audioTracks.addAll(parseAudioTracksJson(arr, issues))
        }
        warnDeprecatedVisualFields(overrides, issues)
        if (compRoot?.hasAttr("data-grade") == true || compRoot?.hasAttr("data-color-grading") == true) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "已移除手搓 GL 调色预设（data-grade / data-color-grading）；请在 HyperFrames HTML 中使用标准 CSS filter / mix-blend-mode 或 SVG 滤镜实现视觉风格。",
                ),
            )
        }

        // Warn when external network scripts are referenced (mobile offline/slow CDN reliability)
        val externalScripts = doc.select("script[src]").mapNotNull { s ->
            val src = s.attr("src").trim()
            if (src.startsWith("http://", ignoreCase = true) || src.startsWith("https://", ignoreCase = true)) src else null
        }
        if (externalScripts.isNotEmpty()) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "network-external-script",
                    message = "检测到外网脚本依赖（${externalScripts.first()}），离线或弱网环境下可能拖慢或卡住首帧渲染。",
                    fix = "建议将脚本下载到工程本地并通过相对路径引入，或使用离线 pimedia catalog 组件。",
                ),
            )
        }

        // Determine if there are real HTML graphics beyond bare <video>/<audio> tags and empty wrapper divs
        val clone = doc.body()?.clone()
        clone?.select("video,audio,source,script,style")?.remove()
        val hasStylesheet = doc.select("style:not([data-pi-vars=1]),link[rel=stylesheet]").isNotEmpty()
        val hasVisualNonEmptyElements = clone != null && (
            clone.text().isNotBlank() ||
                clone.select("svg,canvas,img,hr,input,button,table").isNotEmpty() ||
                clone.select("*").any { el ->
                    el != clone &&
                        (el.attr("style").isNotBlank() || (hasStylesheet && !el.hasAttr("data-composition-id")))
                }
            )
        val hasHtmlGraphics = hasVisualNonEmptyElements || videoClips.isEmpty()

        // Warn when <video> coexists with an explicit opaque root/body background so authors understand Tier 2 transparency
        if (videoClips.isNotEmpty() && hasHtmlGraphics) {
            val combinedStyles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
            val rootStyle = compRoot?.attr("style").orEmpty()
            val bodyStyle = doc.body()?.attr("style").orEmpty()
            val explicitOpaqueBg = (
                Regex("""background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))[^;}\n]+""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(rootStyle) ||
                    Regex("""background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))[^;}\n]+""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(bodyStyle) ||
                    Regex("""(?:html|body|#root|\[data-composition-id[^\]]*\])[^{]*\{[^}]*background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(combinedStyles)
                )
            if (explicitOpaqueBg) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "video-with-opaque-root-bg",
                        message = "检测到带 <video> 的合成设置了非透明的根背景色（渲染时引擎已自动透明化 html/body/视频祖先容器，避免遮黑底层视频）。",
                        fix = "建议显式为 html、body 及 [data-composition-id] 设置 background: transparent，把遮罩/字幕底色放在独立叠加层元素上。",
                    ),
                )
            }
        }

        val assembled = doc.outerHtml()
        val staticPromotable = hasHtmlGraphics && isHtmlStaticPromotable(authoredHtmlForStaticCheck)

        val outObj = overrides?.optJSONObject("output")
        val explicitOverrideDurMs = (optPositiveLong(outObj, "durationMs")
            ?: optPositiveLong(overrides, "durationMs"))
        val finalDurationMs = explicitOverrideDurMs
            ?: max(declaredDurMs, sceneCursor).let { if (it <= 0L) 5000L else it }

        val rawContainer = optNonNullString(outObj, "container") ?: optNonNullString(overrides, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (optNonNullString(outObj, "quality") ?: optNonNullString(overrides, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (optNonNullString(outObj, "videoMime") ?: optNonNullString(overrides, "videoMime")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (optNonNullString(outObj, "audioMime") ?: optNonNullString(overrides, "audioMime")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        return TimelineIr(
            compositionId = compId,
            width = outW,
            height = outH,
            authoredWidth = authoredW,
            authoredHeight = authoredH,
            fps = fps,
            durationMs = finalDurationMs,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = optPositiveInt(outObj, "bitrate") ?: optPositiveInt(overrides, "bitrate") ?: 0,
            audioBitrate = optPositiveInt(outObj, "audioBitrate") ?: optPositiveInt(overrides, "audioBitrate") ?: 0,
            targetSizeMb = optPositiveDouble(outObj, "targetSizeMb") ?: optPositiveDouble(overrides, "targetSizeMb"),
            backgroundColorArgb = parseColorArgb(compRoot?.attr("data-bg"), 0xFF000000.toInt()),
            videoClips = videoClips,
            audioTracks = audioTracks,
            assembledHtml = assembled,
            hasHtmlGraphics = hasHtmlGraphics,
            htmlIsStaticPromotable = staticPromotable,
            staticHtmlFadeInMs = parseDurationMs(compRoot?.attr("data-fade-in")) ?: 0L,
            staticHtmlFadeOutMs = parseDurationMs(compRoot?.attr("data-fade-out")) ?: 0L,
            sceneSlots = sceneSlots,
            variables = vars,
            issues = issues,
            sourceKind = "hyperframes_html",
            hasExplicitSize = true,
        )
    }

    // ----------------------------------------- Declarative Media3 Timeline JSON Parser ----

    /**
     * Parses a pure Media3 hardware timeline JSON (lossless cut/concat, trim, speed, scale,
     * and multi-track audio mixing). Complex visual overlays, subtitles, transitions, Lottie,
     * and grading belong in HyperFrames HTML.
     */
    fun parseTimelineJson(spec: JSONObject): TimelineIr {
        val issues = ArrayList<LintIssue>()
        val outObj = spec.optJSONObject("output")
        val hasExplicitSize = (outObj?.optInt("width", 0)?.let { it > 0 } == true) ||
            (outObj?.optInt("height", 0)?.let { it > 0 } == true) ||
            (spec.optInt("width", 0) > 0) ||
            (spec.optInt("height", 0) > 0)
        val width = alignEven(
            (outObj?.optInt("width", 0)?.takeIf { it > 0 }
                ?: spec.optInt("width", 0).takeIf { it > 0 }
                ?: 1080),
        )
        val height = alignEven(
            (outObj?.optInt("height", 0)?.takeIf { it > 0 }
                ?: spec.optInt("height", 0).takeIf { it > 0 }
                ?: 1920),
        )
        val fps = (outObj?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: spec.optInt("fps", 0).takeIf { it > 0 }
            ?: 30).coerceIn(1, 120)

        warnDeprecatedVisualFields(spec, issues)

        val videoClips = ArrayList<VideoClipIr>()
        val clipsArr = spec.optJSONArray("videoClips")
            ?: spec.optJSONArray("clips")
            ?: spec.optJSONArray("video")
        var cursorMs = 0L
        if (clipsArr != null) {
            for (i in 0 until clipsArr.length()) {
                val obj = clipsArr.optJSONObject(i) ?: continue
                val src = (optNonNullString(obj, "src")
                    ?: optNonNullString(obj, "path")
                    ?: optNonNullString(obj, "source")).orEmpty().trim()
                if (src.isEmpty()) {
                    issues.add(LintIssue("error", "missing-clip-src", "clips[$i] 缺少 src/path/source。"))
                    continue
                }
                if (obj.has("transition") || obj.has("colorGrade")) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "use-hyperframes-for-visual-effects",
                            message = "clips[$i] 中的 transition/colorGrade 已交由 HyperFrames HTML/CSS/SVG 实现，Media3 时间线仅执行硬解码拼接与音频混音。",
                        ),
                    )
                }
                val isImage = obj.optBoolean("isImage", false) || isImagePath(src)
                val speed = obj.optDouble("speed", 1.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.25f, 8f) ?: 1f

                val hasExplicitTimelineKey = (obj.has("timelineStartMs") && !obj.isNull("timelineStartMs")) ||
                    (obj.has("offsetMs") && !obj.isNull("offsetMs"))
                val hasExplicitInKey = (obj.has("inMs") && !obj.isNull("inMs")) ||
                    (obj.has("trimStartMs") && !obj.isNull("trimStartMs"))
                val hasTrimEndKey = (obj.has("outMs") && !obj.isNull("outMs")) ||
                    (obj.has("trimEndMs") && !obj.isNull("trimEndMs")) ||
                    (obj.has("endMs") && !obj.isNull("endMs"))
                val hasStartMs = obj.has("startMs") && !obj.isNull("startMs")
                val startMsIsTimelinePlacement = hasStartMs && i > 0 && !hasTrimEndKey && !hasExplicitTimelineKey && !hasExplicitInKey

                val inMs = when {
                    obj.has("inMs") && !obj.isNull("inMs") -> obj.optLong("inMs", 0L)
                    obj.has("trimStartMs") && !obj.isNull("trimStartMs") -> obj.optLong("trimStartMs", 0L)
                    hasStartMs && !startMsIsTimelinePlacement -> obj.optLong("startMs", 0L)
                    else -> 0L
                }.coerceAtLeast(0L)

                val rawOutMs: Long? = when {
                    obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", -1L)
                    obj.has("trimEndMs") && !obj.isNull("trimEndMs") -> obj.optLong("trimEndMs", -1L)
                    obj.has("endMs") && !obj.isNull("endMs") -> obj.optLong("endMs", -1L)
                    else -> null
                }
                if (rawOutMs != null && rawOutMs <= inMs) {
                    issues.add(
                        LintIssue(
                            severity = "error",
                            rule = "invalid-trim-range",
                            message = "clips[$i] 的裁切区间无效：startMs/inMs($inMs) >= endMs/outMs($rawOutMs)。",
                        ),
                    )
                }
                val explicitDurMs = optPositiveLong(obj, "durationMs")
                val outMs: Long? = when {
                    rawOutMs != null && rawOutMs > inMs -> rawOutMs
                    !isImage && explicitDurMs != null -> inMs + (explicitDurMs * speed).roundToLong().coerceAtLeast(1L)
                    else -> null
                }
                val durMs: Long? = when {
                    explicitDurMs != null -> explicitDurMs
                    outMs != null -> ((outMs - inMs) / speed).roundToLong().coerceAtLeast(1L)
                    isImage -> 3000L
                    else -> null
                }

                val hasExplicitTimelineStart = hasExplicitTimelineKey || startMsIsTimelinePlacement
                val timelineStartMs = when {
                    obj.has("timelineStartMs") && !obj.isNull("timelineStartMs") -> obj.optLong("timelineStartMs", cursorMs)
                    obj.has("offsetMs") && !obj.isNull("offsetMs") -> obj.optLong("offsetMs", cursorMs)
                    startMsIsTimelinePlacement -> obj.optLong("startMs", cursorMs)
                    else -> cursorMs
                }.coerceAtLeast(0L)

                val vol = when {
                    obj.has("gain") && !obj.isNull("gain") -> obj.optDouble("gain", 1.0)
                    else -> obj.optDouble("volume", 1.0)
                }.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 4f) ?: 1f
                val muted = obj.optBoolean("muted", false) || obj.optBoolean("muteAudio", false)

                val clip = VideoClipIr(
                    id = optNonNullString(obj, "id") ?: "clip_$i",
                    src = src,
                    isImage = isImage,
                    timelineStartMs = timelineStartMs,
                    hasExplicitTimelineStart = hasExplicitTimelineStart,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    hasExplicitDuration = explicitDurMs != null,
                    speed = speed,
                    hasAudio = !muted && obj.optBoolean("hasAudio", !isImage),
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    rect = parseRectJson(obj.optJSONObject("rect")),
                    zIndex = obj.optInt("zIndex", 0),
                    style = parseVideoStyleJson(obj, width, height),
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }
        }

        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"), issues)

        val explicitDur = optPositiveLong(outObj, "durationMs") ?: optPositiveLong(spec, "durationMs")
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val finalDur = when {
            explicitDur != null -> explicitDur
            videoClips.isNotEmpty() -> cursorMs.coerceAtLeast(100L)
            else -> if (audioEnd > 0L) audioEnd else 3000L
        }

        if (videoClips.isEmpty() && audioTracks.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨或 HyperFrames HTML 工程。"))
        }

        val rawContainer = optNonNullString(outObj, "container") ?: optNonNullString(spec, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (optNonNullString(outObj, "quality") ?: optNonNullString(spec, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (optNonNullString(outObj, "videoMime") ?: optNonNullString(spec, "videoMime")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (optNonNullString(outObj, "audioMime") ?: optNonNullString(spec, "audioMime")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        return TimelineIr(
            compositionId = optNonNullString(spec, "compositionId") ?: "timeline",
            width = width,
            height = height,
            authoredWidth = width,
            authoredHeight = height,
            fps = fps,
            durationMs = finalDur,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = optPositiveInt(outObj, "bitrate") ?: optPositiveInt(spec, "bitrate") ?: 0,
            audioBitrate = optPositiveInt(outObj, "audioBitrate") ?: optPositiveInt(spec, "audioBitrate") ?: 0,
            targetSizeMb = optPositiveDouble(outObj, "targetSizeMb") ?: optPositiveDouble(spec, "targetSizeMb"),
            backgroundColorArgb = parseColorArgb(optNonNullString(spec, "backgroundColor"), 0xFF000000.toInt()),
            videoClips = videoClips,
            audioTracks = audioTracks,
            assembledHtml = null,
            hasHtmlGraphics = false,
            htmlIsStaticPromotable = false,
            issues = issues,
            sourceKind = "timeline",
            hasExplicitSize = hasExplicitSize,
        )
    }

    // ----------------------------------------- Internal Parsing Helpers ----

    private fun warnDeprecatedVisualFields(spec: JSONObject?, issues: MutableList<LintIssue>) {
        if (spec == null) return
        val found = ArrayList<String>()
        if (spec.has("colorGrade") || spec.has("globalColorGrade")) found.add("colorGrade")
        if (spec.has("subtitles")) found.add("subtitles")
        if (spec.has("lottieOverlays") || spec.has("lottie") || spec.has("lottieLayers")) found.add("lottieOverlays")
        if (found.isNotEmpty()) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "字段 ${found.joinToString(", ")} 不再由 Media3 手搓着色器/Canvas 渲染；请改用 HyperFrames HTML/CSS/SVG（内置 456 个组件与 13 套字幕皮肤）渲染复杂视觉与动效。",
                    fix = "通过 pimedia catalog 搜索对应字幕/Lottie/动效组件并在 index.html 中使用。",
                ),
            )
        }
    }

    private fun optNonNullString(obj: JSONObject?, key: String): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    private fun optPositiveInt(obj: JSONObject?, key: String): Int? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optInt(key, 0).takeIf { it > 0 }
    }

    private fun optPositiveLong(obj: JSONObject?, key: String): Long? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optLong(key, 0L).takeIf { it > 0L }
    }

    private fun optPositiveDouble(obj: JSONObject?, key: String): Double? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optDouble(key, Double.NaN).takeIf { it.isFinite() && it > 0.0 }
    }

    private fun parseAudioTracksJson(arr: JSONArray?, issues: MutableList<LintIssue>): List<AudioTrackIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioTrackIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = (optNonNullString(obj, "src")
                ?: optNonNullString(obj, "path")
                ?: optNonNullString(obj, "source")).orEmpty().trim()
            if (src.isEmpty()) continue
            val hasExplicitTimelineStart = obj.has("timelineStartMs") && !obj.isNull("timelineStartMs")
            val hasEnd = (obj.has("endMs") && !obj.isNull("endMs")) ||
                (obj.has("outMs") && !obj.isNull("outMs")) ||
                (obj.has("trimEndMs") && !obj.isNull("trimEndMs"))
            val inMs = when {
                obj.has("inMs") && !obj.isNull("inMs") -> obj.optLong("inMs", 0L)
                obj.has("trimStartMs") && !obj.isNull("trimStartMs") -> obj.optLong("trimStartMs", 0L)
                (hasExplicitTimelineStart || hasEnd) && obj.has("startMs") && !obj.isNull("startMs") -> obj.optLong("startMs", 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            val rawOutMs: Long? = when {
                obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", -1L)
                obj.has("trimEndMs") && !obj.isNull("trimEndMs") -> obj.optLong("trimEndMs", -1L)
                obj.has("endMs") && !obj.isNull("endMs") -> obj.optLong("endMs", -1L)
                else -> null
            }
            if (rawOutMs != null && rawOutMs <= inMs) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "invalid-audio-trim-range",
                        message = "audioTracks[$i] 的区间无效：inMs/startMs($inMs) >= outMs/endMs($rawOutMs)。",
                    ),
                )
            }
            val explicitDur = optPositiveLong(obj, "durationMs")
            val outMs = when {
                rawOutMs != null && rawOutMs > inMs -> rawOutMs
                explicitDur != null -> inMs + explicitDur
                else -> null
            }
            val durMs = explicitDur ?: outMs?.let { (it - inMs).coerceAtLeast(1L) }
            val timelineStartMs = when {
                hasExplicitTimelineStart -> obj.optLong("timelineStartMs", 0L)
                !hasEnd && obj.has("startMs") && !obj.isNull("startMs") -> obj.optLong("startMs", 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            val vol = when {
                obj.has("gain") && !obj.isNull("gain") -> obj.optDouble("gain", 1.0)
                else -> obj.optDouble("volume", 1.0)
            }.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 4f) ?: 1f
            val duckWindows = parseDuckWindows(obj.optJSONArray("duckWindows"), i, issues)
            out.add(
                AudioTrackIr(
                    id = optNonNullString(obj, "id") ?: "audio_$i",
                    src = src,
                    timelineStartMs = timelineStartMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    loop = obj.optBoolean("loop", false),
                    autoDuck = obj.optBoolean("autoDuck", false) || duckWindows.isNotEmpty(),
                    duckDb = obj.optDouble("duckDb", -14.0).takeIf { it.isFinite() }?.coerceIn(-36.0, 0.0) ?: -14.0,
                    duckWindowsMs = duckWindows,
                ),
            )
        }
        return out
    }

    private fun parseDuckWindows(
        arr: JSONArray?,
        trackIndex: Int,
        issues: MutableList<LintIssue>,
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
                LintIssue(
                    severity = "warning",
                    rule = "invalid-duck-window",
                    message = "audioTracks[$trackIndex].duckWindows[$i] 格式无效（期望 [startMs, endMs] 或 {startMs, endMs} 且 0 <= startMs < endMs），已忽略。",
                ),
            )
        }
        return out
    }

    private fun parseRectJson(obj: JSONObject?): NormalizedRect? {
        if (obj == null) return null
        return NormalizedRect(
            x = obj.optDouble("x", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            y = obj.optDouble("y", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            w = obj.optDouble("w", obj.optDouble("width", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
            h = obj.optDouble("h", obj.optDouble("height", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
        )
    }

    private fun parseVideoStyleJson(obj: JSONObject, canvasW: Int, canvasH: Int): VideoStyleIr {
        val styleObj = obj.optJSONObject("style")
        val rawFit = (optNonNullString(obj, "objectFit") ?: optNonNullString(styleObj, "objectFit")).orEmpty().lowercase(Locale.US)
        val fit = when (rawFit) {
            "cover" -> VideoObjectFit.COVER
            "fill", "stretch" -> VideoObjectFit.FILL
            else -> VideoObjectFit.CONTAIN
        }
        val posStr = optNonNullString(obj, "objectPosition") ?: optNonNullString(styleObj, "objectPosition")
        val (posX, posY) = parseObjectPosition(posStr)
        val rawTransformCss = optNonNullString(obj, "transform") ?: optNonNullString(styleObj, "transform")
        var (tx, ty, sx, sy, rot) = parseCssTransform(rawTransformCss, canvasW, canvasH)
        val explicitScale = obj.optDouble("scale", Double.NaN).takeIf { it.isFinite() && it > 0.0 }?.toFloat()
            ?: styleObj?.optDouble("scale", Double.NaN)?.takeIf { it.isFinite() && it > 0.0 }?.toFloat()
        if (explicitScale != null) {
            sx *= explicitScale
            sy *= explicitScale
        }
        obj.optDouble("scaleX", Double.NaN).takeIf { it.isFinite() && it != 0.0 }?.toFloat()?.let { sx = it }
        obj.optDouble("scaleY", Double.NaN).takeIf { it.isFinite() && it != 0.0 }?.toFloat()?.let { sy = it }
        obj.optDouble("translateX", Double.NaN).takeIf { it.isFinite() }?.toFloat()?.let { tx += it }
        obj.optDouble("translateY", Double.NaN).takeIf { it.isFinite() }?.toFloat()?.let { ty += it }
        obj.optDouble("rotate", obj.optDouble("rotation", Double.NaN)).takeIf { it.isFinite() }?.toFloat()?.let { rot += it }
        val opacity = (obj.optDouble("opacity", styleObj?.optDouble("opacity", 1.0) ?: 1.0))
            .takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 1f
        val borderRadiusPx = (obj.optDouble("borderRadius", styleObj?.optDouble("borderRadius", 0.0) ?: 0.0))
            .takeIf { it.isFinite() }?.toFloat()?.coerceAtLeast(0f) ?: 0f
        val filterStr = optNonNullString(obj, "filter") ?: optNonNullString(styleObj, "filter")
        val (br, co, sa, gr, se, _) = parseCssFilter(filterStr)
        return VideoStyleIr(
            objectFit = fit,
            objectPositionX = posX,
            objectPositionY = posY,
            translateXNorm = tx,
            translateYNorm = ty,
            scaleX = sx,
            scaleY = sy,
            rotateDeg = rot,
            opacity = opacity,
            borderRadiusPx = borderRadiusPx,
            brightness = br,
            contrast = co,
            saturate = sa,
            grayscale = gr,
            sepia = se,
        )
    }

    private data class ParsedTransform(
        val txNorm: Float = 0f,
        val tyNorm: Float = 0f,
        val sx: Float = 1f,
        val sy: Float = 1f,
        val rotateDeg: Float = 0f,
    )

    private data class ParsedFilter(
        val brightness: Float = 1f,
        val contrast: Float = 1f,
        val saturate: Float = 1f,
        val grayscale: Float = 0f,
        val sepia: Float = 0f,
        val unsupported: List<String> = emptyList(),
    )

    private val CSS_RULE_REGEX = Regex("""([^{}@]+)\{([^{}]*)\}""")
    private val CSS_COMMENT_REGEX = Regex("""/\*[\s\S]*?\*/""")

    private fun extractCssDeclarationsForElement(
        el: Element,
        stylesheetsCss: String,
    ): LinkedHashMap<String, String> {
        val props = LinkedHashMap<String, String>()
        fun applyBlock(block: String) {
            for (rawDecl in block.split(';')) {
                val colon = rawDecl.indexOf(':')
                if (colon <= 0) continue
                val key = rawDecl.substring(0, colon).trim().lowercase(Locale.US)
                val value = rawDecl.substring(colon + 1).replace("!important", "", ignoreCase = true).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    props[key] = value
                }
            }
        }
        if (stylesheetsCss.isNotBlank()) {
            val cleanedCss = CSS_COMMENT_REGEX.replace(stylesheetsCss, "")
            val tag = el.tagName().lowercase(Locale.US)
            val id = el.id().trim()
            val classes = el.classNames()
            // Match simple tag / class / id / descendant selectors in document cascade order
            for (m in CSS_RULE_REGEX.findAll(cleanedCss)) {
                val selectors = m.groupValues[1].split(',')
                val body = m.groupValues[2]
                val matched = selectors.any { selRaw ->
                    val sel = selRaw.trim()
                    if (sel.isEmpty() || sel.contains(':')) return@any false
                    val tail = sel.substringAfterLast(' ').substringAfterLast('>').trim()
                    if (tail.isEmpty()) return@any false
                    val idMatch = Regex("""#([A-Za-z0-9_-]+)""").find(tail)?.groupValues?.get(1)
                    val classMatches = Regex("""\.([A-Za-z0-9_-]+)""").findAll(tail).map { it.groupValues[1] }.toList()
                    val tagMatch = Regex("""^([A-Za-z][A-Za-z0-9-]*)""").find(tail)?.groupValues?.get(1)?.lowercase(Locale.US)
                    val okTag = tagMatch == null || tagMatch == tag
                    val okId = idMatch == null || (id.isNotEmpty() && id == idMatch)
                    val okClasses = classMatches.all { it in classes }
                    val hasAnyToken = tagMatch != null || idMatch != null || classMatches.isNotEmpty()
                    hasAnyToken && okTag && okId && okClasses
                }
                if (matched) applyBlock(body)
            }
        }
        val inline = el.attr("style")
        if (inline.isNotBlank()) applyBlock(inline)
        return props
    }

    private fun parseLengthRatio(raw: String?, denom: Int): Float? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s == "0") return 0f
        val m = Regex("""^(-?[0-9.]+)(px|%|vw|vh)$""").find(s) ?: return null
        val num = m.groupValues[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        return when (m.groupValues[2]) {
            "%", "vw", "vh" -> num / 100f
            else -> num / denom.coerceAtLeast(1).toFloat()
        }
    }

    private fun parseLengthPx(raw: String?, denom: Int): Float? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s == "0") return 0f
        val m = Regex("""^(-?[0-9.]+)(px|%)$""").find(s) ?: return null
        val num = m.groupValues[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        return if (m.groupValues[2] == "%") (num / 100f) * denom.coerceAtLeast(1).toFloat() else num
    }

    private fun parseObjectPosition(raw: String?): Pair<Float, Float> {
        if (raw.isNullOrBlank()) return 0.5f to 0.5f
        val tokens = raw.trim().lowercase(Locale.US).split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return 0.5f to 0.5f
        fun parseAxis(tok: String, horizontal: Boolean): Float = when (tok) {
            "left" -> 0f
            "right" -> 1f
            "top" -> 0f
            "bottom" -> 1f
            "center" -> 0.5f
            else -> {
                if (tok.endsWith("%")) {
                    (tok.removeSuffix("%").toFloatOrNull()?.div(100f) ?: 0.5f).coerceIn(0f, 1f)
                } else {
                    if (horizontal) 0.5f else 0.5f
                }
            }
        }
        val x = parseAxis(tokens[0], true)
        val y = if (tokens.size >= 2) parseAxis(tokens[1], false) else when (tokens[0]) {
            "top" -> 0f
            "bottom" -> 1f
            else -> 0.5f
        }
        return x to y
    }

    private fun parseCssTransform(raw: String?, canvasW: Int, canvasH: Int): ParsedTransform {
        if (raw.isNullOrBlank() || raw.equals("none", ignoreCase = true)) return ParsedTransform()
        var tx = 0f
        var ty = 0f
        var sx = 1f
        var sy = 1f
        var rot = 0f
        val fnRegex = Regex("""([a-zA-Z0-9_-]+)\s*\(([^)]*)\)""")
        for (m in fnRegex.findAll(raw)) {
            val fn = m.groupValues[1].lowercase(Locale.US)
            val args = m.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (args.isEmpty()) continue
            when (fn) {
                "translate", "translate3d" -> {
                    parseLengthRatio(args[0], canvasW)?.let { tx += it }
                    if (args.size >= 2) parseLengthRatio(args[1], canvasH)?.let { ty += it }
                }
                "translatex" -> parseLengthRatio(args[0], canvasW)?.let { tx += it }
                "translatey" -> parseLengthRatio(args[0], canvasH)?.let { ty += it }
                "scale", "scale3d" -> {
                    val a = args[0].toFloatOrNull()?.takeIf { it.isFinite() }
                    val b = args.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: a
                    if (a != null) sx *= a
                    if (b != null) sy *= b
                }
                "scalex" -> args[0].toFloatOrNull()?.takeIf { it.isFinite() }?.let { sx *= it }
                "scaley" -> args[0].toFloatOrNull()?.takeIf { it.isFinite() }?.let { sy *= it }
                "rotate", "rotatez" -> {
                    val s = args[0].lowercase(Locale.US)
                    val deg = when {
                        s.endsWith("deg") -> s.removeSuffix("deg").toFloatOrNull()
                        s.endsWith("rad") -> s.removeSuffix("rad").toFloatOrNull()?.let { Math.toDegrees(it.toDouble()).toFloat() }
                        s.endsWith("turn") -> s.removeSuffix("turn").toFloatOrNull()?.let { it * 360f }
                        else -> s.toFloatOrNull()
                    }
                    if (deg != null && deg.isFinite()) rot += deg
                }
            }
        }
        return ParsedTransform(tx, ty, sx, sy, rot)
    }

    private fun parseCssFilter(raw: String?): ParsedFilter {
        if (raw.isNullOrBlank() || raw.equals("none", ignoreCase = true)) return ParsedFilter()
        var brightness = 1f
        var contrast = 1f
        var saturate = 1f
        var grayscale = 0f
        var sepia = 0f
        val unsupported = ArrayList<String>()
        fun parseFactor(s: String, defaultVal: Float): Float {
            val clean = s.trim()
            return if (clean.endsWith("%")) {
                (clean.removeSuffix("%").toFloatOrNull()?.div(100f) ?: defaultVal).coerceAtLeast(0f)
            } else {
                (clean.toFloatOrNull() ?: defaultVal).coerceAtLeast(0f)
            }
        }
        val fnRegex = Regex("""([a-zA-Z0-9_-]+)\s*\(([^)]*)\)""")
        for (m in fnRegex.findAll(raw)) {
            val fn = m.groupValues[1].lowercase(Locale.US)
            val arg = m.groupValues[2].trim()
            when (fn) {
                "brightness" -> brightness *= parseFactor(arg, 1f)
                "contrast" -> contrast *= parseFactor(arg, 1f)
                "saturate" -> saturate *= parseFactor(arg, 1f)
                "grayscale" -> grayscale = max(grayscale, parseFactor(arg, 1f).coerceIn(0f, 1f))
                "sepia" -> sepia = max(sepia, parseFactor(arg, 1f).coerceIn(0f, 1f))
                else -> unsupported.add("filter:$fn")
            }
        }
        return ParsedFilter(brightness, contrast, saturate, grayscale, sepia, unsupported)
    }

    private fun parseRectFromCssProps(props: Map<String, String>, authoredW: Int, authoredH: Int): NormalizedRect? {
        val inset = props["inset"]?.trim()
        if (inset == "0" || inset == "0px" || inset == "0%") {
            return NormalizedRect(0f, 0f, 1f, 1f)
        }
        val left = parseLengthRatio(props["left"], authoredW)
        val top = parseLengthRatio(props["top"], authoredH)
        val right = parseLengthRatio(props["right"], authoredW)
        val bottom = parseLengthRatio(props["bottom"], authoredH)
        val width = parseLengthRatio(props["width"], authoredW)
        val height = parseLengthRatio(props["height"], authoredH)

        if (left == null && top == null && right == null && bottom == null && width == null && height == null) {
            return null
        }
        val w = (width ?: if (left != null && right != null) (1f - left - right) else 1f).coerceIn(0.01f, 4f)
        val h = (height ?: if (top != null && bottom != null) (1f - top - bottom) else 1f).coerceIn(0.01f, 4f)
        val x = (left ?: if (right != null) (1f - right - w) else 0f).coerceIn(-2f, 2f)
        val y = (top ?: if (bottom != null) (1f - bottom - h) else 0f).coerceIn(-2f, 2f)
        return NormalizedRect(x, y, w, h)
    }

    private fun parseVideoCssStyleAndRect(
        el: Element,
        compRoot: Element?,
        stylesheetsCss: String,
        scriptsText: String,
        authoredW: Int,
        authoredH: Int,
    ): Triple<NormalizedRect?, VideoStyleIr, List<String>> {
        val videoProps = extractCssDeclarationsForElement(el, stylesheetsCss)
        val wrapper = el.parent()?.takeIf { it != compRoot && it.children().size == 1 }
        val wrapperProps = if (wrapper != null) extractCssDeclarationsForElement(wrapper, stylesheetsCss) else emptyMap()

        val videoRect = parseRectFromCssProps(videoProps, authoredW, authoredH)
        val wrapperRect = parseRectFromCssProps(wrapperProps, authoredW, authoredH)
        val rect = when {
            wrapperRect != null && !wrapperRect.isFullFrame() -> wrapperRect
            videoRect != null -> videoRect
            else -> wrapperRect
        }

        val rawFit = (videoProps["object-fit"] ?: "").lowercase(Locale.US)
        val objectFit = when (rawFit) {
            "cover" -> VideoObjectFit.COVER
            "fill" -> VideoObjectFit.FILL
            else -> VideoObjectFit.CONTAIN
        }
        val (posX, posY) = parseObjectPosition(videoProps["object-position"])
        val vTr = parseCssTransform(videoProps["transform"], authoredW, authoredH)
        val wTr = parseCssTransform(wrapperProps["transform"], authoredW, authoredH)
        val vOp = videoProps["opacity"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        val wOp = wrapperProps["opacity"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        val minDim = minOf(authoredW, authoredH)
        val radiusPx = max(
            parseLengthPx(videoProps["border-radius"]?.split(Regex("""\s+"""))?.firstOrNull(), minDim) ?: 0f,
            parseLengthPx(wrapperProps["border-radius"]?.split(Regex("""\s+"""))?.firstOrNull(), minDim) ?: 0f,
        ).coerceAtLeast(0f)

        val vFilt = parseCssFilter(videoProps["filter"])
        val wFilt = parseCssFilter(wrapperProps["filter"])
        val unsupported = ArrayList<String>()
        unsupported.addAll(vFilt.unsupported)
        unsupported.addAll(wFilt.unsupported)
        if (videoProps.containsKey("clip-path") || wrapperProps.containsKey("clip-path")) {
            unsupported.add("clip-path")
        }

        val hasCssAnim = videoProps.containsKey("animation") || videoProps.containsKey("animation-name") ||
            videoProps.containsKey("transition") || wrapperProps.containsKey("animation") ||
            wrapperProps.containsKey("animation-name") || wrapperProps.containsKey("transition")
        val idTokens = listOfNotNull(
            el.id().takeIf { it.isNotBlank() },
            wrapper?.id()?.takeIf { it.isNotBlank() },
        )
        val classTokens = (el.classNames() + wrapper?.classNames().orEmpty()).filter { it.isNotBlank() && it != "clip" }
        val scriptTargetsVideo = scriptsText.isNotBlank() && (
            Regex("""(?:gsap|querySelector|getElementById)[^\n;]*(?:video)""", RegexOption.IGNORE_CASE).containsMatchIn(scriptsText) ||
                idTokens.any { tok -> scriptsText.contains("#$tok") || scriptsText.contains("'$tok'") || scriptsText.contains("\"$tok\"") } ||
                classTokens.any { tok -> scriptsText.contains(".$tok") }
            )
        val hasDynamicAnimation = hasCssAnim || scriptTargetsVideo

        val style = VideoStyleIr(
            objectFit = objectFit,
            objectPositionX = posX,
            objectPositionY = posY,
            translateXNorm = vTr.txNorm + wTr.txNorm,
            translateYNorm = vTr.tyNorm + wTr.tyNorm,
            scaleX = vTr.sx * wTr.sx,
            scaleY = vTr.sy * wTr.sy,
            rotateDeg = vTr.rotateDeg + wTr.rotateDeg,
            opacity = (vOp * wOp).coerceIn(0f, 1f),
            borderRadiusPx = radiusPx,
            brightness = vFilt.brightness * wFilt.brightness,
            contrast = vFilt.contrast * wFilt.contrast,
            saturate = vFilt.saturate * wFilt.saturate,
            grayscale = max(vFilt.grayscale, wFilt.grayscale),
            sepia = max(vFilt.sepia, wFilt.sepia),
            hasDynamicAnimation = hasDynamicAnimation,
        )
        return Triple(rect, style, unsupported.distinct())
    }

    /**
     * Strips `src`, `poster`, and child `<source>` elements from Media3-managed `<video>` / `<audio>` tags
     * before loading HTML into the offscreen WebView overlay. This prevents Chromium from wasting bandwidth,
     * RAM, and hardware MediaCodec decoder slots decoding media that Media3 already decodes natively,
     * while preserving every DOM node, class, id, and layout box for CSS selectors and live geometry tracking.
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

    internal fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.roundToLong()
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).roundToLong() }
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

    private fun isImagePath(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") ||
            low.endsWith(".webp") || low.endsWith(".bmp") || low.endsWith(".heic") || low.endsWith(".avif")
    }

    private fun parseVariables(obj: JSONObject?): Map<String, String> {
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

    private fun isWithinBaseDir(fileCanonical: String, baseCanonical: String): Boolean {
        val cleanBase = baseCanonical.trimEnd(File.separatorChar)
        return fileCanonical == cleanBase || fileCanonical.startsWith(cleanBase + File.separatorChar)
    }

    private fun inlineLocalAssets(doc: Document, baseDir: File) {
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

    private fun escapeHtmlText(raw: String): String = buildString(raw.length) {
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

    private fun applyVariablesToElement(root: Element?, vars: Map<String, String>) {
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

    private fun injectVariablesIntoHead(doc: Document, vars: Map<String, String>) {
        if (vars.isEmpty()) return
        val cssVars = vars.entries.joinToString("") { (k, v) ->
            val safeKey = k.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeVal = v.replace(Regex("[;{}<>\\r\\n]"), "")
            if (safeKey.isNotEmpty()) "--hf-$safeKey:$safeVal;" else ""
        }
        val jsonVars = JSONObject(vars).toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        doc.head().append(
            "<style data-pi-vars=\"1\">:root{$cssVars}</style><script data-pi-vars=\"1\">window.__hyperframesVars=$jsonVars;</script>",
        )
    }
}
