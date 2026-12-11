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
        val rect: NormalizedRect? = null,
        val zIndex: Int = 0,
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
            feed("$compositionId|$width|$height|$fps|$durationMs|$container|$videoMime|$audioMime|$quality|$bitrate|$audioBitrate|$targetSizeMb|$backgroundColorArgb|")
            for (c in videoClips) {
                feed("V:${c.id}:${c.src}:${c.isImage}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.hasAudio}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.rect}:${c.zIndex}|")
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

    /**
     * Heuristic detector for Tier-1 Static-HTML GPU Promotion:
     * returns true when an HTML overlay contains NO animation/script motion and NO timed clips
     * (`data-start`), so it can be painted ONCE into the resident OES texture and composited at full hardware speed.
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

        // Extract <video> elements for Media3 hardware decode (supports parent .clip inheritance)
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
                val src = obj.optString("src", "").ifBlank { obj.optString("path", "").ifBlank { obj.optString("source", "") } }.trim()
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
                val speed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 8f)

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
                    rect = parseRectJson(obj.optJSONObject("rect")),
                    zIndex = obj.optInt("zIndex", 0),
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }
        }

        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"), issues)

        val explicitDur = (outObj?.optLong("durationMs", 0L)?.takeIf { it > 0L }
            ?: spec.optLong("durationMs", 0L).takeIf { it > 0L })
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val finalDur = when {
            explicitDur != null -> explicitDur
            videoClips.isNotEmpty() -> cursorMs.coerceAtLeast(100L)
            else -> if (audioEnd > 0L) audioEnd else 3000L
        }

        if (videoClips.isEmpty() && audioTracks.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨或 HyperFrames HTML 工程。"))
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
            val duckWindows = parseDuckWindows(obj.optJSONArray("duckWindows"))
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
                    autoDuck = obj.optBoolean("autoDuck", false) || duckWindows.isNotEmpty(),
                    duckDb = obj.optDouble("duckDb", -14.0).coerceIn(-36.0, 0.0),
                    duckWindowsMs = duckWindows,
                ),
            )
        }
        return out
    }

    private fun parseDuckWindows(arr: JSONArray?): List<LongRange> {
        if (arr == null) return emptyList()
        val out = ArrayList<LongRange>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val s = o.optLong("startMs", -1L)
            val e = o.optLong("endMs", -1L)
            if (s >= 0L && e > s) out.add(LongRange(s, e))
        }
        return out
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
