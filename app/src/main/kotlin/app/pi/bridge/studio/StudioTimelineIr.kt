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
 * Pi Media Architecture v4 — Unified Strongly-Typed Intermediate Representation ([TimelineIr])
 * + 100% HyperFrames-compatible HTML compiler + concise declarative Timeline JSON parser.
 *
 * Every render request — whether authored as a HyperFrames HTML project (`index.html`),
 * inline HTML, or a concise Timeline JSON — compiles into ONE [TimelineIr] so ALL paths share
 * a single hardware Media3 1.11 + Zero-Copy GLES execution engine.
 */
object StudioTimelineIr {

    enum class RenderTier(val id: String) {
        /** Media3 lossless stream copy / smart GOP partial re-encode (0.1–0.5s). */
        TIER_0_PASSTHROUGH("tier0_passthrough"),
        /** Media3 hardware transcode + single-pass GL shader + static-HTML GPU matrix / Lottie. */
        TIER_1_GPU_MATRIX("tier1_gpu_matrix"),
        /** Media3 hardware transcode + VSYNC-free API 29+ HardwareRenderer/RenderNode overlay. */
        TIER_2_RENDER_NODE("tier2_render_node"),
        /** Full zero-copy WebView OES GPU overlay (with optional multi-instance parallel segments). */
        TIER_3_ZERO_COPY_WEBVIEW("tier3_zero_copy_webview"),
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

    data class ColorGradeIr(
        val exposure: Float = 0f,
        val contrast: Float = 1f,
        val saturation: Float = 1f,
        val warmth: Float = 0f,
        val vignette: Float = 0f,
        val lutPath: String? = null,
    ) {
        fun isIdentity(): Boolean =
            abs(exposure) < 0.001f &&
                abs(contrast - 1f) < 0.001f &&
                abs(saturation - 1f) < 0.001f &&
                abs(warmth) < 0.001f &&
                abs(vignette) < 0.001f &&
                lutPath.isNullOrBlank()
    }

    data class TransitionIr(
        val type: String = "fade",
        val durationMs: Long = 400L,
    )

    val OVERLAP_TRANSITIONS: Set<String> = setOf(
        "crossfade", "dissolve", "fade", "luma_fade",
        "wipe", "wipe_left", "wipe_right", "wipe_up", "wipe_down",
        "slide", "slide_left", "slide_right", "slide_up", "slide_down",
        "push_left", "push_right", "push_up", "push_down",
        "zoom", "zoom_in", "zoom_out",
        "circle_open", "circle_close",
        "blur", "pixelize",
    )

    val DIP_TRANSITIONS: Set<String> = setOf(
        "fade_black", "dip_to_black", "fade_to_black",
        "fade_white", "dip_to_white", "fade_to_white",
        "flash",
    )

    fun isTwoLaneTransition(type: String?): Boolean {
        val clean = type?.trim()?.lowercase(Locale.US) ?: return false
        return clean in OVERLAP_TRANSITIONS || clean in DIP_TRANSITIONS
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
        val speed: Float = 1f,
        val hasAudio: Boolean = true,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val transition: TransitionIr? = null,
        val rect: NormalizedRect? = null,
        val zIndex: Int = 0,
        val opacity: Float = 1f,
        val cornerRadiusPx: Float = 0f,
        val colorGrade: ColorGradeIr? = null,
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
    )

    data class SubtitleWordIr(
        val startMs: Long,
        val endMs: Long,
        val charStart: Int,
        val charEnd: Int,
    )

    data class SubtitleCueIr(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val words: List<SubtitleWordIr> = emptyList(),
    )

    data class SubtitleTrackIr(
        val cues: List<SubtitleCueIr>,
        val fontSizePx: Float = 44f,
        val colorArgb: Int = 0xFFFFFFFF.toInt(),
        val strokeColorArgb: Int = 0xD2000000.toInt(),
        val strokeWidthPx: Float = 5f,
        val bgColorArgb: Int = 0x9B000000.toInt(),
        val highlightColorArgb: Int = 0xFFFFE047.toInt(),
        val yFraction: Float = 0.86f,
        val bold: Boolean = true,
        val karaoke: Boolean = false,
    )

