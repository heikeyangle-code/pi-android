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
import kotlin.math.min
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
 *   input, and `MediaCodec` H.264/HEVC encoding.
 * - **HyperFrames v0.10.82 (HTML/CSS/SVG/GSAP/Lottie/WebGL + 461 offline components)**: unified
 *   Chromium + WebCodecs compositing with full sub-compositions, variables, WebGL VFX/color grading,
 *   Web Audio FX baking, sub-frame motion blur, typography, captions, transitions, and motion.
 */
object StudioTimelineIr {

    enum class RenderTier(val id: String) {
        /** Media3 lossless stream copy / concat / remux (zero re-encode). */
        TIER_0_PASSTHROUGH("tier0_passthrough"),
        /** Media3 hardware `<video>` decode + audio mix + optional single-paint static HTML texture + MediaCodec encode. */
        TIER_1_MEDIA3_HARDWARE("tier1_media3_hardware"),
        /** Unified Chromium + WebCodecs `<video>` & HTML/CSS/WebGL compositing + Media3 hardware audio mix & MediaCodec encode. */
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

    data class MotionBlurConfig(
        val enabled: Boolean = false,
        val shutterDeg: Float = 240f,
        val phaseDeg: Float = -120f,
        val samples: Int = 8,
        val blend: String = "srgb",
        val tier: String = "auto",
    ) {
        fun fingerprint(): String = "MB:$enabled:$shutterDeg:$phaseDeg:$samples:$blend:$tier"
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
        val speedSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList(),
        val maintainPitch: Boolean = true,
        val flattenSlowMotion: Boolean = false,
        val hasAudio: Boolean = true,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val rect: NormalizedRect? = null,
        val fit: String = "contain",
        val alpha: Float = 1f,
        val rotationDegrees: Float = 0f,
        val videoFadeInMs: Long = 0L,
        val videoFadeOutMs: Long = 0L,
        val rectKeyframes: List<StudioMedia3Effects.PipKeyframe> = emptyList(),
        val zIndex: Int = 0,
        val loop: Boolean = false,
        val videoEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
        val volumeAutomation: List<StudioMedia3Effects.VolumeAutomationPoint> = emptyList(),
        val audioFxChainJson: String? = null,
        val audioFxAutomationJson: String? = null,
    )

