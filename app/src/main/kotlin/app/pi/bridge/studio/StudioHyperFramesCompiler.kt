package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import org.jsoup.nodes.Document
import kotlin.math.abs

/**
 * HyperFrames HTML compiler: parses `<video>`, `<audio>`, `data-start`/`data-duration`,
 * `data-automation`, `data-duck-windows`, CSS canvas dimensions, and variable bindings
 * into a strongly-typed [StudioTimelineIr.TimelineIr].
 */
internal object StudioHyperFramesCompiler {

    /**
     * Compiles a HyperFrames HTML document into [StudioTimelineIr.TimelineIr].
     * Extracts `<video>` clips for Media3 hardware decoding and `<audio>` tracks for Media3 mixing,
     * while routing all HTML/CSS/SVG/GSAP/Lottie/WebGL visuals through the zero-copy WebView OES layer.
     */
    fun compileHyperFramesHtml(
        html: String,
        baseDir: File? = null,
        overrides: JSONObject? = null,
    ): StudioTimelineIr.TimelineIr {
        val doc: Document = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)
        val issues = ArrayList<StudioTimelineIr.LintIssue>()
        val overrideVars = StudioTimelineParsingHelpers.parseVariables(overrides?.optJSONObject("variables") ?: overrides?.optJSONObject("vars"))

        // Inline relative <script src> and <link rel="stylesheet"> if baseDir exists
        if (baseDir != null) {
            StudioTimelineParsingHelpers.inlineLocalAssets(doc, baseDir)
        }

        // Merge root declared `data-composition-variables` defaults with runtime overrides
        val htmlElEarly = doc.selectFirst("html")
        val topCompEarly = doc.selectFirst("[data-composition-id]")
        val declaredDefaults = LinkedHashMap<String, String>()
        declaredDefaults.putAll(StudioSubCompositionAssembler.parseDeclaredVariableDefaults(htmlElEarly))
        declaredDefaults.putAll(StudioSubCompositionAssembler.parseDeclaredVariableDefaults(topCompEarly))
        val vars = LinkedHashMap<String, String>(declaredDefaults)
        vars.putAll(overrideVars)
        val declaredSources = LinkedHashMap<String, String>()
        for (k in declaredDefaults.keys) declaredSources[k] = if (k in overrideVars) "override" else "default"
        for (k in overrideVars.keys) if (k !in declaredSources) declaredSources[k] = "override"

        // Recursively assemble external `<div data-composition-src="...">` sub-compositions BEFORE
        // static-check, timing resolution, and media extraction so nested scenes/media are first-class.
        StudioSubCompositionAssembler.assembleSubCompositions(
            doc = doc,
            baseDir = baseDir,
            rootVars = vars,
            issues = issues,
        )

        // Resolve relative `data-start` expressions (`"intro"`, `"intro + 0.5"`, `"intro - 0.3"`)
        // and stamp accumulated nested composition start/playback-start metadata.
        StudioSubCompositionAssembler.resolveRelativeStartTimes(doc, issues)

        val authoredHtmlForStaticCheck = doc.outerHtml()
        if (vars.isNotEmpty() || declaredSources.isNotEmpty()) {
            if (vars.isNotEmpty()) {
                StudioTimelineParsingHelpers.applyVariablesToElement(doc.body(), vars)
            }
            StudioTimelineParsingHelpers.injectVariablesIntoHead(doc, vars, declaredSources)
        }