    data class LottieLayerIr(
        val src: String,
        val startMs: Long = 0L,
        val endMs: Long? = null,
        val speed: Float = 1f,
        val rect: NormalizedRect = NormalizedRect(),
        val anchorX: Float? = null,
        val anchorY: Float? = null,
        val scale: Float = 1f,
        val opacity: Float = 1f,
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
        val videoMime: String? = null,
        val audioMime: String? = null,
        val quality: String = "balanced",
        val bitrate: Int = 0,
        val audioBitrate: Int = 0,
        val targetSizeMb: Double? = null,
        val backgroundColorArgb: Int = 0xFF000000.toInt(),
        val videoClips: List<VideoClipIr> = emptyList(),
        val audioTracks: List<AudioTrackIr> = emptyList(),
        val subtitleTracks: List<SubtitleTrackIr> = emptyList(),
        val lottieLayers: List<LottieLayerIr> = emptyList(),
        val globalColorGrade: ColorGradeIr? = null,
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
            feed("$compositionId|$width|$height|$fps|$durationMs|$container|$videoMime|$audioMime|$quality|$bitrate|$audioBitrate|")
            for (c in videoClips) {
                feed("V:${c.id}:${c.src}:${c.isImage}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.hasAudio}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.transition}:${c.rect}:${c.zIndex}:${c.opacity}:${c.cornerRadiusPx}:${c.colorGrade}|")
            }
            for (a in audioTracks) {
                feed("A:${a.id}:${a.src}:${a.timelineStartMs}:${a.inMs}:${a.outMs}:${a.durationMs}:${a.volume}:${a.fadeInMs}:${a.fadeOutMs}:${a.loop}:${a.autoDuck}|")
            }
            for (s in subtitleTracks) {
                feed("S:${s.fontSizePx}:${s.colorArgb}:${s.yFraction}:${s.cues.size}:${s.cues.hashCode()}|")
            }
            for (l in lottieLayers) {
                feed("L:${l.src}:${l.startMs}:${l.endMs}:${l.speed}:${l.rect}:${l.anchorX}:${l.anchorY}:${l.scale}:${l.opacity}|")
            }
            globalColorGrade?.let { feed("G:$it|") }
            assembledHtml?.let { feed("H:${it.length}:${it.hashCode()}|") }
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

    fun resolveColorGradingPreset(name: String?): ColorGradeIr? {
        return when (name?.trim()?.lowercase(Locale.US)?.replace(' ', '-')) {
            "none", "neutral", "default", "identity" -> ColorGradeIr()
            "cinema", "cinematic", "teal_orange", "teal-orange", "teal-orange-blockbuster" ->
                ColorGradeIr(exposure = 0.05f, contrast = 1.12f, saturation = 1.08f, warmth = 0.08f, vignette = 0.28f)
            "warm", "golden", "warm-daylight", "warm_daylight" ->
                ColorGradeIr(exposure = 0.06f, contrast = 1.05f, saturation = 1.12f, warmth = 0.24f, vignette = 0.14f)
            "cool", "nordic", "cyber", "cool-twilight", "cool_twilight" ->
                ColorGradeIr(exposure = -0.02f, contrast = 1.10f, saturation = 1.05f, warmth = -0.22f, vignette = 0.22f)
            "vivid", "pop" ->
                ColorGradeIr(exposure = 0.04f, contrast = 1.14f, saturation = 1.28f, warmth = 0.04f, vignette = 0.08f)
            "noir", "bw", "monochrome" ->
                ColorGradeIr(exposure = 0.0f, contrast = 1.25f, saturation = 0.0f, warmth = 0.0f, vignette = 0.35f)
            "vintage", "film", "film-fade", "film_fade" ->
                ColorGradeIr(exposure = -0.04f, contrast = 0.94f, saturation = 0.84f, warmth = 0.18f, vignette = 0.30f)
            else -> null
        }
    }

    /**
     * Heuristic detector for Tier-1 Static-HTML GPU Promotion:
     * returns true when an HTML overlay contains NO animation/script motion and NO timed clips
     * (`data-start`), so it can be painted ONCE into the resident OES texture and composited at 400+ fps.
     */
    fun isHtmlStaticPromotable(html: String): Boolean {
        val low = html.lowercase(Locale.US)
        if (low.contains("data-static=\"true\"") || low.contains("data-static-overlay=\"true\"")) return true
        if (low.contains("data-dynamic=\"true\"")) return false
        val dynamicSignals = listOf(
            "<script",
            "@keyframes",
            "animation:",
            "animation-name:",
            "gsap",
            "requestanimationframe",
            "__piseek",
            "__hfseek",
            "__hyperframesseek",
            "<canvas",
            "<animate",
            "transition:",
            "data-start=",
            "data-clip-id=",
            "data-scene-id=",
        )
        return dynamicSignals.none { low.contains(it) }
    }

    // ----------------------------------------- HyperFrames HTML Compiler ----

    /**
     * Compiles a HyperFrames HTML document into [TimelineIr].
     * Preserves ALL `<audio>` and `<video>` audio tracks regardless of visual layer mode,
     * supports dual-system paths (Ubuntu PRoot + Termux + `content://`), and detects
     * Tier-1 static HTML promotion automatically.
     */
    fun compileHyperFramesHtml(
        html: String,
        baseDir: File? = null,
        overrides: JSONObject? = null,
        subtitleTextLoader: ((String) -> String?)? = null,
    ): TimelineIr {
        val doc: Document = Jsoup.parse(html)
        val issues = ArrayList<LintIssue>()
        val vars = parseVariables(overrides?.optJSONObject("variables") ?: overrides?.optJSONObject("vars"))

        // Inline relative <script src> and <link rel="stylesheet"> if baseDir exists
        if (baseDir != null) {
            inlineLocalAssets(doc, baseDir)
        }
        if (vars.isNotEmpty()) {
            applyVariablesToElement(doc.body(), vars)
            injectVariablesIntoHead(doc, vars)
        }

        val outObjEarly = overrides?.optJSONObject("output")
        val compRoot = doc.selectFirst("[data-composition-id]") ?: doc.body()
        val compId = compRoot?.attr("data-composition-id")?.ifBlank { "root" } ?: "root"
        val authoredW = parsePositiveInt(compRoot?.attr("data-width"))
            ?: parsePositiveInt(overrides?.optString("width")) ?: 1080
        val authoredH = parsePositiveInt(compRoot?.attr("data-height"))
            ?: parsePositiveInt(overrides?.optString("height")) ?: 1920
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

        // Extract <video> elements (supports data-in/in/data-trim-start/data-source-start and parent .clip inheritance)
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
            val inMs = parseDurationMs(attrOrParent("data-in", "in", "data-trim-start", "data-source-start", "data-src-start")) ?: 0L
            val rawOutMs = parseDurationMs(attrOrParent("data-out", "out", "data-trim-end", "data-source-end", "data-src-end"))
            val rawDurMs = parseDurationMs(attrOrParent("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + (it * speed.toDouble()).roundToLong().coerceAtLeast(1L) }
            val durMs = rawDurMs ?: rawOutMs?.let { ((it - inMs).coerceAtLeast(0L) / speed.toDouble()).roundToLong() }
            val muted = el.hasAttr("muted") || el.attr("data-muted") == "true" || el.attr("data-has-audio") == "false"
            val vol = el.attr("data-volume").toFloatOrNull()?.coerceIn(0f, 4f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val rect = parseElementRect(el, authoredW, authoredH)
            val zIdx = el.attr("data-z").toIntOrNull() ?: 0
            val grade = resolveColorGradingPreset(el.attr("data-grade").ifBlank { el.attr("data-filter") })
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
                    speed = speed,
                    hasAudio = !muted,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    rect = rect,
                    zIndex = zIdx,
                    colorGrade = grade,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Extract <audio> elements (ALWAYS preserved — fixes V2's silent HTML bug!)
        val audioTracks = ArrayList<AudioTrackIr>()
        for ((idx, el) in doc.select("audio").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) continue
            val startMs = parseDurationMs(el.attr("data-start")) ?: 0L
            val inMs = parseDurationMs(el.attr("data-in")) ?: 0L
            val rawOutMs = parseDurationMs(el.attr("data-out"))
            val rawDurMs = parseDurationMs(el.attr("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + it }
            val durMs = rawDurMs ?: rawOutMs?.let { (it - inMs).coerceAtLeast(0L) }
            val vol = el.attr("data-volume").toFloatOrNull()?.coerceIn(0f, 4f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val loop = el.hasAttr("loop") || el.attr("data-loop") == "true"
            val autoDuck = el.attr("data-auto-duck") == "true"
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
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Extract optional overrides audioTracks / subtitles / lottie
        overrides?.optJSONArray("audioTracks")?.let { arr ->
            audioTracks.addAll(parseAudioTracksJson(arr, issues))
        }
        val subtitleTracks = parseSubtitlesJson(overrides?.opt("subtitles"), baseDir, subtitleTextLoader, issues)
        val lottieLayers = parseLottieJson(
            overrides?.optJSONArray("lottieOverlays")
                ?: overrides?.optJSONArray("lottie")
                ?: overrides?.optJSONArray("lottieLayers"),
            issues,
        )

        // Determine if there are real HTML graphics beyond bare <video>/<audio> tags
        val clone = doc.body()?.clone()
        clone?.select("video,audio,source,script,style")?.remove()
        val hasVisibleTextOrElements = clone != null &&
            (clone.text().isNotBlank() || clone.select("svg,canvas,img,div,section,h1,h2,h3,p,span").isNotEmpty())
        val hasHtmlGraphics = hasVisibleTextOrElements || videoClips.isEmpty()

        val assembled = doc.outerHtml()
        val staticPromotable = hasHtmlGraphics && isHtmlStaticPromotable(assembled)

        val outObj = overrides?.optJSONObject("output")
        val explicitOverrideDurMs = (outObj?.optLong("durationMs", 0L)?.takeIf { it > 0L }
            ?: overrides?.optLong("durationMs", 0L)?.takeIf { it > 0L })
        val finalDurationMs = explicitOverrideDurMs
            ?: max(declaredDurMs, sceneCursor).let { if (it <= 0L) 5000L else it }

        val container = (outObj?.optString("container", "") ?: overrides?.optString("container", "")).orEmpty()
            .ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (outObj?.optString("quality", "") ?: overrides?.optString("quality", "")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (outObj?.optString("videoMime", "") ?: overrides?.optString("videoMime", "")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (outObj?.optString("audioMime", "") ?: overrides?.optString("audioMime", "")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        val globalGrade = parseColorGradeJson(overrides?.opt("colorGrade"), issues)
            ?: compRoot?.attr("data-grade")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                resolveColorGradingPreset(raw).also {
                    if (it == null) issues.add(LintIssue("warning", "unknown-color-grade", "未知的调色预设：'$raw'，已忽略。"))
                }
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
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = outObj?.optInt("bitrate", 0) ?: overrides?.optInt("bitrate", 0) ?: 0,
            audioBitrate = outObj?.optInt("audioBitrate", 0) ?: overrides?.optInt("audioBitrate", 0) ?: 0,
            targetSizeMb = (outObj?.optDouble("targetSizeMb", Double.NaN) ?: overrides?.optDouble("targetSizeMb", Double.NaN))
                ?.takeIf { !it.isNaN() && it > 0.0 },
            backgroundColorArgb = parseColorArgb(compRoot?.attr("data-bg"), 0xFF000000.toInt()),
            videoClips = videoClips,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            lottieLayers = lottieLayers,
            globalColorGrade = globalGrade,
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

    // ----------------------------------------- Declarative Timeline JSON Parser ----

    fun parseTimelineJson(
        spec: JSONObject,
        baseDir: File? = null,
        subtitleTextLoader: ((String) -> String?)? = null,
    ): TimelineIr {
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

        val videoClips = ArrayList<VideoClipIr>()
        val clipsArr = spec.optJSONArray("videoClips")
            ?: spec.optJSONArray("clips")
            ?: spec.optJSONArray("video")
        var cursorMs = 0L
        if (clipsArr != null) {
            for (i in 0 until clipsArr.length()) {
                val obj = clipsArr.optJSONObject(i) ?: continue
                val src = obj.optString("src", "").ifBlank { obj.optString("path", "").ifBlank { obj.optString("source", "") } }.trim()
                if (src.isEmpty()) {
                    issues.add(LintIssue("error", "missing-clip-src", "clips[$i] 缺少 src/path/source。"))
                    continue
                }
                val isImage = obj.optBoolean("isImage", false) || isImagePath(src)
                val speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 8f)

                val hasExplicitTimelineKey = (obj.has("timelineStartMs") && !obj.isNull("timelineStartMs")) ||
                    (obj.has("offsetMs") && !obj.isNull("offsetMs"))
                val hasExplicitInKey = (obj.has("inMs") && !obj.isNull("inMs")) ||
                    (obj.has("trimStartMs") && !obj.isNull("trimStartMs"))
                val hasTrimEndKey = (obj.has("outMs") && !obj.isNull("outMs")) ||
                    (obj.has("trimEndMs") && !obj.isNull("trimEndMs")) ||
                    (obj.has("endMs") && !obj.isNull("endMs"))
                val hasStartMs = obj.has("startMs") && !obj.isNull("startMs")

                // Disambiguate `startMs`:
                // - When passed on clip i > 0 WITHOUT endMs/outMs/trimEndMs and WITHOUT timelineStartMs/offsetMs/inMs,
                //   treat `startMs` as explicit timeline placement (e.g. overlap startMs:1400 on 2nd clip).
                // - Otherwise (e.g. clip 0 or paired with endMs/outMs), treat `startMs` as source trim inMs.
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
                val explicitDurMs = if (obj.has("durationMs") && !obj.isNull("durationMs")) {
                    obj.optLong("durationMs", 0L).takeIf { it > 0L }
                } else {
                    null
                }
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

                val transObj = obj.optJSONObject("transition")
                val transition = if (transObj != null) {
                    TransitionIr(
                        type = transObj.optString("type", "fade").trim().lowercase(Locale.US),
                        durationMs = transObj.optLong("durationMs", 500L).coerceIn(50L, 4000L),
                    )
                } else {
                    obj.optString("transition", "").trim().takeIf { it.isNotEmpty() }?.let { rawTrans ->
                        val transDur = obj.optLong("transitionDurationMs", 500L).coerceIn(50L, 4000L)
                        TransitionIr(type = rawTrans.lowercase(Locale.US), durationMs = transDur)
                    }
                }

                val isOverlapTransition = transition != null &&
                    videoClips.isNotEmpty() &&
                    isTwoLaneTransition(transition.type)
                val overlapMs = if (isOverlapTransition && transition != null) {
                    val prevDur = videoClips.last().durationMs ?: 3000L
                    val curDur = durMs ?: 3000L
                    minOf(transition.durationMs, prevDur / 2L, curDur / 2L).coerceAtLeast(0L)
                } else {
                    0L
                }

                val hasExplicitTimelineStart = hasExplicitTimelineKey || startMsIsTimelinePlacement
                val timelineStartMs = when {
                    obj.has("timelineStartMs") && !obj.isNull("timelineStartMs") -> obj.optLong("timelineStartMs", cursorMs)
                    obj.has("offsetMs") && !obj.isNull("offsetMs") -> obj.optLong("offsetMs", cursorMs)
                    startMsIsTimelinePlacement -> obj.optLong("startMs", cursorMs)
                    else -> (cursorMs - overlapMs).coerceAtLeast(0L)
                }.coerceAtLeast(0L)

                val vol = when {
                    obj.has("gain") && !obj.isNull("gain") -> obj.optDouble("gain", 1.0)
                    else -> obj.optDouble("volume", 1.0)
                }.toFloat().coerceIn(0f, 4f)
                val muted = obj.optBoolean("muted", false) || obj.optBoolean("muteAudio", false)

                val clip = VideoClipIr(
                    id = obj.optString("id", "clip_$i"),
                    src = src,
                    isImage = isImage,
                    timelineStartMs = timelineStartMs,
                    hasExplicitTimelineStart = hasExplicitTimelineStart,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    speed = speed,
                    hasAudio = !muted && obj.optBoolean("hasAudio", !isImage),
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    transition = transition,
                    rect = parseRectJson(obj.optJSONObject("rect")),
                    zIndex = obj.optInt("zIndex", 0),
                    opacity = obj.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                    cornerRadiusPx = obj.optDouble("cornerRadiusPx", 0.0).toFloat().coerceAtLeast(0f),
                    colorGrade = parseColorGradeJson(obj.opt("colorGrade"), issues),
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }

            // Support placing `transition` on the outgoing clip (e.g. clip 0) by propagating it
            // onto the incoming clip (clip i+1) whenever clip i+1 does not already declare one.
            if (videoClips.size >= 2) {
                var propagated = false
                for (k in 0 until videoClips.size - 1) {
                    val cur = videoClips[k]
                    val next = videoClips[k + 1]
                    if (cur.transition != null && next.transition == null) {
                        videoClips[k + 1] = next.copy(transition = cur.transition)
                        if (k == 0) {
                            videoClips[0] = cur.copy(transition = null)
                        }
                        propagated = true
                    }
                }
                if (propagated) {
                    var recomputedCursor = 0L
                    for (k in videoClips.indices) {
                        val c = videoClips[k]
                        val dur = c.durationMs ?: 3000L
                        val start = if (k == 0 || c.hasExplicitTimelineStart) {
                            c.timelineStartMs
                        } else {
                            val prevDur = videoClips[k - 1].durationMs ?: 3000L
                            val ov = if (c.transition != null && isTwoLaneTransition(c.transition.type)) {
                                minOf(c.transition.durationMs, prevDur / 2L, dur / 2L).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            (recomputedCursor - ov).coerceAtLeast(0L)
                        }
                        videoClips[k] = c.copy(timelineStartMs = start)
                        recomputedCursor = max(recomputedCursor, start + dur)
                    }
                    cursorMs = recomputedCursor
                }
            }
        }

        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"), issues)
        val subtitleTracks = parseSubtitlesJson(spec.opt("subtitles"), baseDir, subtitleTextLoader, issues)
        val lottieLayers = parseLottieJson(
            spec.optJSONArray("lottieOverlays")
                ?: spec.optJSONArray("lottie")
                ?: spec.optJSONArray("lottieLayers"),
            issues,
        )
        val globalGrade = parseColorGradeJson(spec.opt("colorGrade") ?: spec.opt("globalColorGrade"), issues)

        val explicitDur = (outObj?.optLong("durationMs", 0L)?.takeIf { it > 0L }
            ?: spec.optLong("durationMs", 0L).takeIf { it > 0L })
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val subEnd = subtitleTracks.flatMap { it.cues }.maxOfOrNull { it.endMs } ?: 0L
        val finalDur = when {
            explicitDur != null -> explicitDur
            videoClips.isNotEmpty() -> cursorMs.coerceAtLeast(100L)
            else -> max(audioEnd, subEnd).let { if (it <= 0L) 3000L else it }
        }

        if (videoClips.isEmpty() && audioTracks.isEmpty() && subtitleTracks.isEmpty() && lottieLayers.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨、字幕或 HTML 工程。"))
        }

        val container = (outObj?.optString("container", "") ?: spec.optString("container", "")).orEmpty()
            .ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (outObj?.optString("quality", "") ?: spec.optString("quality", "")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (outObj?.optString("videoMime", "") ?: spec.optString("videoMime", "")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (outObj?.optString("audioMime", "") ?: spec.optString("audioMime", "")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        return TimelineIr(
            compositionId = spec.optString("compositionId", "timeline"),
            width = width,
            height = height,
            authoredWidth = width,
            authoredHeight = height,
            fps = fps,
            durationMs = finalDur,
            container = container,
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = outObj?.optInt("bitrate", 0) ?: spec.optInt("bitrate", 0),
            audioBitrate = outObj?.optInt("audioBitrate", 0) ?: spec.optInt("audioBitrate", 0),
            targetSizeMb = (outObj?.optDouble("targetSizeMb", Double.NaN) ?: spec.optDouble("targetSizeMb", Double.NaN))
                .takeIf { !it.isNaN() && it > 0.0 },
            backgroundColorArgb = parseColorArgb(spec.optString("backgroundColor", ""), 0xFF000000.toInt()),
            videoClips = videoClips,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            lottieLayers = lottieLayers,
            globalColorGrade = globalGrade,
            assembledHtml = null,
            hasHtmlGraphics = false,
            htmlIsStaticPromotable = false,
            issues = issues,
            sourceKind = "timeline",
            hasExplicitSize = hasExplicitSize,
        )
    }

    // ----------------------------------------- Internal Parsing Helpers ----

    private fun parseAudioTracksJson(arr: JSONArray?, issues: MutableList<LintIssue>): List<AudioTrackIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioTrackIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = obj.optString("src", "").ifBlank { obj.optString("path", "").ifBlank { obj.optString("source", "") } }.trim()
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
            val explicitDur = obj.optLong("durationMs", -1L).takeIf { it > 0L }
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
            }.toFloat().coerceIn(0f, 4f)
            out.add(
                AudioTrackIr(
                    id = obj.optString("id", "audio_$i"),
                    src = src,
                    timelineStartMs = timelineStartMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    loop = obj.optBoolean("loop", false),
                    autoDuck = obj.optBoolean("autoDuck", false),
                    duckDb = obj.optDouble("duckDb", -14.0).coerceIn(-36.0, 0.0),
                ),
            )
        }
        return out
    }

    /** Parses standard SubRip (`.srt`) and WebVTT (`.vtt`) subtitle files into [SubtitleCueIr]s. */
    fun parseSrtOrVtt(rawText: String): List<SubtitleCueIr> {
        val text = rawText.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val blocks = text.split(Regex("\n\\s*\n"))
        val tsRegex = Regex(
            """(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})""",
        )
        val out = ArrayList<SubtitleCueIr>()
        for (block in blocks) {
            val lines = block.split('\n').map { it.trimEnd() }.filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            val tsIdx = lines.indexOfFirst { tsRegex.containsMatchIn(it) }
            if (tsIdx < 0) continue
            val match = tsRegex.find(lines[tsIdx]) ?: continue
            fun toMs(h: String, m: String, s: String, ms: String): Long {
                val hv = h.toLongOrNull() ?: 0L
                val mv = m.toLongOrNull() ?: 0L
                val sv = s.toLongOrNull() ?: 0L
                val msv = ms.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                return ((hv * 3600L + mv * 60L + sv) * 1000L) + msv
            }
            val startMs = toMs(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
            val endMs = toMs(match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8])
            if (endMs <= startMs) continue
            val body = lines.drop(tsIdx + 1)
                .joinToString("\n")
                .replace(Regex("<[^>]+>"), "")
                .trim()
            if (body.isNotEmpty()) {
                out.add(SubtitleCueIr(startMs = startMs, endMs = endMs, text = body))
            }
        }
        return out
    }

    private fun loadSubtitleCuesFromSource(
        source: String,
        baseDir: File?,
        subtitleTextLoader: ((String) -> String?)?,
        issues: MutableList<LintIssue>,
    ): List<SubtitleCueIr> {
        val text: String? = if (subtitleTextLoader != null) {
            subtitleTextLoader(source)
        } else {
            val f = if (baseDir != null && !source.startsWith("/")) File(baseDir, source) else File(source)
            if (f.isFile) runCatching { f.readText(Charsets.UTF_8) }.getOrNull() else null
        }
        if (text == null) {
            issues.add(LintIssue("error", "subtitle-file-not-found", "无法读取字幕文件：$source"))
            return emptyList()
        }
        val cues = parseSrtOrVtt(text)
        if (cues.isEmpty()) {
            issues.add(LintIssue("warning", "subtitle-file-empty", "字幕文件未解析出有效条目：$source"))
        }
        return cues
    }

    private fun parseSubtitlesJson(
        raw: Any?,
        baseDir: File?,
        subtitleTextLoader: ((String) -> String?)?,
        issues: MutableList<LintIssue>,
    ): List<SubtitleTrackIr> {
        if (raw == null) return emptyList()
        val out = ArrayList<SubtitleTrackIr>()
        fun parseTrackObj(obj: JSONObject) {
            val inlineCues = parseCuesArray(obj.optJSONArray("cues") ?: obj.optJSONArray("items"))
            val src = obj.optString("source", "").ifBlank {
                obj.optString("src", "").ifBlank {
                    obj.optString("path", "").ifBlank { obj.optString("file", "") }
                }
            }.trim()
            val fileCues = if (src.isNotEmpty()) {
                loadSubtitleCuesFromSource(src, baseDir, subtitleTextLoader, issues)
            } else {
                emptyList()
            }
            val merged = if (inlineCues.isNotEmpty() && fileCues.isNotEmpty()) fileCues + inlineCues
            else if (fileCues.isNotEmpty()) fileCues
            else inlineCues
            if (merged.isNotEmpty()) out.add(buildSubtitleTrack(obj, merged))
        }
        when (raw) {
            is String -> {
                val src = raw.trim()
                if (src.isNotEmpty()) {
                    val cues = loadSubtitleCuesFromSource(src, baseDir, subtitleTextLoader, issues)
                    if (cues.isNotEmpty()) out.add(SubtitleTrackIr(cues = cues))
                }
            }
            is JSONObject -> parseTrackObj(raw)
            is JSONArray -> {
                val first = raw.optJSONObject(0)
                if (first != null && (first.has("cues") || first.has("items") || first.has("source") || first.has("src") || first.has("path") || first.has("file"))) {
                    for (i in 0 until raw.length()) {
                        val obj = raw.optJSONObject(i) ?: continue
                        parseTrackObj(obj)
                    }
                } else {
                    val cues = parseCuesArray(raw)
                    if (cues.isNotEmpty()) out.add(SubtitleTrackIr(cues = cues))
                }
            }
        }
        return out
    }

    private fun buildSubtitleTrack(obj: JSONObject, cues: List<SubtitleCueIr>): SubtitleTrackIr {
        val yFrac = when {
            obj.has("yFraction") && !obj.isNull("yFraction") -> obj.optDouble("yFraction", 0.86)
            obj.has("yPercent") && !obj.isNull("yPercent") -> {
                val raw = obj.optDouble("yPercent", 86.0)
                if (raw <= 1.0) raw else raw / 100.0
            }
            else -> 0.86
        }.toFloat().coerceIn(0.08f, 0.96f)
        return SubtitleTrackIr(
            cues = cues,
            fontSizePx = obj.optDouble("fontSizePx", obj.optDouble("fontSize", 44.0)).toFloat().coerceIn(16f, 180f),
            colorArgb = parseColorArgb(obj.optString("color", ""), 0xFFFFFFFF.toInt()),
            strokeColorArgb = parseColorArgb(obj.optString("strokeColor", ""), 0xD2000000.toInt()),
            strokeWidthPx = obj.optDouble("strokeWidthPx", 5.0).toFloat().coerceIn(0f, 24f),
            bgColorArgb = parseColorArgb(obj.optString("bgColor", ""), 0x9B000000.toInt()),
            highlightColorArgb = parseColorArgb(obj.optString("highlightColor", ""), 0xFFFFE047.toInt()),
            yFraction = yFrac,
            bold = obj.optBoolean("bold", true),
            karaoke = obj.optBoolean("karaoke", false) || cues.any { it.words.isNotEmpty() },
        )
    }

    private fun parseCuesArray(arr: JSONArray?): List<SubtitleCueIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<SubtitleCueIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val text = obj.optString("text", "").trim()
            if (text.isEmpty()) continue
            val startMs = obj.optLong("startMs", 0L).coerceAtLeast(0L)
            val endMs = obj.optLong("endMs", startMs + 2000L).coerceAtLeast(startMs + 50L)
            val words = ArrayList<SubtitleWordIr>()
            obj.optJSONArray("words")?.let { wa ->
                for (w in 0 until wa.length()) {
                    val wo = wa.optJSONObject(w) ?: continue
                    words.add(
                        SubtitleWordIr(
                            startMs = wo.optLong("startMs", startMs),
                            endMs = wo.optLong("endMs", endMs),
                            charStart = wo.optInt("charStart", 0),
                            charEnd = wo.optInt("charEnd", text.length),
                        ),
                    )
                }
            }
            out.add(SubtitleCueIr(startMs, endMs, text, words))
        }
        return out
    }

    private fun parseLottieJson(arr: JSONArray?, issues: MutableList<LintIssue>): List<LottieLayerIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<LottieLayerIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = obj.optString("src", "").ifBlank {
                obj.optString("path", "").ifBlank { obj.optString("source", "") }
            }.trim()
            if (src.isEmpty()) {
                issues.add(LintIssue("error", "missing-lottie-src", "lottieOverlays[$i] 缺少 source/src/path。"))
                continue
            }
            val explicitRect = parseRectJson(obj.optJSONObject("rect"))
            val scale = obj.optDouble("scale", 1.0).toFloat().coerceIn(0.05f, 4f)
            val anchorX: Float?
            val anchorY: Float?
            val rect: NormalizedRect
            if (explicitRect != null) {
                anchorX = null
                anchorY = null
                rect = explicitRect
            } else {
                // Media3 NDC anchor coordinates: x in [-1, 1] (0 = center, -1 = left, +1 = right),
                // y in [-1, 1] (0 = center, -1 = bottom, +1 = top).
                val ax = obj.optDouble("x", 0.0).toFloat().coerceIn(-1f, 1f)
                val ay = obj.optDouble("y", 0.0).toFloat().coerceIn(-1f, 1f)
                val w = obj.optDouble("w", obj.optDouble("width", scale.toDouble())).toFloat().coerceIn(0.05f, 4f)
                val h = obj.optDouble("h", obj.optDouble("height", scale.toDouble())).toFloat().coerceIn(0.05f, 4f)
                anchorX = ax
                anchorY = ay
                rect = NormalizedRect(
                    x = ((ax + 1f) * 0.5f - w * 0.5f).coerceIn(0f, 1f),
                    y = ((1f - ay) * 0.5f - h * 0.5f).coerceIn(0f, 1f),
                    w = w,
                    h = h,
                )
            }
            out.add(
                LottieLayerIr(
                    src = src,
                    startMs = obj.optLong("startMs", 0L).coerceAtLeast(0L),
                    endMs = obj.optLong("endMs", -1L).takeIf { it > 0L },
                    speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.1f, 16f),
                    rect = rect,
                    anchorX = anchorX,
                    anchorY = anchorY,
                    scale = scale,
                    opacity = obj.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                ),
            )
        }
        return out
    }

    private fun parseColorGradeJson(raw: Any?, issues: MutableList<LintIssue>): ColorGradeIr? {
        return when (raw) {
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return null
                resolveColorGradingPreset(trimmed).also {
                    if (it == null) {
                        issues.add(
                            LintIssue(
                                severity = "warning",
                                rule = "unknown-color-grade",
                                message = "未知的调色预设：'$trimmed'（支持 cinema / warm / warm-daylight / cool / cool-twilight / teal-orange / vivid / noir / vintage / film-fade），已忽略。",
                            ),
                        )
                    }
                }
            }
            is JSONObject -> {
                val presetName = raw.optString("preset", "").trim()
                val preset = if (presetName.isNotEmpty()) {
                    resolveColorGradingPreset(presetName) ?: run {
                        issues.add(
                            LintIssue(
                                severity = "warning",
                                rule = "unknown-color-grade",
                                message = "未知的调色预设：'$presetName'，已回退默认参数。",
                            ),
                        )
                        ColorGradeIr()
                    }
                } else {
                    ColorGradeIr()
                }
                ColorGradeIr(
                    exposure = if (raw.has("exposure")) raw.optDouble("exposure", preset.exposure.toDouble()).toFloat() else preset.exposure,
                    contrast = if (raw.has("contrast")) raw.optDouble("contrast", preset.contrast.toDouble()).toFloat() else preset.contrast,
                    saturation = if (raw.has("saturation")) raw.optDouble("saturation", preset.saturation.toDouble()).toFloat() else preset.saturation,
                    warmth = if (raw.has("warmth")) raw.optDouble("warmth", preset.warmth.toDouble()).toFloat() else preset.warmth,
                    vignette = if (raw.has("vignette")) raw.optDouble("vignette", preset.vignette.toDouble()).toFloat() else preset.vignette,
                    lutPath = raw.optString("lutPath", "").ifBlank { null },
                )
            }
            else -> null
        }
    }

    private fun parseRectJson(obj: JSONObject?): NormalizedRect? {
        if (obj == null) return null
        return NormalizedRect(
            x = obj.optDouble("x", 0.0).toFloat().coerceIn(0f, 1f),
            y = obj.optDouble("y", 0.0).toFloat().coerceIn(0f, 1f),
            w = obj.optDouble("w", obj.optDouble("width", 1.0)).toFloat().coerceIn(0.01f, 4f),
            h = obj.optDouble("h", obj.optDouble("height", 1.0)).toFloat().coerceIn(0.01f, 4f),
        )
    }

    private fun parseElementRect(el: Element, authoredW: Int, authoredH: Int): NormalizedRect? {
        val style = el.attr("style")
        if (style.isBlank()) return null
        fun extractRatio(prop: String, denom: Int): Float? {
            val regex = Regex("""\b$prop\s*:\s*([0-9.]+)(px|%)""", RegexOption.IGNORE_CASE)
            val m = regex.find(style) ?: return null
            val num = m.groupValues[1].toFloatOrNull() ?: return null
            val unit = m.groupValues[2].lowercase(Locale.US)
            return if (unit == "%") (num / 100f).coerceIn(0f, 1f) else (num / denom.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        }
        val x = extractRatio("left", authoredW) ?: return null
        val y = extractRatio("top", authoredH) ?: return null
        val w = extractRatio("width", authoredW) ?: 1f
        val h = extractRatio("height", authoredH) ?: 1f
        return NormalizedRect(x, y, w, h)
    }

    private fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.roundToLong()?.coerceAtLeast(0L)
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()?.let { (it * 1000.0).roundToLong().coerceAtLeast(0L) }
            else -> s.toDoubleOrNull()?.let { v ->
                // HyperFrames attributes use seconds when <= 600 and float/small int, or ms if explicit
                if (v <= 600.0) (v * 1000.0).roundToLong().coerceAtLeast(0L) else v.roundToLong()
            }
        }
    }

    private fun parsePositiveInt(raw: String?): Int? =
        raw?.trim()?.removeSuffix("px")?.toDoubleOrNull()?.roundToInt()?.takeIf { it > 0 }

    private fun parseColorArgb(raw: String?, fallback: Int): Int {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return fallback
        if (s.equals("transparent", ignoreCase = true)) return 0x00000000
        return runCatching { android.graphics.Color.parseColor(s) }.getOrElse {
            // Pure-JVM safe fallback for `#RRGGBB` / `#AARRGGBB` in unit tests!
            val hex = s.removePrefix("#")
            when (hex.length) {
                6 -> (0xFF000000L or hex.toLong(16)).toInt()
                8 -> hex.toLong(16).toInt()
                else -> fallback
            }
        }
    }

    private fun isImagePath(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") ||
            low.endsWith(".webp") || low.endsWith(".bmp") || low.endsWith(".heic")
    }

    private fun parseVariables(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.opt(k)?.toString().orEmpty()
        }
        return out
    }

    private fun inlineLocalAssets(doc: Document, baseDir: File) {
        val baseCanon = runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath)
        for (link in doc.select("link[rel=stylesheet][href]")) {
            val href = link.attr("href").trim()
            if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("//")) continue
            val f = File(baseDir, href)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (fc.startsWith(baseCanon) && f.isFile && f.length() <= 512_000L) {
                link.replaceWith(Element("style").text(f.readText(Charsets.UTF_8)))
            }
        }
        for (script in doc.select("script[src]")) {
            val src = script.attr("src").trim()
            if (src.startsWith("http://") || src.startsWith("https://") || src.startsWith("//")) continue
            val f = File(baseDir, src)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (fc.startsWith(baseCanon) && f.isFile && f.length() <= 1_024_000L) {
                script.removeAttr("src")
                script.text(f.readText(Charsets.UTF_8))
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
                replaced = replaced.replace("{{$k}}", v)
            }
            if (replaced != html) root.html(replaced)
        }
    }

    private fun injectVariablesIntoHead(doc: Document, vars: Map<String, String>) {
        if (vars.isEmpty()) return
        val cssVars = vars.entries.joinToString("") { (k, v) ->
            val safeKey = k.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeVal = v.replace(";", "").replace("}", "")
            if (safeKey.isNotEmpty()) "--hf-$safeKey:$safeVal;" else ""
        }
        val jsonVars = JSONObject(vars).toString()
        doc.head().append("<style>:root{$cssVars}</style><script>window.__hyperframesVars=$jsonVars;</script>")
    }
}