    data class AudioTrackIr(
        val id: String,
        val src: String,
        val timelineStartMs: Long = 0L,
        val inMs: Long = 0L,
        val outMs: Long? = null,
        val durationMs: Long? = null,
        val speed: Float = 1f,
        val speedSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList(),
        val maintainPitch: Boolean = true,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val loop: Boolean = false,
        val autoDuck: Boolean = false,
        val duckDb: Double = -14.0,
        val duckWindowsMs: List<LongRange> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
        val volumeAutomation: List<StudioMedia3Effects.VolumeAutomationPoint> = emptyList(),
        val audioFxChainJson: String? = null,
        val audioFxAutomationJson: String? = null,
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
        val hasExplicitFps: Boolean = false,
        val durationMs: Long = 3000L,
        val hasExplicitDuration: Boolean = true,
        val container: String = "mp4",
        val hasExplicitContainer: Boolean = false,
        val videoMime: String? = null,
        val audioMime: String? = null,
        val quality: String = "balanced",
        val bitrate: Int = 0,
        val audioBitrate: Int = 0,
        val targetSizeMb: Double? = null,
        val backgroundColorArgb: Int = 0xFF000000.toInt(),
        val fit: String = "contain",
        val hdrMode: String = "auto",
        val iFrameIntervalSec: Float? = null,
        val maxBFrames: Int? = null,
        val portraitEncoding: Boolean = false,
        val retainUltraHdr: Boolean = false,
        val resumeFromPath: String? = null,
        val videoClips: List<VideoClipIr> = emptyList(),
        val audioTracks: List<AudioTrackIr> = emptyList(),
        val videoEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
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
        val usesOverrideClips: Boolean = false,
        val motionBlur: MotionBlurConfig? = null,
        val masterAudioFxChainJson: String? = null,
    ) {
        fun hasBlockingErrors(): Boolean = issues.any { it.severity == "error" }

        fun contentFingerprint(): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun feed(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
            feed("$compositionId|$width|$height|$authoredWidth|$authoredHeight|$fps|$durationMs|$container|$videoMime|$audioMime|$quality|$bitrate|$audioBitrate|$targetSizeMb|$backgroundColorArgb|$fit|$hdrMode|$iFrameIntervalSec|$maxBFrames|$portraitEncoding|$retainUltraHdr|$hasHtmlGraphics|$htmlIsStaticPromotable|$staticHtmlFadeInMs|$staticHtmlFadeOutMs|$usesOverrideClips|${motionBlur?.fingerprint()}|$masterAudioFxChainJson|")
            for (c in videoClips) {
                feed("V:${c.id}:${c.src}:${c.isImage}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.maintainPitch}:${c.flattenSlowMotion}:${c.hasAudio}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.rect}:${c.fit}:${c.alpha}:${c.rotationDegrees}:${c.videoFadeInMs}:${c.videoFadeOutMs}:${c.zIndex}:${c.loop}:${c.audioFxChainJson}:${c.audioFxAutomationJson}|")
                for (pk in c.rectKeyframes) feed("PK:$pk|")
                for (sp in c.speedSegments) feed("${sp.fingerprint()}|")
                for (ve in c.videoEffects) feed("${ve.fingerprint()}|")
                for (ae in c.audioEffects) feed("${ae.fingerprint()}|")
                for (vp in c.volumeAutomation) feed("VA:${vp.fingerprint()}|")
            }
            for (a in audioTracks) {
                feed("A:${a.id}:${a.src}:${a.timelineStartMs}:${a.inMs}:${a.outMs}:${a.durationMs}:${a.speed}:${a.maintainPitch}:${a.volume}:${a.fadeInMs}:${a.fadeOutMs}:${a.loop}:${a.autoDuck}:${a.duckDb}:${a.duckWindowsMs}:${a.audioFxChainJson}:${a.audioFxAutomationJson}|")
                for (sp in a.speedSegments) feed("${sp.fingerprint()}|")
                for (ae in a.audioEffects) feed("${ae.fingerprint()}|")
                for (vp in a.volumeAutomation) feed("VA:${vp.fingerprint()}|")
            }
            for (ve in videoEffects) feed("G${ve.fingerprint()}|")
            for (ae in audioEffects) feed("G${ae.fingerprint()}|")
            assembledHtml?.let {
                feed("H:${it.length}:")
                md.update(it.toByteArray(Charsets.UTF_8))
                feed("|")
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(24)
        }
    }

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
        val width = StudioTimelineParsingHelpers.alignEven(
            (outObj?.optInt("width", 0)?.takeIf { it > 0 }
                ?: spec.optInt("width", 0).takeIf { it > 0 }
                ?: 1080),
        )
        val height = StudioTimelineParsingHelpers.alignEven(
            (outObj?.optInt("height", 0)?.takeIf { it > 0 }
                ?: spec.optInt("height", 0).takeIf { it > 0 }
                ?: 1920),
        )
        val explicitFps = outObj?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: spec.optInt("fps", 0).takeIf { it > 0 }
        val fps = (explicitFps ?: 30).coerceIn(1, 120)

        StudioTimelineParsingHelpers.warnDeprecatedVisualFields(spec, issues)

        val rawTimelineFit = (StudioTimelineParsingHelpers.optNonNullString(outObj, "fit")
            ?: StudioTimelineParsingHelpers.optNonNullString(spec, "fit"))?.lowercase(Locale.US)
        val timelineFit = when {
            rawTimelineFit == null -> "contain"
            rawTimelineFit in setOf("contain", "cover", "stretch") -> rawTimelineFit
            else -> {
                issues.add(LintIssue("error", "invalid-fit-mode", "不支持的画幅适配模式 fit：'$rawTimelineFit'（支持 contain / cover / stretch）。"))
                "contain"
            }
        }

        val clipsArr = spec.optJSONArray("videoClips")
            ?: spec.optJSONArray("clips")
            ?: spec.optJSONArray("video")
        val parsedClips = parseVideoClipsJson(clipsArr, issues, defaultFit = timelineFit)
        val videoClips = parsedClips.clips
        val cursorMs = parsedClips.cursorMs

        if (videoClips.size > 1 && videoClips.any { it.flattenSlowMotion }) {
            issues.add(
                LintIssue(
                    severity = "error",
                    rule = "flatten-slow-motion-multi-clip",
                    message = "flattenSlowMotion 仅支持单片段 Composition（Media3 EditedMediaItem 限制），当前包含 ${videoClips.size} 个视频片段。",
                    fix = "请单独对慢动作素材开启 flattenSlowMotion 导出后再拼接。",
                ),
            )
        }
        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"), issues)
        val globalVideoEffects = StudioMedia3Effects.parseVideoEffects(spec.optJSONArray("effects"), "effects", issues)
        val globalAudioEffects = StudioMedia3Effects.parseAudioEffects(spec.optJSONArray("audioEffects"), "audioEffects", issues)
        val hdrMode = StudioTimelineParsingHelpers.normalizeHdrMode(StudioTimelineParsingHelpers.optNonNullString(outObj, "hdrMode") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "hdrMode"))
        val iFrameIntervalSec = (StudioTimelineParsingHelpers.optPositiveDouble(outObj, "iFrameIntervalSec") ?: StudioTimelineParsingHelpers.optPositiveDouble(spec, "iFrameIntervalSec"))
            ?.toFloat()?.coerceIn(0.5f, 30f)
        val maxBFrames = StudioTimelineParsingHelpers.parseOptionalNonNegativeInt(outObj, "maxBFrames") ?: StudioTimelineParsingHelpers.parseOptionalNonNegativeInt(spec, "maxBFrames")
        val portraitEncoding = outObj?.optBoolean("portraitEncoding", false) == true || spec.optBoolean("portraitEncoding", false)
        val retainUltraHdr = outObj?.optBoolean("retainUltraHdr", false) == true || spec.optBoolean("retainUltraHdr", false)
        val resumeFromPath = StudioTimelineParsingHelpers.optNonNullString(outObj, "resumeFromPath") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "resumeFromPath")

