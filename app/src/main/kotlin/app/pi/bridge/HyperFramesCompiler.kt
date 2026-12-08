package app.pi.bridge

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import kotlin.math.roundToLong

/**
 * Compiles a standard HyperFrames HTML composition (`index.html`) into a concrete
 * Android native render plan, and validates HyperFrames contract rules (`check`).
 *
 * Supported HyperFrames HTML attributes:
 *  - Root: `data-composition-id`, `data-width`, `data-height`, `data-fps`, `data-duration` (seconds)
 *  - Media clips (`<video>`, `<audio>`): `src` (or `<source src>`), `id`, `class="clip"`,
 *    `data-start`, `data-duration`, `data-trim-start`, `data-trim-end`, `data-has-audio`,
 *    `data-muted`, `data-volume`, `data-playback-rate`, `data-loop`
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
        val fps: Int,
        val durationMs: Long,
        val renderPath: RenderPath,
        val videoClips: List<MediaClip>,
        val audioClips: List<MediaClip>,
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
    ): CompiledPlan {
        val doc: Document = Jsoup.parse(html)
        val root = doc.selectFirst("[data-composition-id]")
            ?: doc.selectFirst("[data-duration]")
            ?: doc.body()

        val compositionId = root?.attr("data-composition-id")?.trim().orEmpty().ifEmpty { "root" }
        val width = alignEven(
            (overrideWidth ?: parseIntAttr(root, "data-width") ?: 1080).coerceIn(64, 4096),
        )
        val height = alignEven(
            (overrideHeight ?: parseIntAttr(root, "data-height") ?: 1920).coerceIn(64, 4096),
        )
        val fps = (overrideFps ?: parseIntAttr(root, "data-fps") ?: 30).coerceIn(1, 120)

        val rootDurationSec = parseDoubleAttr(root, "data-duration")
        val issues = ArrayList<LintIssue>()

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
                            fix = "确认文件存在于项目目录或使用 media_library(action=\"import\") 导入。",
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
            val trimStartSec = parseDoubleAttr(el, "data-trim-start") ?: 0.0
            val trimEndSec = parseDoubleAttr(el, "data-trim-end")
            val muted = el.hasAttr("muted") || el.attr("data-muted").equals("true", ignoreCase = true)
            val hasAudio = if (tag == "audio") {
                !muted
            } else {
                !muted && el.attr("data-has-audio").equals("true", ignoreCase = true)
            }
            val volume = (parseDoubleAttr(el, "data-volume") ?: 1.0).toFloat().coerceIn(0f, 4f)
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

        // Compute total duration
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

        val hasHtmlGraphics = detectHtmlGraphics(doc)
        val hasComplexVideo = videoClips.any { it.hasComplexCss }
        val hasSpeedOrVolumeChange = (videoClips + audioClips).any { it.playbackRate != 1f || it.volume != 1f }

        val renderPath = when {
            videoClips.isEmpty() -> RenderPath.HTML_ONLY
            hasComplexVideo -> RenderPath.HTML_ONLY
            !hasHtmlGraphics && !hasSpeedOrVolumeChange && audioClips.isEmpty() && videoClips.all { it.startMs >= 0L } ->
                RenderPath.PASSTHROUGH
            else -> RenderPath.HYBRID_MEDIA3
        }

        return CompiledPlan(
            compositionId = compositionId,
            width = width,
            height = height,
            fps = fps,
            durationMs = durationMs,
            renderPath = renderPath,
            videoClips = videoClips.sortedBy { it.startMs },
            audioClips = audioClips.sortedBy { it.startMs },
            hasHtmlGraphics = hasHtmlGraphics,
            issues = issues,
        )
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

    private fun parseIntAttr(el: Element?, attr: String): Int? =
        el?.attr(attr)?.trim()?.toIntOrNull()

    private fun parseDoubleAttr(el: Element?, attr: String): Double? =
        el?.attr(attr)?.trim()?.toDoubleOrNull()

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