        val outObjEarly = overrides?.optJSONObject("output")
        val compRoot = doc.selectFirst("[data-composition-id]") ?: doc.body()
        val htmlEl = doc.selectFirst("html")
        val compId = compRoot?.attr("data-composition-id")?.ifBlank { "root" } ?: "root"
        val motionBlur = StudioSubCompositionAssembler.parseMotionBlurConfig(compRoot, doc.body(), htmlEl)
        val audioGroupsById = StudioSubCompositionAssembler.resolveAudioGroups(doc)
        val masterAudioFxChainJson = StudioSubCompositionAssembler.readMasterAudioFxChain(doc)
        fun attrAcrossRoots(attrName: String): String? {
            val direct = compRoot?.attr(attrName)?.trim().orEmpty()
            if (direct.isNotEmpty()) return direct
            val bodyVal = doc.body()?.attr(attrName)?.trim().orEmpty()
            if (bodyVal.isNotEmpty()) return bodyVal
            return htmlEl?.attr(attrName)?.trim()?.takeIf { it.isNotEmpty() }
        }
        val cssInferred = StudioTimelineParsingHelpers.inferCssCanvasSize(doc, compRoot)
        val declaredW = StudioTimelineParsingHelpers.parsePositiveInt(attrAcrossRoots("data-width"))
        val declaredH = StudioTimelineParsingHelpers.parsePositiveInt(attrAcrossRoots("data-height"))
        val overrideW = outObjEarly?.optInt("width", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("width", 0)?.takeIf { it > 0 }
            ?: StudioTimelineParsingHelpers.parsePositiveInt(StudioTimelineParsingHelpers.optNonNullString(outObjEarly, "width"))
            ?: StudioTimelineParsingHelpers.parsePositiveInt(StudioTimelineParsingHelpers.optNonNullString(overrides, "width"))
        val overrideH = outObjEarly?.optInt("height", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("height", 0)?.takeIf { it > 0 }
            ?: StudioTimelineParsingHelpers.parsePositiveInt(StudioTimelineParsingHelpers.optNonNullString(outObjEarly, "height"))
            ?: StudioTimelineParsingHelpers.parsePositiveInt(StudioTimelineParsingHelpers.optNonNullString(overrides, "height"))

        val hasCssCanvasConflict = declaredW != null && declaredH != null &&
            cssInferred != null && !cssInferred.hasManualScale &&
            (cssInferred.width != declaredW || cssInferred.height != declaredH)

        val authoredW = when {
            hasCssCanvasConflict -> cssInferred!!.width
            declaredW != null -> declaredW
            cssInferred != null -> cssInferred.width
            overrideW != null -> overrideW
            else -> 1080
        }
        val authoredH = when {
            hasCssCanvasConflict -> cssInferred!!.height
            declaredH != null -> declaredH
            cssInferred != null -> cssInferred.height
            overrideH != null -> overrideH
            else -> 1920
        }
        val outW = StudioTimelineParsingHelpers.alignEven(overrideW ?: declaredW ?: authoredW)
        val outH = StudioTimelineParsingHelpers.alignEven(overrideH ?: declaredH ?: authoredH)
        if (hasCssCanvasConflict) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "css-canvas-size-mismatch",
                    message = "HTML 声明 data-width/data-height 为 ${declaredW}x${declaredH}，但 CSS 根画布实际为 ${authoredW}x${authoredH}；已按 CSS 实际画布自动缩放至 ${outW}x${outH}，防止画面缩在左上角。",
                    fix = "若仅需放大输出（如 1080p→4K），请保持 data-width/data-height 为 ${authoredW}x${authoredH} 并在渲染参数中传 --width ${outW} --height ${outH}；若需原生 ${declaredW}x${declaredH} 排版，请同步修改 CSS 画布与元素尺寸。",
                ),
            )
        } else if (authoredW != outW || authoredH != outH) {
            val authoredAspect = authoredW.toDouble() / authoredH.coerceAtLeast(1).toDouble()
            val outAspect = outW.toDouble() / outH.coerceAtLeast(1).toDouble()
            val sameAspect = abs(authoredAspect - outAspect) <= 0.02
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = if (sameAspect) "info" else "warning",
                    rule = "dimension-mismatch",
                    message = if (sameAspect) {
                        "HTML 设计尺寸 ${authoredW}x${authoredH} 将按同比例自动缩放至输出尺寸 ${outW}x${outH}。"
                    } else {
                        "HTML 设计尺寸 ${authoredW}x${authoredH} 与输出尺寸 ${outW}x${outH} 宽高比不一致，直接缩放会导致画面拉伸变形。"
                    },
                    fix = if (sameAspect) {
                        "同比例缩放无需改动 data-width/data-height；切勿仅修改 data-width/data-height 而不改 CSS 尺寸。"
                    } else {
                        "请调整输出 width/height 与设计宽高比一致，或同步修改 data-width/data-height 与全部 CSS 画布尺寸。"
                    },
                ),
            )
        }
        val explicitFps = outObjEarly?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: StudioTimelineParsingHelpers.parsePositiveInt(attrAcrossRoots("data-fps"))
        val fps = (explicitFps ?: 30).coerceIn(1, 120)

        var declaredDurMs = StudioTimelineParsingHelpers.parseDurationMs(
            compRoot?.attr("data-duration")?.takeIf { it.isNotBlank() }
                ?: doc.body()?.attr("data-duration")?.takeIf { it.isNotBlank() }
                ?: htmlEl?.attr("data-duration")?.takeIf { it.isNotBlank() },
        ) ?: 0L

        // Scene / clip slots (including nested sub-compositions with data-start + data-duration)
        val sceneSlots = ArrayList<StudioTimelineIr.SceneSlotIr>()
        var sceneCursor = 0L
        for (el in doc.select("[data-scene-id],[data-clip-id],.clip[data-start],[data-start][data-duration],[data-start][data-end]")) {
            val tag = el.tagName().lowercase(Locale.US)
            if (el == compRoot || tag == "audio" || tag == "video" || tag == "source") continue
            if (StudioSubCompositionAssembler.isElementOrAncestorHidden(el)) continue
            val sid = el.attr("data-scene-id")
                .ifBlank { el.attr("data-clip-id") }
                .ifBlank { el.attr("data-composition-id") }
                .ifBlank { el.id() }
                .ifBlank { "scene_${sceneSlots.size}" }
            val ancestorStartMs = StudioSubCompositionAssembler.computeAncestorCompositionStartMs(el)
            val localStartMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-start"))
            val startMs = if (localStartMs != null) ancestorStartMs + localStartMs else sceneCursor
            val explicitEndMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-end"))?.let { ancestorStartMs + it }
            val durMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-duration"))
                ?: explicitEndMs?.let { (it - startMs).coerceAtLeast(1L) }
                ?: 3000L
            sceneSlots.add(StudioTimelineIr.SceneSlotIr(sid, startMs, durMs))
            sceneCursor = max(sceneCursor, explicitEndMs ?: (startMs + durMs))
        }

        // Extract <video> elements or Tier 1 JSON clips override for Media3 hardware decode
        val overrideClipsArr = overrides?.optJSONArray("videoClips")
            ?: overrides?.optJSONArray("clips")
            ?: overrides?.optJSONArray("video")
        val videoClips = ArrayList<StudioTimelineIr.VideoClipIr>()
        var usedOverrideClips = false
        var overrideClipsCursorMs = 0L
        var overrideClipsAllHaveDuration = false
        if (overrideClipsArr != null && overrideClipsArr.length() > 0) {
            val parsedOverride = StudioTimelineIr.parseVideoClipsJson(overrideClipsArr, issues)
            val htmlVideos = doc.select("video")
            if (htmlVideos.isNotEmpty()) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "clips-override-html-video",
                        message = "同时提供了 JSON clips（${parsedOverride.clips.size} 段）与 HTML 内 <video>（${htmlVideos.size} 个）；已优先采用 JSON clips 作为底层视频轨道，HTML 仅作为透明叠加层渲染。",
                        fix = "混合 Tier 1 + Tier 2 一次出片时，请将视频素材与剪辑/特效放在 JSON clips 中，并在 HTML 叠加层中移除 <video> 标签。",
                    ),
                )
                htmlVideos.remove()
            }
            videoClips.addAll(parsedOverride.clips)
            overrideClipsCursorMs = parsedOverride.cursorMs
            overrideClipsAllHaveDuration = parsedOverride.allHaveDuration
            usedOverrideClips = parsedOverride.clips.isNotEmpty()
        } else {
            val usedClipIds = HashSet<String>()
            for ((idx, el) in doc.select("video").withIndex()) {
                if (StudioSubCompositionAssembler.isElementOrAncestorHidden(el)) {
                    // Upstream RULES: data-hidden drops the element from visual & audio extraction
                    continue
                }
                val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
                if (src.isEmpty()) {
                    issues.add(StudioTimelineIr.LintIssue("warning", "empty-video-src", "第 ${idx + 1} 个 <video> 缺少 src 属性。"))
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
                val ancestorStartMs = StudioSubCompositionAssembler.computeAncestorCompositionStartMs(el)
                val playbackStartMs = StudioSubCompositionAssembler.computePlaybackStartOffsetMs(el)
                val rawStart = attrOrParent("data-start")
                val startMs = ancestorStartMs + (StudioTimelineParsingHelpers.parseDurationMs(rawStart) ?: 0L)
                val baseId = el.id().ifBlank { "video_$idx" }
                val clipId = if (usedClipIds.add(baseId)) baseId else "${baseId}_$idx".also { usedClipIds.add(it) }
                el.attr("data-pi-clip-id", clipId)
                val parsedAuto = StudioTimelineParsingHelpers.parseAutomationRaw(
                    raw = el.attr("data-automation"),
                    scope = "<video id=\"$clipId\">",
                    allowRate = true,
                    issues = issues,
                )
                val rateSegments = parsedAuto.rateSegments
                val speed = (el.attr("data-speed").ifBlank { el.attr("data-playback-rate") }).toFloatOrNull()?.coerceIn(0.25f, 8f) ?: 1f
                val baseInMs = StudioTimelineParsingHelpers.parseDurationMs(attrOrParent("data-in", "in", "data-media-start", "data-trim-start", "data-source-start", "data-src-start")) ?: 0L
                val inMs = baseInMs + playbackStartMs
                val rawOutMs = StudioTimelineParsingHelpers.parseDurationMs(attrOrParent("data-out", "out", "data-trim-end", "data-source-end", "data-src-end"))
                val rawDurMs = StudioTimelineParsingHelpers.parseDurationMs(attrOrParent("data-duration"))
                val outMs = rawOutMs ?: rawDurMs?.let {
                    inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                        outputLocalMs = it,
                        baseSpeed = speed,
                        segments = rateSegments,
                    ).coerceAtLeast(1L)
                }
                val durMs = rawDurMs ?: rawOutMs?.let {
                    StudioMedia3Effects.computeSpeedMappedDurationMs(
                        rawDurationMs = (it - inMs).coerceAtLeast(0L),
                        baseSpeed = speed,
                        segments = rateSegments,
                    )
                }
                val bus = StudioSubCompositionAssembler.resolveMemberAudioBus(el, audioGroupsById, masterAudioFxChainJson)
                val muted = bus.hidden || el.hasAttr("muted") || el.attr("data-muted") == "true" || el.attr("data-has-audio") == "false"
                val loop = el.hasAttr("loop") || el.attr("data-loop").equals("true", ignoreCase = true)
                val rawVolAttr = el.attr("data-volume").trim()
                if (rawVolAttr.isNotEmpty()) {
                    val parsedVol = rawVolAttr.toFloatOrNull()
                    if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                        issues.add(
                            StudioTimelineIr.LintIssue(
                                severity = "warning",
                                rule = "media-invalid-data-volume",
                                message = "<video id=\"$clipId\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                                fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.8 或 1.0）。",
                            ),
                        )
                    }
                }
                val vol = ((rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f) * bus.volumeMultiplier).coerceIn(0f, 3.98f)
                val fadeIn = max(StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-in")) ?: 0L, bus.fadeInMs)
                val fadeOut = max(StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-out")) ?: 0L, bus.fadeOutMs)
                val inlineStyle = el.attr("style")
                val parentStyle = el.parent()?.takeIf { it != compRoot && it.tagName() != "body" }?.attr("style").orEmpty()
                val cssZRegex = Regex("""\bz-index\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
                val zIdx = el.attr("data-z").toIntOrNull()
                    ?: cssZRegex.find(inlineStyle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: cssZRegex.find(parentStyle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 0
                videoClips.add(
                    StudioTimelineIr.VideoClipIr(
                        id = clipId,
                        src = src,
                        isImage = false,
                        timelineStartMs = startMs,
                        hasExplicitTimelineStart = true,
                        inMs = inMs,
                        outMs = outMs,
                        durationMs = durMs,
                        hasExplicitDuration = rawDurMs != null,
                        speed = speed,
                        speedSegments = rateSegments,
                        hasAudio = !muted,
                        volume = vol,
                        fadeInMs = fadeIn,
                        fadeOutMs = fadeOut,
                        rect = null,
                        zIndex = zIdx,
                        loop = loop,
                        volumeAutomation = parsedAuto.volumePoints,
                        audioFxChainJson = if (!muted) bus.fxChainJson else null,
                        audioFxAutomationJson = if (!muted) bus.fxAutomationJson else null,
                    ),
                )
                if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
            }
        }
        if (videoClips.size > 1 && videoClips.any { it.flattenSlowMotion }) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "error",
                    rule = "flatten-slow-motion-multi-clip",
                    message = "flattenSlowMotion 仅支持单片段 Composition（Media3 EditedMediaItem 限制），当前包含 ${videoClips.size} 个视频片段。",
                    fix = "请单独对慢动作素材开启 flattenSlowMotion 导出后再拼接。",
                ),
            )
        }

        // Extract <audio> elements for Media3 hardware audio mixing (with audio group + playback rate + Web Audio FX support)
        val audioTracks = ArrayList<StudioTimelineIr.AudioTrackIr>()
        for ((idx, el) in doc.select("audio").withIndex()) {
            val bus = StudioSubCompositionAssembler.resolveMemberAudioBus(el, audioGroupsById, masterAudioFxChainJson)
            if (bus.hidden) continue
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) continue
            val trackId = el.id().ifBlank { "audio_$idx" }
            val ancestorStartMs = StudioSubCompositionAssembler.computeAncestorCompositionStartMs(el)
            val playbackStartMs = StudioSubCompositionAssembler.computePlaybackStartOffsetMs(el)
            val startMs = ancestorStartMs + (StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-start")) ?: 0L)
            val parsedAuto = StudioTimelineParsingHelpers.parseAutomationRaw(
                raw = el.attr("data-automation"),
                scope = "<audio id=\"$trackId\">",
                allowRate = true,
                issues = issues,
            )
            val rateSegments = parsedAuto.rateSegments
            val speed = (el.attr("data-speed").ifBlank { el.attr("data-playback-rate") }).toFloatOrNull()?.coerceIn(0.25f, 8f) ?: 1f
            val baseInMs = StudioTimelineParsingHelpers.parseDurationMs(
                el.attr("data-in")
                    .ifBlank { el.attr("data-media-start") }
                    .ifBlank { el.attr("data-trim-start") }
                    .ifBlank { el.attr("data-source-start") },
            ) ?: 0L
            val inMs = baseInMs + playbackStartMs
            val rawOutMs = StudioTimelineParsingHelpers.parseDurationMs(
                el.attr("data-out")
                    .ifBlank { el.attr("data-trim-end") }
                    .ifBlank { el.attr("data-source-end") },
            )
            val rawDurMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let {
                inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                    outputLocalMs = it,
                    baseSpeed = speed,
                    segments = rateSegments,
                ).coerceAtLeast(1L)
            }
            val durMs = rawDurMs ?: rawOutMs?.let {
                StudioMedia3Effects.computeSpeedMappedDurationMs(
                    rawDurationMs = (it - inMs).coerceAtLeast(0L),
                    baseSpeed = speed,
                    segments = rateSegments,
                )
            }
            val rawVolAttr = el.attr("data-volume").trim()
            if (rawVolAttr.isNotEmpty()) {
                val parsedVol = rawVolAttr.toFloatOrNull()
                if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                    issues.add(
                        StudioTimelineIr.LintIssue(
                            severity = "warning",
                            rule = "media-invalid-data-volume",
                            message = "<audio id=\"$trackId\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                            fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.35 或 1.0）。",
                        ),
                    )
                }
            }
            val vol = ((rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f) * bus.volumeMultiplier).coerceIn(0f, 3.98f)
            val fadeIn = max(StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-in")) ?: 0L, bus.fadeInMs)
            val fadeOut = max(StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-out")) ?: 0L, bus.fadeOutMs)
            val loop = el.hasAttr("loop") || el.attr("data-loop") == "true"
            val duckWindows = StudioTimelineParsingHelpers.parseDuckWindowsAttr(
                raw = el.attr("data-duck-windows"),
                scope = "<audio id=\"$trackId\">",
                issues = issues,
            )
            val autoDuck = el.attr("data-auto-duck") == "true" || duckWindows.isNotEmpty()
            val duckDb = el.attr("data-duck-db").toDoubleOrNull()?.coerceIn(-36.0, 0.0) ?: -14.0
            audioTracks.add(
                StudioTimelineIr.AudioTrackIr(
                    id = trackId,
                    src = src,
                    timelineStartMs = startMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    speed = speed,
                    speedSegments = rateSegments,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    loop = loop,
                    autoDuck = autoDuck,
                    duckDb = duckDb,
                    duckWindowsMs = duckWindows,
                    volumeAutomation = parsedAuto.volumePoints,
                    audioFxChainJson = bus.fxChainJson,
                    audioFxAutomationJson = bus.fxAutomationJson,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Optional override audioTracks
        (overrides?.optJSONArray("audioTracks") ?: overrides?.optJSONArray("audio"))?.let { arr ->
            audioTracks.addAll(StudioTimelineIr.parseAudioTracksJson(arr, issues))
        }
        StudioTimelineParsingHelpers.warnDeprecatedVisualFields(overrides, issues)
        if (compRoot.hasAttr("data-grade")) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "已移除旧版非标准 data-grade 预设；请使用官方 data-color-grading JSON（WebGL 调色/曲线/LUT）或 CSS filter。",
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
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "network-external-script",
                    message = "检测到外网脚本依赖（${externalScripts.first()}），离线或弱网环境下可能拖慢或卡住首帧渲染。",
                    fix = "建议将脚本下载到工程本地并通过相对路径引入，或使用离线 pimedia catalog 组件。",
                ),
            )
        }

        // Determine if there are real HTML graphics beyond bare <video>/<audio> tags and empty wrapper divs
        val clone = doc.body().clone()
        clone.select("video,audio,source,script,style,hf-audio-group").remove()
        val hasStylesheet = doc.select("style:not([data-pi-vars=1]),link[rel=stylesheet]").isNotEmpty()
        val hasVisualNonEmptyElements = (
            clone.text().isNotBlank() ||
                clone.select("svg,canvas,img,hr,input,button,table").isNotEmpty() ||
                clone.select("*").any { el ->
                    el != clone &&
                        (el.attr("style").isNotBlank() || (hasStylesheet && !el.hasAttr("data-composition-id")))
                }
            )
        val assembled = doc.outerHtml()
        val hasVideoStyling = !usedOverrideClips && videoClips.isNotEmpty() &&
            StudioUnifiedVideoHtml.hasVideoOrCrossLayerStyling(assembled, videoClips, doc)
        val hasHtmlGraphics = hasVisualNonEmptyElements || videoClips.isEmpty() || hasVideoStyling || motionBlur?.enabled == true

        // Only warn about opaque root background when Hybrid JSON clips use Media3-only video
        // effects (which require a transparent HTML HUD pass on top of Media3). Standard
        // HyperFrames HTML with <video> renders inside the unified Chromium scene graph where
        // opaque root backgrounds behind <video> are first-class and fully supported!
        val needsHybridTransparentOverlay = usedOverrideClips &&
            videoClips.isNotEmpty() &&
            hasHtmlGraphics &&
            (videoClips.any { it.videoEffects.isNotEmpty() || it.isImage } || overrides?.optJSONArray("effects")?.length()?.let { it > 0 } == true)
        if (needsHybridTransparentOverlay) {
            val combinedStyles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
            val rootStyle = compRoot.attr("style")
            val bodyStyle = doc.body().attr("style")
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
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "video-with-opaque-root-bg",
                        message = "Hybrid JSON clips（含 Media3 特效）与 HTML 叠加层同轨渲染时检测到非透明根背景（引擎已自动透明化 html/body 以避免遮挡 Media3 视频轨）。",
                        fix = "请为叠加层 html、body 及 [data-composition-id] 设置 background: transparent，或直接在 HyperFrames HTML 中使用 <video> 以启用完整多层合成。",
                    ),
                )
            }
        }

        val staticPromotable = hasHtmlGraphics &&
            StudioTimelineParsingHelpers.isHtmlStaticPromotable(authoredHtmlForStaticCheck) &&
            (videoClips.isEmpty() || StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(assembled, videoClips, doc))

        val outObj = overrides?.optJSONObject("output")
        val explicitOverrideDurMs = (StudioTimelineParsingHelpers.optPositiveLong(outObj, "durationMs")
            ?: StudioTimelineParsingHelpers.optPositiveLong(overrides, "durationMs"))
        val htmlDeclaredDurMs = max(declaredDurMs, sceneCursor)
        val computedDurMs = when {
            explicitOverrideDurMs != null -> explicitOverrideDurMs
            htmlDeclaredDurMs > 0L && usedOverrideClips && overrideClipsAllHaveDuration -> max(htmlDeclaredDurMs, overrideClipsCursorMs)
            htmlDeclaredDurMs > 0L -> htmlDeclaredDurMs
            usedOverrideClips && overrideClipsAllHaveDuration -> overrideClipsCursorMs
            else -> 0L
        }
        val hasExplicitDuration = computedDurMs > 0L
        val finalDurationMs = if (computedDurMs > 0L) {
            computedDurMs
        } else if (usedOverrideClips) {
            overrideClipsCursorMs.coerceAtLeast(100L)
        } else {
            5000L
        }
        val hasExplicitHtmlSize = declaredW != null || declaredH != null || cssInferred != null || overrideW != null || overrideH != null

        val rawContainer = StudioTimelineParsingHelpers.optNonNullString(outObj, "container") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (StudioTimelineParsingHelpers.optNonNullString(outObj, "quality") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (StudioTimelineParsingHelpers.optNonNullString(outObj, "videoMime") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "videoMime")).orEmpty().trim()
        val normVideoMime = StudioTimelineParsingHelpers.normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(StudioTimelineIr.LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (StudioTimelineParsingHelpers.optNonNullString(outObj, "audioMime") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "audioMime")).orEmpty().trim()
        val normAudioMime = StudioTimelineParsingHelpers.normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(StudioTimelineIr.LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        val globalVideoEffects = StudioMedia3Effects.parseVideoEffects(overrides?.optJSONArray("effects"), "effects", issues)
        val globalAudioEffects = StudioMedia3Effects.parseAudioEffects(overrides?.optJSONArray("audioEffects"), "audioEffects", issues)
        val hdrMode = StudioTimelineParsingHelpers.normalizeHdrMode(StudioTimelineParsingHelpers.optNonNullString(outObj, "hdrMode") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "hdrMode"))
        val iFrameIntervalSec = (StudioTimelineParsingHelpers.optPositiveDouble(outObj, "iFrameIntervalSec") ?: StudioTimelineParsingHelpers.optPositiveDouble(overrides, "iFrameIntervalSec"))
            ?.toFloat()?.coerceIn(0.5f, 30f)
        val maxBFrames = StudioTimelineParsingHelpers.parseOptionalNonNegativeInt(outObj, "maxBFrames") ?: StudioTimelineParsingHelpers.parseOptionalNonNegativeInt(overrides, "maxBFrames")
        val portraitEncoding = outObj?.optBoolean("portraitEncoding", false) == true || overrides?.optBoolean("portraitEncoding", false) == true
        val retainUltraHdr = outObj?.optBoolean("retainUltraHdr", false) == true || overrides?.optBoolean("retainUltraHdr", false) == true
        val resumeFromPath = StudioTimelineParsingHelpers.optNonNullString(outObj, "resumeFromPath") ?: StudioTimelineParsingHelpers.optNonNullString(overrides, "resumeFromPath")

        return StudioTimelineIr.TimelineIr(
            compositionId = compId,
            width = outW,
            height = outH,
            authoredWidth = authoredW,
            authoredHeight = authoredH,
            fps = fps,
            hasExplicitFps = explicitFps != null,
            durationMs = finalDurationMs,
            hasExplicitDuration = hasExplicitDuration,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = StudioTimelineParsingHelpers.optPositiveInt(outObj, "bitrate") ?: StudioTimelineParsingHelpers.optPositiveInt(overrides, "bitrate") ?: 0,
            audioBitrate = StudioTimelineParsingHelpers.optPositiveInt(outObj, "audioBitrate") ?: StudioTimelineParsingHelpers.optPositiveInt(overrides, "audioBitrate") ?: 0,
            targetSizeMb = StudioTimelineParsingHelpers.optPositiveDouble(outObj, "targetSizeMb") ?: StudioTimelineParsingHelpers.optPositiveDouble(overrides, "targetSizeMb"),
            backgroundColorArgb = StudioTimelineParsingHelpers.parseColorArgb(compRoot.attr("data-bg"), 0xFF000000.toInt()),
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
            assembledHtml = assembled,
            hasHtmlGraphics = hasHtmlGraphics,
            htmlIsStaticPromotable = staticPromotable,
            staticHtmlFadeInMs = StudioTimelineParsingHelpers.parseDurationMs(compRoot.attr("data-fade-in")) ?: 0L,
            staticHtmlFadeOutMs = StudioTimelineParsingHelpers.parseDurationMs(compRoot.attr("data-fade-out")) ?: 0L,
            sceneSlots = sceneSlots,
            variables = vars,
            issues = issues,
            sourceKind = "hyperframes_html",
            hasExplicitSize = if (usedOverrideClips) hasExplicitHtmlSize else true,
            usesOverrideClips = usedOverrideClips,
            motionBlur = motionBlur,
            masterAudioFxChainJson = masterAudioFxChainJson,
        )
    }

    // ----------------------------------------- Declarative Media3 Timeline JSON Parser ----
}
