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

    data class VideoClipIr(
        val id: String,
        val src: String,
        val isImage: Boolean = false,
        val timelineStartMs: Long = 0L,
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
                feed("L:${l.src}:${l.startMs}:${l.endMs}:${l.speed}:${l.rect}:${l.opacity}|")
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

    fun resolveColorGradingPreset(name: String?): ColorGradeIr? {
        return when (name?.trim()?.lowercase(Locale.US)) {
            "cinema", "cinematic", "teal_orange" -> ColorGradeIr(exposure = 0.05f, contrast = 1.12f, saturation = 1.08f, warmth = 0.08f, vignette = 0.28f)
            "warm", "golden" -> ColorGradeIr(exposure = 0.06f, contrast = 1.05f, saturation = 1.12f, warmth = 0.24f, vignette = 0.14f)
            "cool", "nordic", "cyber" -> ColorGradeIr(exposure = -0.02f, contrast = 1.10f, saturation = 1.05f, warmth = -0.22f, vignette = 0.22f)
            "vivid", "pop" -> ColorGradeIr(exposure = 0.04f, contrast = 1.14f, saturation = 1.28f, warmth = 0.04f, vignette = 0.08f)
            "noir", "bw", "monochrome" -> ColorGradeIr(exposure = 0.0f, contrast = 1.25f, saturation = 0.0f, warmth = 0.0f, vignette = 0.35f)
            "vintage", "film" -> ColorGradeIr(exposure = -0.04f, contrast = 0.94f, saturation = 0.84f, warmth = 0.18f, vignette = 0.30f)
            else -> null
        }
    }

    /**
     * Heuristic detector for Tier-1 Static-HTML GPU Promotion:
     * returns true when an HTML overlay contains NO animation/script motion and can therefore
     * be painted ONCE into the resident OES texture and composited at 400+ fps!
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

        val compRoot = doc.selectFirst("[data-composition-id]") ?: doc.body()
        val compId = compRoot?.attr("data-composition-id")?.ifBlank { "root" } ?: "root"
        val authoredW = parsePositiveInt(compRoot?.attr("data-width"))
            ?: parsePositiveInt(overrides?.optString("width")) ?: 1080
        val authoredH = parsePositiveInt(compRoot?.attr("data-height"))
            ?: parsePositiveInt(overrides?.optString("height")) ?: 1920
        val outW = alignEven(overrides?.optInt("width", authoredW)?.takeIf { it > 0 } ?: authoredW)
        val outH = alignEven(overrides?.optInt("height", authoredH)?.takeIf { it > 0 } ?: authoredH)
        val fps = (overrides?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: parsePositiveInt(compRoot?.attr("data-fps"))
            ?: 30).coerceIn(1, 120)

        var declaredDurMs = parseDurationMs(compRoot?.attr("data-duration"))
            ?: overrides?.optLong("durationMs", 0L)?.takeIf { it > 0L }
            ?: 0L

        // Scene slots
        val sceneSlots = ArrayList<SceneSlotIr>()
        var sceneCursor = 0L
        for (el in doc.select("[data-scene-id],[data-clip-id]")) {
            val sid = el.attr("data-scene-id").ifBlank { el.attr("data-clip-id") }.ifBlank { "scene_${sceneSlots.size}" }
            val startMs = parseDurationMs(el.attr("data-start")) ?: sceneCursor
            val durMs = parseDurationMs(el.attr("data-duration")) ?: 3000L
            sceneSlots.add(SceneSlotIr(sid, startMs, durMs))
            sceneCursor = max(sceneCursor, startMs + durMs)
        }

        // Extract <video> elements
        val videoClips = ArrayList<VideoClipIr>()
        for ((idx, el) in doc.select("video").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) {
                issues.add(LintIssue("warning", "empty-video-src", "第 ${idx + 1} 个 <video> 缺少 src 属性。"))
                continue
            }
            val startMs = parseDurationMs(el.attr("data-start")) ?: 0L
            val inMs = parseDurationMs(el.attr("data-in")) ?: parseDurationMs(el.attr("data-trim-start")) ?: 0L
            val outMs = parseDurationMs(el.attr("data-out")) ?: parseDurationMs(el.attr("data-trim-end"))
            val durMs = parseDurationMs(el.attr("data-duration")) ?: outMs?.let { (it - inMs).coerceAtLeast(0L) }
            val muted = el.hasAttr("muted") || el.attr("data-muted") == "true" || el.attr("data-has-audio") == "false"
            val vol = el.attr("data-volume").toFloatOrNull()?.coerceIn(0f, 4f) ?: 1f
            val speed = (el.attr("data-speed").ifBlank { el.attr("data-playback-rate") }).toFloatOrNull()?.coerceIn(0.25f, 8f) ?: 1f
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
            val outMs = parseDurationMs(el.attr("data-out"))
            val durMs = parseDurationMs(el.attr("data-duration")) ?: outMs?.let { (it - inMs).coerceAtLeast(0L) }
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
            audioTracks.addAll(parseAudioTracksJson(arr))
        }
        val subtitleTracks = parseSubtitlesJson(overrides?.opt("subtitles"))
        val lottieLayers = parseLottieJson(overrides?.optJSONArray("lottie"))

        // Determine if there are real HTML graphics beyond bare <video>/<audio> tags
        val clone = doc.body()?.clone()
        clone?.select("video,audio,source,script,style")?.remove()
        val hasVisibleTextOrElements = clone != null &&
            (clone.text().isNotBlank() || clone.select("svg,canvas,img,div,section,h1,h2,h3,p,span").isNotEmpty())
        val hasHtmlGraphics = hasVisibleTextOrElements || videoClips.isEmpty()

        val assembled = doc.outerHtml()
        val staticPromotable = hasHtmlGraphics && isHtmlStaticPromotable(assembled)

        val finalDurationMs = max(declaredDurMs, max(sceneCursor, overrides?.optLong("durationMs", 0L) ?: 0L))
            .let { if (it <= 0L) 5000L else it }

        val outObj = overrides?.optJSONObject("output")
        val container = (outObj?.optString("container", "") ?: overrides?.optString("container", "")).orEmpty()
            .ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (outObj?.optString("quality", "") ?: overrides?.optString("quality", "")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val globalGrade = parseColorGradeJson(overrides?.opt("colorGrade"))
            ?: resolveColorGradingPreset(compRoot?.attr("data-grade"))

        return TimelineIr(
            compositionId = compId,
            width = outW,
            height = outH,
            authoredWidth = authoredW,
            authoredHeight = authoredH,
            fps = fps,
            durationMs = finalDurationMs,
            container = container,
            videoMime = (outObj?.optString("videoMime", "") ?: overrides?.optString("videoMime", "")).orEmpty().ifBlank { null },
            audioMime = (outObj?.optString("audioMime", "") ?: overrides?.optString("audioMime", "")).orEmpty().ifBlank { null },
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
        )
    }

    // ----------------------------------------- Declarative Timeline JSON Parser ----

    fun parseTimelineJson(spec: JSONObject): TimelineIr {
        val issues = ArrayList<LintIssue>()
        val outObj = spec.optJSONObject("output")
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
                    issues.add(LintIssue("error", "missing-clip-src", "clips[$i] 缺少 src/path。"))
                    continue
                }
                val isImage = obj.optBoolean("isImage", false) || isImagePath(src)
                val startMs = if (obj.has("timelineStartMs")) obj.optLong("timelineStartMs", cursorMs)
                else if (obj.has("startMs")) obj.optLong("startMs", cursorMs)
                else cursorMs
                val inMs = obj.optLong("inMs", obj.optLong("trimStartMs", 0L)).coerceAtLeast(0L)
                val outMs = when {
                    obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", -1L).takeIf { it > inMs }
                    obj.has("trimEndMs") && !obj.isNull("trimEndMs") -> obj.optLong("trimEndMs", -1L).takeIf { it > inMs }
                    else -> null
                }
                val durMs = when {
                    obj.has("durationMs") && !obj.isNull("durationMs") -> obj.optLong("durationMs", 0L).takeIf { it > 0L }
                    outMs != null -> (outMs - inMs).coerceAtLeast(1L)
                    isImage -> 3000L
                    else -> null
                }
                val transObj = obj.optJSONObject("transition")
                val transition = if (transObj != null) {
                    TransitionIr(
                        type = transObj.optString("type", "fade"),
                        durationMs = transObj.optLong("durationMs", 400L).coerceIn(50L, 4000L),
                    )
                } else {
                    obj.optString("transition", "").trim().takeIf { it.isNotEmpty() }?.let { TransitionIr(type = it) }
                }
                val clip = VideoClipIr(
                    id = obj.optString("id", "clip_$i"),
                    src = src,
                    isImage = isImage,
                    timelineStartMs = startMs.coerceAtLeast(0L),
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 8f),
                    hasAudio = !obj.optBoolean("muted", false) && obj.optBoolean("hasAudio", !isImage),
                    volume = obj.optDouble("volume", 1.0).toFloat().coerceIn(0f, 4f),
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    transition = transition,
                    rect = parseRectJson(obj.optJSONObject("rect")),
                    zIndex = obj.optInt("zIndex", 0),
                    opacity = obj.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                    cornerRadiusPx = obj.optDouble("cornerRadiusPx", 0.0).toFloat().coerceAtLeast(0f),
                    colorGrade = parseColorGradeJson(obj.opt("colorGrade")),
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }
        }

        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"))
        val subtitleTracks = parseSubtitlesJson(spec.opt("subtitles"))
        val lottieLayers = parseLottieJson(spec.optJSONArray("lottie") ?: spec.optJSONArray("lottieLayers"))
        val globalGrade = parseColorGradeJson(spec.opt("colorGrade") ?: spec.opt("globalColorGrade"))

        val explicitDur = spec.optLong("durationMs", 0L)
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val subEnd = subtitleTracks.flatMap { it.cues }.maxOfOrNull { it.endMs } ?: 0L
        val finalDur = max(explicitDur, max(cursorMs, max(audioEnd, subEnd))).let { if (it <= 0L) 3000L else it }

        if (videoClips.isEmpty() && audioTracks.isEmpty() && subtitleTracks.isEmpty() && lottieLayers.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨、字幕或 HTML 工程。"))
        }

        val container = (outObj?.optString("container", "") ?: spec.optString("container", "")).orEmpty()
            .ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (outObj?.optString("quality", "") ?: spec.optString("quality", "")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)

        return TimelineIr(
            compositionId = spec.optString("compositionId", "timeline"),
            width = width,
            height = height,
            authoredWidth = width,
            authoredHeight = height,
            fps = fps,
            durationMs = finalDur,
            container = container,
            videoMime = (outObj?.optString("videoMime", "") ?: spec.optString("videoMime", "")).orEmpty().ifBlank { null },
            audioMime = (outObj?.optString("audioMime", "") ?: spec.optString("audioMime", "")).orEmpty().ifBlank { null },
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
        )
    }

    // ----------------------------------------- Internal Parsing Helpers ----

    private fun parseAudioTracksJson(arr: JSONArray?): List<AudioTrackIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioTrackIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = obj.optString("src", "").ifBlank { obj.optString("path", "").ifBlank { obj.optString("source", "") } }.trim()
            if (src.isEmpty()) continue
            val inMs = obj.optLong("inMs", obj.optLong("trimStartMs", 0L)).coerceAtLeast(0L)
            val outMs = obj.optLong("outMs", obj.optLong("trimEndMs", -1L)).takeIf { it > inMs }
            val durMs = obj.optLong("durationMs", -1L).takeIf { it > 0L } ?: outMs?.let { it - inMs }
            out.add(
                AudioTrackIr(
                    id = obj.optString("id", "audio_$i"),
                    src = src,
                    timelineStartMs = obj.optLong("timelineStartMs", obj.optLong("startMs", 0L)).coerceAtLeast(0L),
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = obj.optDouble("volume", 1.0).toFloat().coerceIn(0f, 4f),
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

    private fun parseSubtitlesJson(raw: Any?): List<SubtitleTrackIr> {
        if (raw == null) return emptyList()
        val out = ArrayList<SubtitleTrackIr>()
        when (raw) {
            is JSONObject -> {
                val cues = parseCuesArray(raw.optJSONArray("cues") ?: raw.optJSONArray("items"))
                if (cues.isNotEmpty()) out.add(buildSubtitleTrack(raw, cues))
            }
            is JSONArray -> {
                // Either array of SubtitleTrack objects OR flat array of cue objects
                val first = raw.optJSONObject(0)
                if (first != null && (first.has("cues") || first.has("items"))) {
                    for (i in 0 until raw.length()) {
                        val obj = raw.optJSONObject(i) ?: continue
                        val cues = parseCuesArray(obj.optJSONArray("cues") ?: obj.optJSONArray("items"))
                        if (cues.isNotEmpty()) out.add(buildSubtitleTrack(obj, cues))
                    }
                } else {
                    val cues = parseCuesArray(raw)
                    if (cues.isNotEmpty()) out.add(SubtitleTrackIr(cues = cues))
                }
            }
        }
        return out
    }

    private fun buildSubtitleTrack(obj: JSONObject, cues: List<SubtitleCueIr>): SubtitleTrackIr = SubtitleTrackIr(
        cues = cues,
        fontSizePx = obj.optDouble("fontSizePx", obj.optDouble("fontSize", 44.0)).toFloat().coerceIn(16f, 180f),
        colorArgb = parseColorArgb(obj.optString("color", ""), 0xFFFFFFFF.toInt()),
        strokeColorArgb = parseColorArgb(obj.optString("strokeColor", ""), 0xD2000000.toInt()),
        strokeWidthPx = obj.optDouble("strokeWidthPx", 5.0).toFloat().coerceIn(0f, 24f),
        bgColorArgb = parseColorArgb(obj.optString("bgColor", ""), 0x9B000000.toInt()),
        highlightColorArgb = parseColorArgb(obj.optString("highlightColor", ""), 0xFFFFE047.toInt()),
        yFraction = obj.optDouble("yFraction", 0.86).toFloat().coerceIn(0.08f, 0.96f),
        bold = obj.optBoolean("bold", true),
        karaoke = obj.optBoolean("karaoke", false) || cues.any { it.words.isNotEmpty() },
    )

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

    private fun parseLottieJson(arr: JSONArray?): List<LottieLayerIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<LottieLayerIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = obj.optString("src", "").ifBlank { obj.optString("path", "") }.trim()
            if (src.isEmpty()) continue
            out.add(
                LottieLayerIr(
                    src = src,
                    startMs = obj.optLong("startMs", 0L).coerceAtLeast(0L),
                    endMs = obj.optLong("endMs", -1L).takeIf { it > 0L },
                    speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.1f, 16f),
                    rect = parseRectJson(obj.optJSONObject("rect")) ?: NormalizedRect(),
                    opacity = obj.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                ),
            )
        }
        return out
    }

    private fun parseColorGradeJson(raw: Any?): ColorGradeIr? {
        return when (raw) {
            is String -> resolveColorGradingPreset(raw)
            is JSONObject -> {
                val preset = resolveColorGradingPreset(raw.optString("preset", "")) ?: ColorGradeIr()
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
            w = obj.optDouble("w", obj.optDouble("width", 1.0)).toFloat().coerceIn(0.01f, 1f),
            h = obj.optDouble("h", obj.optDouble("height", 1.0)).toFloat().coerceIn(0.01f, 1f),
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
