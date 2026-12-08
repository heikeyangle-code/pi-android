package app.pi.bridge

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import kotlin.math.roundToLong

/**
 * Compiles a standard HyperFrames HTML composition (`index.html`, including nested
 * `data-composition-src="compositions/scene.html"` `<template>` scenes, variables, and relative
 * `data-start="<id> + <offset>"` expressions) into an Android-native render plan.
 *
 * Synced with official `heygen-com/hyperframes` `format.md` contract:
 *  - Root: `data-composition-id`, `data-width`, `data-height`, `data-fps`, `data-duration`,
 *    `data-composition-variables`, `data-no-timeline`
 *  - Scenes: `data-composition-src`, `data-variable-values`, `<template>` unpacking
 *  - Variables: `data-var-text`, `data-var-src`, CSS `var(--id)`, `window.__hyperframes.getVariables()`
 *  - Timing: `class="clip"`, `data-start` (seconds or `"<id> + <sec>"`), `data-duration`, `data-hidden`
 *  - Media: `<video>` / `<audio>` `src`, `id`, `data-media-start` (or `data-trim-start`),
 *    `data-trim-end`, `data-has-audio`, `muted`, `data-volume`, `data-fade-in`, `data-fade-out`,
 *    `data-playback-rate`, `data-loop`
 */
object HyperFramesCompiler {

    enum class RenderPath(val wire: String) {
        /** Pure video/audio cut/concat with no HTML overlay or transform — zero re-encode transmux. */
        PASSTHROUGH("passthrough"),
        /** Native Media3 video/audio hardware timeline + transparent WebView HTML overlay. */
        HYBRID_MEDIA3("hybrid_media3"),
        /** Pure HTML/CSS/SVG/Canvas/WebGL animation rendered via PiFrameProducer + MediaCodec. */
        HTML_ONLY("html_only"),
    }

    data class SceneSlot(
        val id: String,
        val startMs: Long,
        val durationMs: Long,
    )

    data class MediaClip(
        val id: String,
        val tag: String, // "video" or "audio"
        val src: String,
        val startMs: Long,
        val durationMs: Long?,
        val trimStartMs: Long,
        val trimEndMs: Long?,
        val hasAudio: Boolean,
        val volume: Float,
        val fadeInMs: Long,
        val fadeOutMs: Long,
        val playbackRate: Float,
        val loop: Boolean,
        val hasComplexCss: Boolean,
    )