        val explicitDur = StudioTimelineParsingHelpers.optPositiveLong(outObj, "durationMs") ?: StudioTimelineParsingHelpers.optPositiveLong(spec, "durationMs")
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val finalDur = when {
            explicitDur != null -> explicitDur
            videoClips.isNotEmpty() -> cursorMs.coerceAtLeast(100L)
            else -> if (audioEnd > 0L) audioEnd else 3000L
        }

        if (videoClips.isEmpty() && audioTracks.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨或 HyperFrames HTML 工程。"))
        }

        val rawContainer = StudioTimelineParsingHelpers.optNonNullString(outObj, "container") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (StudioTimelineParsingHelpers.optNonNullString(outObj, "quality") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (StudioTimelineParsingHelpers.optNonNullString(outObj, "videoMime") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "videoMime")).orEmpty().trim()
        val normVideoMime = StudioTimelineParsingHelpers.normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (StudioTimelineParsingHelpers.optNonNullString(outObj, "audioMime") ?: StudioTimelineParsingHelpers.optNonNullString(spec, "audioMime")).orEmpty().trim()
        val normAudioMime = StudioTimelineParsingHelpers.normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        val isAudioOnlyContainer = container in setOf("m4a", "aac", "ogg", "wav")
        val hasVideoSkipSilence = videoClips.isNotEmpty() && !isAudioOnlyContainer && (
            globalAudioEffects.any { it.type == "skip_silence" } ||
                videoClips.any { c -> c.audioEffects.any { it.type == "skip_silence" } }
            )
        if (hasVideoSkipSilence) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "skip-silence-av-desync",
                    message = "在含视频轨道的时间线上使用 skip_silence 会缩短音频时长但不会同步裁剪视频帧，可能导致音画不同步。",
                    fix = "仅在纯音频导出（container: m4a/wav/ogg）或配音轨使用 skip_silence；视频气口剪辑请改用 clips 分段 inMs/outMs 裁剪。",
                ),
            )
        }

        return TimelineIr(
            compositionId = StudioTimelineParsingHelpers.optNonNullString(spec, "compositionId") ?: "timeline",
            width = width,
            height = height,
            authoredWidth = width,
            authoredHeight = height,
            fps = fps,
            hasExplicitFps = explicitFps != null,
            durationMs = finalDur,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = StudioTimelineParsingHelpers.optPositiveInt(outObj, "bitrate") ?: StudioTimelineParsingHelpers.optPositiveInt(spec, "bitrate") ?: 0,
            audioBitrate = StudioTimelineParsingHelpers.optPositiveInt(outObj, "audioBitrate") ?: StudioTimelineParsingHelpers.optPositiveInt(spec, "audioBitrate") ?: 0,
            targetSizeMb = StudioTimelineParsingHelpers.optPositiveDouble(outObj, "targetSizeMb") ?: StudioTimelineParsingHelpers.optPositiveDouble(spec, "targetSizeMb"),
            backgroundColorArgb = StudioTimelineParsingHelpers.parseColorArgb(StudioTimelineParsingHelpers.optNonNullString(spec, "backgroundColor"), 0xFF000000.toInt()),
            fit = timelineFit,
            hdrMode = hdrMode,
            iFrameIntervalSec = iFrameIntervalSec,
            maxBFrames = maxBFrames?.coerceIn(0, 8),
            portraitEncoding = portraitEncoding,
            retainUltraHdr = retainUltraHdr,
            resumeFromPath = resumeFromPath,
            videoClips = videoClips,
            audioTracks = audioTracks,
            videoEffects = globalVideoEffects,
            audioEffects = globalAudioEffects,
            assembledHtml = null,
            hasHtmlGraphics = false,
            htmlIsStaticPromotable = false,
            issues = issues,
            sourceKind = "timeline",
            hasExplicitSize = hasExplicitSize,
        )
    }

    // ----------------------------------------- Internal Parsing Helpers ----


    internal data class ParsedVideoClips(
        val clips: List<VideoClipIr>,
        val cursorMs: Long,
        val allHaveDuration: Boolean,
    )

    internal fun parseVideoClipsJson(
        clipsArr: JSONArray?,
        issues: MutableList<LintIssue>,
        defaultFit: String = "contain",
    ): ParsedVideoClips {
        val videoClips = ArrayList<VideoClipIr>()
        var cursorMs = 0L
        var allHaveDuration = true
        if (clipsArr != null) {
            for (i in 0 until clipsArr.length()) {
                val obj = clipsArr.optJSONObject(i) ?: continue
                val src = (StudioTimelineParsingHelpers.optNonNullString(obj, "src")
                    ?: StudioTimelineParsingHelpers.optNonNullString(obj, "path")
                    ?: StudioTimelineParsingHelpers.optNonNullString(obj, "source")).orEmpty().trim()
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
                val isImage = obj.optBoolean("isImage", false) || StudioTimelineParsingHelpers.isImagePath(src)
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
                val explicitDurMs = StudioTimelineParsingHelpers.optPositiveLong(obj, "durationMs")
                val clipAuto = StudioTimelineParsingHelpers.parseAutomationFromJsonObject(
                    containerObj = obj,
                    scope = "clips[$i]",
                    allowRate = !isImage,
                    issues = issues,
                )
                val parsedSpeedSegments = if (isImage) {
                    emptyList()
                } else {
                    StudioMedia3Effects.parseSpeedSegments(obj.optJSONArray("speedSegments"), "clips[$i].speedSegments", issues)
                }
                val speedSegments = if (parsedSpeedSegments.isNotEmpty()) parsedSpeedSegments else clipAuto.rateSegments
                val outMs: Long? = when {
                    rawOutMs != null && rawOutMs > inMs -> rawOutMs
                    !isImage && explicitDurMs != null -> inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                        outputLocalMs = explicitDurMs,
                        baseSpeed = speed,
                        segments = speedSegments,
                    ).coerceAtLeast(1L)
                    else -> null
                }
                val flattenSlowMotion = obj.optBoolean("flattenSlowMotion", false)
                if (flattenSlowMotion && (inMs > 0L || rawOutMs != null || explicitDurMs != null)) {
                    issues.add(
                        LintIssue(
                            severity = "error",
                            rule = "flatten-slow-motion-with-trim",
                            message = "clips[$i] 的 flattenSlowMotion 与裁剪（inMs/outMs/durationMs）不可同时使用（Media3 EditedMediaItem 限制）。",
                            fix = "如需展开慢动作元数据，请去掉裁剪参数先导出，或先保留原始帧率裁剪。",
                        ),
                    )
                }
                val clipVideoEffects = StudioMedia3Effects.parseVideoEffects(obj.optJSONArray("effects"), "clips[$i].effects", issues)
                val clipAudioEffects = StudioMedia3Effects.parseAudioEffects(obj.optJSONArray("audioEffects"), "clips[$i].audioEffects", issues)
                val durMs: Long? = when {
                    explicitDurMs != null -> explicitDurMs
                    outMs != null -> StudioMedia3Effects.computeSpeedMappedDurationMs(
                        rawDurationMs = (outMs - inMs).coerceAtLeast(1L),
                        baseSpeed = speed,
                        segments = speedSegments,
                    )
                    isImage -> 3000L
                    else -> null
                }
                if (durMs == null) allHaveDuration = false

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

                val clipRect = StudioTimelineParsingHelpers.parseRectJson(obj.optJSONObject("rect"))
                val rawClipFit = StudioTimelineParsingHelpers.optNonNullString(obj, "fit")?.lowercase(Locale.US)
                val clipFit = when {
                    rawClipFit == null -> defaultFit
                    rawClipFit in setOf("contain", "cover", "stretch") -> rawClipFit
                    else -> {
                        issues.add(LintIssue("error", "invalid-fit-mode", "clips[$i] 不支持的画幅适配模式 fit：'$rawClipFit'（支持 contain / cover / stretch）。"))
                        defaultFit
                    }
                }
                val clipAlpha = obj.optDouble("alpha", 1.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 1f
                val clipRotDeg = obj.optDouble("rotationDegrees", 0.0).takeIf { it.isFinite() }?.toFloat() ?: 0f
                val clipVideoFadeInMs = obj.optLong("videoFadeInMs", 0L).coerceAtLeast(0L)
                val clipVideoFadeOutMs = obj.optLong("videoFadeOutMs", 0L).coerceAtLeast(0L)
                val rectKeyframes = StudioMedia3Effects.parsePipKeyframes(
                    arr = obj.optJSONArray("rectKeyframes") ?: obj.optJSONArray("pipKeyframes"),
                    baseRect = clipRect,
                    baseAlpha = clipAlpha,
                    baseRot = clipRotDeg,
                    scope = "clips[$i].rectKeyframes",
                    issues = issues,
                )

                val clip = VideoClipIr(
                    id = StudioTimelineParsingHelpers.optNonNullString(obj, "id") ?: "clip_$i",
                    src = src,
                    isImage = isImage,
                    timelineStartMs = timelineStartMs,
                    hasExplicitTimelineStart = hasExplicitTimelineStart,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    hasExplicitDuration = explicitDurMs != null,
                    speed = speed,
                    speedSegments = speedSegments,
                    maintainPitch = obj.optBoolean("maintainPitch", true),
                    flattenSlowMotion = flattenSlowMotion,
                    hasAudio = !muted && obj.optBoolean("hasAudio", !isImage),
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    rect = clipRect,
                    fit = clipFit,
                    alpha = clipAlpha,
                    rotationDegrees = clipRotDeg,
                    videoFadeInMs = clipVideoFadeInMs,
                    videoFadeOutMs = clipVideoFadeOutMs,
                    rectKeyframes = rectKeyframes,
                    zIndex = obj.optInt("zIndex", 0),
                    loop = obj.optBoolean("loop", false),
                    videoEffects = clipVideoEffects,
                    audioEffects = clipAudioEffects,
                    volumeAutomation = clipAuto.volumePoints,
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }
        }
        return ParsedVideoClips(
            clips = videoClips,
            cursorMs = cursorMs,
            allHaveDuration = videoClips.isNotEmpty() && allHaveDuration,
        )
    }


    internal fun parseAudioTracksJson(arr: JSONArray?, issues: MutableList<LintIssue>): List<AudioTrackIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioTrackIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = (StudioTimelineParsingHelpers.optNonNullString(obj, "src")
                ?: StudioTimelineParsingHelpers.optNonNullString(obj, "path")
                ?: StudioTimelineParsingHelpers.optNonNullString(obj, "source")).orEmpty().trim()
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
            val explicitDur = StudioTimelineParsingHelpers.optPositiveLong(obj, "durationMs")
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
            val speed = (obj.optDouble("speed", Double.NaN).takeIf { it.isFinite() }
                ?: obj.optDouble("playbackRate", 1.0).takeIf { it.isFinite() }
                ?: 1.0).toFloat().coerceIn(0.25f, 8f)
            val maintainPitch = obj.optBoolean("maintainPitch", true)
            val duckWindows = StudioTimelineParsingHelpers.parseDuckWindows(obj.optJSONArray("duckWindows"), "audioTracks[$i]", issues)
            val trackAudioEffects = StudioMedia3Effects.parseAudioEffects(obj.optJSONArray("audioEffects"), "audioTracks[$i].audioEffects", issues)
            val trackAuto = StudioTimelineParsingHelpers.parseAutomationFromJsonObject(
                containerObj = obj,
                scope = "audioTracks[$i]",
                allowRate = true,
                issues = issues,
            )
            val parsedSpeedSegments = StudioMedia3Effects.parseSpeedSegments(obj.optJSONArray("speedSegments"), "audioTracks[$i].speedSegments", issues)
            val speedSegments = if (parsedSpeedSegments.isNotEmpty()) parsedSpeedSegments else trackAuto.rateSegments
            out.add(
                AudioTrackIr(
                    id = StudioTimelineParsingHelpers.optNonNullString(obj, "id") ?: "audio_$i",
                    src = src,
                    timelineStartMs = timelineStartMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    speed = speed,
                    speedSegments = speedSegments,
                    maintainPitch = maintainPitch,
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    loop = obj.optBoolean("loop", false),
                    autoDuck = obj.optBoolean("autoDuck", false) || duckWindows.isNotEmpty(),
                    duckDb = obj.optDouble("duckDb", -14.0).takeIf { it.isFinite() }?.coerceIn(-36.0, 0.0) ?: -14.0,
                    duckWindowsMs = duckWindows,
                    audioEffects = trackAudioEffects,
                    volumeAutomation = trackAuto.volumePoints,
                ),
            )
        }
        return out
    }

}