    data class LintIssue(
        val severity: String, // "error" or "warning"
        val rule: String,
        val message: String,
        val fix: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("severity", severity)
            put("rule", rule)
            put("message", message)
            put("fix", fix)
        }
    }

    data class CompiledPlan(
        val compositionId: String,
        val width: Int,
        val height: Int,
        val authoredWidth: Int,
        val authoredHeight: Int,
        val fps: Int,
        val durationMs: Long,
        val renderPath: RenderPath,
        val videoClips: List<MediaClip>,
        val audioClips: List<MediaClip>,
        val sceneSlots: List<SceneSlot>,
        val variables: Map<String, String>,
        val assembledHtml: String,
        val hasHtmlGraphics: Boolean,
        val issues: List<LintIssue>,
    ) {
        fun toSummaryJson(): JSONObject = JSONObject().apply {
            put("compositionId", compositionId)
            put("width", width)
            put("height", height)
            put("fps", fps)
            put("durationMs", durationMs)
            put("renderPath", renderPath.wire)
            put("videoClipCount", videoClips.size)
            put("audioClipCount", audioClips.size)
            put("sceneCount", sceneSlots.size)
            put("hasHtmlGraphics", hasHtmlGraphics)
            put("errorCount", issues.count { it.severity == "error" })
            put("warningCount", issues.count { it.severity == "warning" })
            put("issues", JSONArray(issues.map { it.toJson() }))
        }
    }

    fun resolveEntryHtml(projectOrHtml: File): File {
        if (projectOrHtml.isFile) return projectOrHtml
        val idx = File(projectOrHtml, "index.html")
        if (idx.isFile) return idx
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.NOT_FOUND,
                "找不到 HyperFrames 入口文件：${projectOrHtml.absolutePath}（目录内缺少 index.html）",
            ),
        )
    }

    fun compileHtml(
        html: String,
        baseDir: File?,
        overrideWidth: Int? = null,
        overrideHeight: Int? = null,
        overrideFps: Int? = null,
        overrideDurationMs: Long? = null,
        overrideVariables: Map<String, String> = emptyMap(),
    ): CompiledPlan {
        val doc: Document = Jsoup.parse(html)
        val issues = ArrayList<LintIssue>()

        // 1. Resolve root variables from <html data-composition-variables='[...]'> + caller overrides
        val rootVars = LinkedHashMap<String, String>()
        parseVariableDefaults(doc.selectFirst("html")?.attr("data-composition-variables"), rootVars)
        parseVariableDefaults(doc.selectFirst("[data-composition-variables]")?.attr("data-composition-variables"), rootVars)
        rootVars.putAll(overrideVariables)

        // 2. Remove data-hidden elements before compilation (official reversible hide rule)
        for (hidden in doc.select("[data-hidden]")) {
            val v = hidden.attr("data-hidden").trim().lowercase()
            if (v.isEmpty() || v == "true" || v == "1") {
                hidden.remove()
            }
        }

        // 3. Resolve relative timing expressions (`data-start="intro + 0.5"`) in document order
        val endTimeByIdSec = LinkedHashMap<String, Double>()
        for (el in doc.select("[data-start]")) {
            val startSec = resolveStartSec(el.attr("data-start"), endTimeByIdSec)
            el.attr("data-start", formatSec(startSec))
            val durSec = parseDoubleAttr(el, "data-duration")
            val elId = el.id().trim()
            if (elId.isNotEmpty() && durSec != null) {
                endTimeByIdSec[elId] = startSec + durSec
            }
        }

        // 4. Expand sub-compositions (`data-composition-src="compositions/intro.html"`)
        val sceneSlots = ArrayList<SceneSlot>()
        for (host in doc.select("[data-composition-src]")) {
            val srcRel = host.attr("data-composition-src").trim()
            if (srcRel.isEmpty()) continue
            val hostId = host.attr("data-composition-id").trim().ifEmpty { host.id().trim() }
            val hostStartSec = parseDoubleAttr(host, "data-start") ?: 0.0
            val hostDurSec = parseDoubleAttr(host, "data-duration") ?: 0.0
            val hostStartMs = (hostStartSec.coerceAtLeast(0.0) * 1000.0).roundToLong()
            val hostDurMs = (hostDurSec.coerceAtLeast(0.0) * 1000.0).roundToLong()

            if (hostId.isNotEmpty()) {
                sceneSlots.add(SceneSlot(id = hostId, startMs = hostStartMs, durationMs = hostDurMs))
            }

            if (baseDir == null) continue
            val sceneFile = if (File(srcRel).isAbsolute) File(srcRel) else File(baseDir, srcRel)
            if (!sceneFile.isFile) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "scene_not_found",
                        message = "找不到子场景文件：$srcRel",
                        fix = "确认 $srcRel 存在于项目目录中。",
                    ),
                )
                continue
            }

            val sceneDoc = Jsoup.parse(sceneFile.readText(Charsets.UTF_8))
            val template = sceneDoc.selectFirst("template")
            val contentHtml = template?.html() ?: sceneDoc.body()?.html().orEmpty()
            val fragment = Jsoup.parseBodyFragment(contentHtml)

            // Apply per-mount variable values (`data-variable-values`) on top of root variables
            val mountVars = LinkedHashMap<String, String>(rootVars)
            parseVariableOverrides(host.attr("data-variable-values"), mountVars)
            applyVariablesToElement(fragment.body(), mountVars)

            // Offset nested clip/media data-start by hostStartSec so media & visibility share root clock
            val sceneEndMap = LinkedHashMap<String, Double>()
            for (child in fragment.body().select("[data-start]")) {
                val localStart = resolveStartSec(child.attr("data-start"), sceneEndMap)
                val childDur = parseDoubleAttr(child, "data-duration")
                val cid = child.id().trim()
                if (cid.isNotEmpty() && childDur != null) {
                    sceneEndMap[cid] = localStart + childDur
                }
                child.attr("data-start", formatSec(hostStartSec + localStart))
            }
            if (!host.hasClass("clip") && host.hasAttr("data-start")) {
                host.addClass("clip")
            }
            host.empty()
            host.append(fragment.body().html())
        }

        // 5. Apply root variables to remaining root elements + inject CSS custom properties & window.__hyperframes
        applyVariablesToElement(doc.body(), rootVars)
        injectVariablesIntoHead(doc, rootVars)

        val root = doc.selectFirst("[data-composition-id]")
            ?: doc.selectFirst("[data-duration]")
            ?: doc.body()

        val compositionId = root?.attr("data-composition-id")?.trim().orEmpty().ifEmpty { "root" }
        val authoredWidth = alignEven(
            (parseIntAttr(root, "data-width") ?: 1080).coerceIn(64, 4096),
        )
        val authoredHeight = alignEven(
            (parseIntAttr(root, "data-height") ?: 1920).coerceIn(64, 4096),
        )
        val width = alignEven(
            (overrideWidth ?: authoredWidth).coerceIn(64, 4096),
        )
        val height = alignEven(
            (overrideHeight ?: authoredHeight).coerceIn(64, 4096),
        )
        val fps = (overrideFps ?: parseIntAttr(root, "data-fps") ?: 30).coerceIn(1, 120)
        val rootDurationSec = parseDoubleAttr(root, "data-duration")

        val videoClips = ArrayList<MediaClip>()
        val audioClips = ArrayList<MediaClip>()

        for ((idx, el) in doc.select("video, audio").withIndex()) {
            val tag = el.tagName().lowercase()
            val id = el.id().trim()
            if (tag == "audio" && id.isEmpty()) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "audio_missing_id",
                        message = "第 ${idx + 1} 个 <audio> 元素缺少 id 属性，混音时会被忽略。",
                        fix = "给 <audio> 添加唯一 id，例如 id=\"bgm\"。",
                    ),
                )
            }
            val src = el.attr("src").trim().ifEmpty {
                el.selectFirst("source[src]")?.attr("src")?.trim().orEmpty()
            }
            if (src.isEmpty()) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "media_missing_src",
                        message = "<$tag id=\"$id\"> 缺少 src 属性。",
                        fix = "设置相对路径 src=\"assets/...\" 或有效路径。",
                    ),
                )
                continue
            }
            if (src.startsWith("/") && !src.startsWith("/root/") && !src.startsWith("/data/") && !src.startsWith("/storage/")) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "asset_leading_slash",
                        message = "资源路径 \"$src\" 以斜杠开头，HyperFrames 约定使用相对路径。",
                        fix = "改为相对路径，例如 \"assets/${src.substringAfterLast('/')}\"。",
                    ),
                )
            }
            if (baseDir != null && !src.startsWith("http://") && !src.startsWith("https://") && !src.startsWith("content://")) {
                val candidate = if (File(src).isAbsolute) File(src) else File(baseDir, src)
                if (!candidate.isFile) {
                    issues.add(
                        LintIssue(
                            severity = "error",
                            rule = "asset_not_found",
                            message = "找不到引用的媒体文件：$src",
                            fix = "确认文件存在于项目目录或使用 media(action=\"import\") 导入。",
                        ),
                    )
                }
            }
            if (el.hasAttr("crossorigin")) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "media_crossorigin",
                        message = "<$tag> 上声明了 crossorigin 属性，本地渲染时可能触发 CORS 失败。",
                        fix = "移除 crossorigin 属性。",
                    ),
                )
            }

            val startSec = parseDoubleAttr(el, "data-start") ?: 0.0
            if (startSec < 0.0) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "negative_start",
                        message = "<$tag id=\"$id\"> 的 data-start=$startSec 不能为负数。",
                        fix = "将 data-start 改为 >= 0。",
                    ),
                )
            }
            val durSec = parseDoubleAttr(el, "data-duration")
            val trimStartSec = parseDoubleAttr(el, "data-media-start")
                ?: parseDoubleAttr(el, "data-trim-start")
                ?: 0.0
            val trimEndSec = parseDoubleAttr(el, "data-trim-end")
            val muted = el.hasAttr("muted") || el.attr("data-muted").equals("true", ignoreCase = true)
            val explicitHasAudio = el.attr("data-has-audio").equals("true", ignoreCase = true)
            if (tag == "video" && !muted && !explicitHasAudio && el.hasAttr("data-start")) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "video_missing_audio_attr",
                        message = "<video id=\"$id\"> 未声明 data-has-audio=\"true\" 也未设置 muted，将默认静音。",
                        fix = "保留原声请添加 data-has-audio=\"true\"，否则添加 muted。",
                    ),
                )
            }
            val hasAudio = if (tag == "audio") !muted else (!muted && explicitHasAudio)
            val volume = (parseDoubleAttr(el, "data-volume") ?: 1.0).toFloat().coerceIn(0f, 4f)
            val fadeInMs = ((parseDoubleAttr(el, "data-fade-in") ?: 0.0).coerceAtLeast(0.0) * 1000.0).roundToLong()
            val fadeOutMs = ((parseDoubleAttr(el, "data-fade-out") ?: 0.0).coerceAtLeast(0.0) * 1000.0).roundToLong()
            val playbackRate = (parseDoubleAttr(el, "data-playback-rate") ?: 1.0).toFloat().coerceIn(0.1f, 16f)
            val loop = el.hasAttr("loop") || el.attr("data-loop").equals("true", ignoreCase = true)
            val style = el.attr("style").lowercase()
            val hasComplexCss = style.contains("filter:") ||
                style.contains("clip-path:") ||
                style.contains("mask") ||
                style.contains("mix-blend-mode:") ||
                style.contains("perspective") ||
                style.contains("rotate3d")

            val clip = MediaClip(
                id = id.ifEmpty { "${tag}_$idx" },
                tag = tag,
                src = src,
                startMs = (startSec.coerceAtLeast(0.0) * 1000.0).roundToLong(),
                durationMs = durSec?.let { (it.coerceAtLeast(0.01) * 1000.0).roundToLong() },
                trimStartMs = (trimStartSec.coerceAtLeast(0.0) * 1000.0).roundToLong(),
                trimEndMs = trimEndSec?.let { (it.coerceAtLeast(0.0) * 1000.0).roundToLong() },
                hasAudio = hasAudio,
                volume = volume,
                fadeInMs = fadeInMs,
                fadeOutMs = fadeOutMs,
                playbackRate = playbackRate,
                loop = loop,
                hasComplexCss = hasComplexCss,
            )
            if (tag == "video") videoClips.add(clip) else audioClips.add(clip)
        }

        // Lint inline scripts against HyperFrames determinism rules
        val scriptText = doc.select("script").joinToString("\n") { it.data() }
        if (scriptText.contains("Date.now(") || scriptText.contains("new Date(")) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "nondeterministic_clock",
                    message = "脚本使用了 Date.now() / new Date()，会导致逐帧渲染结果不稳定。",
                    fix = "改用时间线时间（window.__hf 或传入的 t）计算状态。",
                ),
            )
        }
        if (scriptText.contains("setInterval(") || scriptText.contains("setTimeout(")) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "nondeterministic_timer",
                    message = "脚本使用了 setInterval/setTimeout，逐帧步进时不会按视频时钟触发。",
                    fix = "用 CSS @keyframes、WAAPI、GSAP timeline 或 window.__hf.seek(ms) 驱动动画。",
                ),
            )
        }
        if (Regex("\\.(play|pause)\\s*\\(").containsMatchIn(scriptText)) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "manual_media_playback",
                    message = "脚本手动调用了 media.play()/pause()，HyperFrames 约定由引擎接管媒体时钟。",
                    fix = "移除手动 play()/pause()，改用 data-start / data-duration 声明时间。",
                ),
            )
        }

        val inferredMaxMs = (videoClips + audioClips).maxOfOrNull { c ->
            c.startMs + (c.durationMs ?: 0L)
        } ?: 0L
        val durationMs = overrideDurationMs
            ?: rootDurationSec?.let { (it.coerceAtLeast(0.05) * 1000.0).roundToLong() }
            ?: inferredMaxMs.takeIf { it > 0L }
            ?: 3000L

        if (rootDurationSec == null && overrideDurationMs == null && inferredMaxMs == 0L) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "missing_root_duration",
                    message = "根容器未设置 data-duration，默认回退为 3 秒。",
                    fix = "在根容器添加 data-duration=\"5\"（单位：秒）。",
                ),
            )
        }

        val hasColorGrading = doc.select("[data-color-grading]").isNotEmpty()
        val hasHtmlGraphics = detectHtmlGraphics(doc) || hasColorGrading
        val hasComplexVideo = videoClips.any { it.hasComplexCss } || (hasColorGrading && videoClips.isNotEmpty())
        val hasAudioTransforms = (videoClips + audioClips).any {
            it.playbackRate != 1f || it.volume != 1f || it.fadeInMs > 0L || it.fadeOutMs > 0L
        }

        val renderPath = when {
            videoClips.isEmpty() -> RenderPath.HTML_ONLY
            hasComplexVideo -> RenderPath.HTML_ONLY
            !hasHtmlGraphics && !hasAudioTransforms && audioClips.isEmpty() && videoClips.all { it.startMs >= 0L } ->
                RenderPath.PASSTHROUGH
            else -> RenderPath.HYBRID_MEDIA3
        }

        return CompiledPlan(
            compositionId = compositionId,
            width = width,
            height = height,
            authoredWidth = authoredWidth,
            authoredHeight = authoredHeight,
            fps = fps,
            durationMs = durationMs,
            renderPath = renderPath,
            videoClips = videoClips.sortedBy { it.startMs },
            audioClips = audioClips.sortedBy { it.startMs },
            sceneSlots = sceneSlots,
            variables = rootVars,
            assembledHtml = doc.outerHtml(),
            hasHtmlGraphics = hasHtmlGraphics,
            issues = issues,
        )
    }

    private fun resolveStartSec(raw: String, endById: Map<String, Double>): Double {
        val trimmed = raw.trim()
        trimmed.toDoubleOrNull()?.let { return it }
        // Support official relative expression: `intro + 0.5` or `intro - 0.2`
        val match = Regex("^([A-Za-z0-9_-]+)\\s*([+-])\\s*([0-9.]+)$").matchEntire(trimmed)
        if (match != null) {
            val refEnd = endById[match.groupValues[1]] ?: return 0.0
            val delta = match.groupValues[3].toDoubleOrNull() ?: 0.0
            return if (match.groupValues[2] == "-") (refEnd - delta).coerceAtLeast(0.0) else refEnd + delta
        }
        return endById[trimmed] ?: 0.0
    }

    private fun parseVariableDefaults(raw: String?, out: MutableMap<String, String>) {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        runCatching {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isNotEmpty() && obj.has("default") && !obj.isNull("default")) {
                    out[id] = obj.opt("default")?.toString().orEmpty()
                }
            }
        }
    }

    private fun parseVariableOverrides(raw: String?, out: MutableMap<String, String>) {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        runCatching {
            val obj = JSONObject(trimmed)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!obj.isNull(k)) out[k] = obj.opt(k)?.toString().orEmpty()
            }
        }
    }

    private fun applyVariablesToElement(root: Element?, vars: Map<String, String>) {
        if (root == null || vars.isEmpty()) return
        for (el in root.select("[data-var-text]")) {
            val key = el.attr("data-var-text").trim()
            vars[key]?.let { el.text(it) }
        }
        for (el in root.select("[data-var-src]")) {
            val key = el.attr("data-var-src").trim()
            vars[key]?.takeIf { it.isNotEmpty() }?.let { el.attr("src", it) }
        }
    }

    private fun injectVariablesIntoHead(doc: Document, vars: Map<String, String>) {
        if (vars.isEmpty()) return
        val cssVars = vars.entries.joinToString("") { (k, v) -> "--$k:$v;" }
        val jsonObj = JSONObject()
        for ((k, v) in vars) jsonObj.put(k, v)
        val head = doc.head()
        head.append("<style>:root{$cssVars}</style>")
        head.append("<script>window.__hyperframes=window.__hyperframes||{};window.__hyperframes.getVariables=function(){return ${jsonObj};};</script>")
    }

    private fun detectHtmlGraphics(doc: Document): Boolean {
        val body = doc.body() ?: return false
        for (el in body.select("*")) {
            val tag = el.tagName().lowercase()
            if (tag in setOf("div", "section", "main", "video", "audio", "source", "script", "style", "link", "template")) {
                if (el.ownText().trim().isNotEmpty() && tag !in setOf("script", "style")) return true
                continue
            }
            if (tag in setOf("svg", "canvas", "img", "h1", "h2", "h3", "h4", "p", "span", "strong", "em", "ul", "ol", "li", "table")) {
                return true
            }
        }
        return false
    }

    private fun formatSec(v: Double): String =
        if (v % 1.0 == 0.0) v.toLong().toString() else String.format(java.util.Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')

    private fun parseIntAttr(el: Element?, attr: String): Int? =
        el?.attr(attr)?.trim()?.toIntOrNull()

    private fun parseDoubleAttr(el: Element?, attr: String): Double? =
        el?.attr(attr)?.trim()?.toDoubleOrNull()

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
