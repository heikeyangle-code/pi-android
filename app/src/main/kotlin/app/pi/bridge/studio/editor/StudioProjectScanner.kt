package app.pi.bridge.studio.editor

import app.pi.bridge.studio.StudioTimelineParsingHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 1:1 upstream HyperFrames v0.10.82 project discovery, validation, creation, and render inventory.
 *
 * All functions perform disk I/O and MUST be invoked off the main thread (`Dispatchers.IO`).
 */
object StudioProjectScanner {

    /**
     * Exact 15 upstream `PREVIEW_IGNORED_DIRS` from `packages/core/src/projectFolders.ts`
     * plus `.pi` for local agent metadata.
     */
    val PREVIEW_IGNORED_DIRS: Set<String> = setOf(
        ".cache",
        ".git",
        ".hyperframes",
        ".next",
        ".thumbnails",
        ".transcode-cache",
        ".vite",
        ".waveform-cache",
        ".pi",
        "build",
        "coverage",
        "dist",
        "node_modules",
        "outputs",
        "renders",
    )

    /** Exact upstream `RENDER_TEMP_DIR` regex (`packages/core/src/projectFolders.ts`). */
    val RENDER_TEMP_DIR_REGEX: Regex =
        Regex("""^(?:work-[0-9a-f-]+|hf-render|\..+\.hf-transaction)-[A-Za-z0-9]{6}$""")

    private val PROJECT_MARKER_FILES = listOf("hyperframes.json", "meta.json", "project.json")

    fun isIgnoredDirectoryName(name: String): Boolean {
        if (name.isBlank()) return true
        if (name in PREVIEW_IGNORED_DIRS) return true
        if (RENDER_TEMP_DIR_REGEX.matches(name)) return true
        if (name.startsWith(".") && name != "." && name != "..") return true
        return false
    }

    /**
     * 1:1 upstream `isHyperframesProject`:
     *  1. Standard project: `index.html` + any of `hyperframes.json` / `meta.json` / `project.json`
     *  2. Compatibility fallback: `index.html` containing `data-composition-id` in its first 4 KB.
     */
    fun isHyperframesProject(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val index = File(dir, "index.html")
        if (!index.isFile) return false
        if (PROJECT_MARKER_FILES.any { File(dir, it).isFile }) return true
        return htmlContainsCompositionMarker(index)
    }

    fun htmlContainsCompositionMarker(file: File): Boolean {
        if (!file.isFile) return false
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(4096)
                val n = input.read(buf)
                if (n <= 0) return@use false
                String(buf, 0, n, Charsets.UTF_8).contains("data-composition-id", ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    /**
     * Resolves the nearest HyperFrames project directory containing [fileOrDir] (walking up to 4 levels).
     * Never call on the UI main thread.
     */
    fun findNearestProjectRoot(fileOrDir: File): File? {
        var cur: File? = if (fileOrDir.isDirectory) fileOrDir else fileOrDir.parentFile
        repeat(5) {
            val dir = cur ?: return null
            if (isHyperframesProject(dir)) return dir
            cur = dir.parentFile
        }
        return null
    }

    /**
     * Scans `<workspace>/index.html`, `<workspace>/videos/<slug>/`, and up to depth 2 under [workspaceDir],
     * sorted by `index.html` last-modified descending.
     */
    fun scanWorkspaceProjects(workspaceDir: File): List<StudioProjectSummary> {
        if (!workspaceDir.isDirectory) return emptyList()
        val found = LinkedHashMap<String, StudioProjectSummary>()

        fun consider(dir: File) {
            val canon = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            if (canon in found) return
            if (!isHyperframesProject(dir)) return
            summarizeProject(dir)?.let { found[canon] = it }
        }

        consider(workspaceDir)

        val videosDir = File(workspaceDir, "videos")
        if (videosDir.isDirectory) {
            videosDir.listFiles()?.forEach { child ->
                if (child.isDirectory && !isIgnoredDirectoryName(child.name)) {
                    consider(child)
                }
            }
        }

        workspaceDir.listFiles()?.forEach { child ->
            if (!child.isDirectory || isIgnoredDirectoryName(child.name)) return@forEach
            consider(child)
            if (child.name != "videos") {
                child.listFiles()?.forEach { grand ->
                    if (grand.isDirectory && !isIgnoredDirectoryName(grand.name)) {
                        consider(grand)
                    }
                }
            }
        }

        return found.values.sortedByDescending { it.lastModifiedMs }
    }

    fun summarizeProject(projectDir: File): StudioProjectSummary? {
        val index = File(projectDir, "index.html")
        if (!index.isFile) return null
        val metaJson = runCatching {
            val f = File(projectDir, "meta.json")
            if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        val hasStandard = PROJECT_MARKER_FILES.any { File(projectDir, it).isFile }
        val slug = projectDir.name.ifBlank { "video" }
        val name = metaJson?.optString("name", "")?.takeIf { it.isNotBlank() } ?: slug

        val headText = runCatching {
            index.inputStream().use { input ->
                val buf = ByteArray(8192)
                val n = input.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }
        }.getOrDefault("")

        val width = extractAttr(headText, "data-width")?.let { StudioTimelineParsingHelpers.parsePositiveInt(it) } ?: 1080
        val height = extractAttr(headText, "data-height")?.let { StudioTimelineParsingHelpers.parsePositiveInt(it) } ?: 1920
        val fps = extractAttr(headText, "data-fps")?.let { StudioTimelineParsingHelpers.parsePositiveInt(it) } ?: 30
        val durationMs = extractAttr(headText, "data-duration")?.let { StudioTimelineParsingHelpers.parseDurationMs(it) } ?: 5_000L

        return StudioProjectSummary(
            projectDir = projectDir,
            slug = slug,
            name = name,
            entryHtml = index,
            width = width,
            height = height,
            fps = fps,
            durationMs = durationMs.coerceAtLeast(1_000L),
            hasStandardConfig = hasStandard,
            lastModifiedMs = index.lastModified(),
        )
    }

    /**
     * Creates a 100% upstream v0.10.82 blank project under `<workspaceDir>/videos/<slug>/`
     * with standard `index.html`, `hyperframes.json` (`media.autoProxy: true`), `meta.json`,
     * `compositions/`, and `assets/`. Completely offline-safe (no hard network requirement).
     */
    fun createBlankProject(
        workspaceDir: File,
        rawSlug: String,
        width: Int = 1080,
        height: Int = 1920,
        fps: Int = 30,
        durationSec: Int = 8,
        title: String = "New Video",
    ): StudioProjectSummary {
        val cleanSlug = rawSlug.trim()
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9_-]+"""), "-")
            .trim('-')
            .ifBlank { "video-${System.currentTimeMillis() / 1000L}" }

        val videosRoot = File(workspaceDir, "videos").apply { mkdirs() }
        var projectDir = File(videosRoot, cleanSlug)
        var suffix = 2
        while (projectDir.exists() && File(projectDir, "index.html").isFile) {
            projectDir = File(videosRoot, "$cleanSlug-$suffix")
            suffix++
        }
        projectDir.mkdirs()
        File(projectDir, "compositions").mkdirs()
        File(projectDir, "assets").mkdirs()

        val safeTitle = StudioTimelineParsingHelpers.escapeHtmlText(title.ifBlank { projectDir.name })
        val dur = durationSec.coerceIn(1, 3600)
        val w = StudioTimelineParsingHelpers.alignEven(width)
        val h = StudioTimelineParsingHelpers.alignEven(height)
        val safeFps = fps.coerceIn(12, 120)

        val indexHtml = """<!doctype html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=$w, height=$h" />
  <title>$safeTitle</title>
  <style>
    :root {
      --ground: #0b0d12;
      --ink: #f5f7fb;
      --accent: #38bdf8;
      --font-display: system-ui, -apple-system, sans-serif;
    }
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body {
      width: ${w}px;
      height: ${h}px;
      overflow: hidden;
      background: var(--ground);
      color: var(--ink);
      font-family: var(--font-display);
    }
    #root {
      position: relative;
      width: 100%;
      height: 100%;
      overflow: hidden;
    }
    #title {
      position: absolute;
      left: ${(w * 0.08).toInt()}px;
      top: ${(h * 0.42).toInt()}px;
      width: ${(w * 0.84).toInt()}px;
      text-align: center;
      font-size: ${(minOf(w, h) * 0.072).toInt().coerceIn(36, 96)}px;
      font-weight: 700;
      line-height: 1.1;
      letter-spacing: -0.03em;
      color: var(--ink);
    }
  </style>
</head>
<body>
  <div
    id="root"
    data-composition-id="main"
    data-start="0"
    data-duration="$dur"
    data-width="$w"
    data-height="$h"
    data-fps="$safeFps"
  >
    <h1 id="title" class="clip" data-start="0" data-duration="$dur" data-track-index="0" data-var-text="title">$safeTitle</h1>
  </div>
  <script>
    window.__timelines = window.__timelines || {};
    if (window.gsap && typeof window.gsap.timeline === "function") {
      const tl = window.gsap.timeline({ paused: true });
      tl.fromTo("#title", { opacity: 0, y: 24 }, { opacity: 1, y: 0, duration: 0.45, ease: "power3.out" }, 0);
      window.__timelines["main"] = tl;
      tl.seek(0);
    }
  </script>
</body>
</html>
"""

        val configJson = JSONObject().apply {
            put("\$schema", "https://hyperframes.heygen.com/schema/hyperframes.json")
            put("registry", "https://raw.githubusercontent.com/heygen-com/hyperframes/main/registry")
            put(
                "paths",
                JSONObject().apply {
                    put("blocks", "compositions")
                    put("components", "compositions/components")
                    put("assets", "assets")
                },
            )
            put(
                "media",
                JSONObject().apply {
                    put("autoProxy", true)
                },
            )
        }

        val isoNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val metaJson = JSONObject().apply {
            put("id", projectDir.name)
            put("name", title.ifBlank { projectDir.name })
            put("createdAt", isoNow)
        }

        StudioAtomicFileStore.writeTextAtomic(File(projectDir, "index.html"), indexHtml)
        StudioAtomicFileStore.writeTextAtomic(File(projectDir, "hyperframes.json"), configJson.toString(2) + "\n")
        StudioAtomicFileStore.writeTextAtomic(File(projectDir, "meta.json"), metaJson.toString(2) + "\n")

        return summarizeProject(projectDir) ?: StudioProjectSummary(
            projectDir = projectDir,
            slug = projectDir.name,
            name = title.ifBlank { projectDir.name },
            entryHtml = File(projectDir, "index.html"),
            width = w,
            height = h,
            fps = safeFps,
            durationMs = dur * 1000L,
            hasStandardConfig = true,
            lastModifiedMs = System.currentTimeMillis(),
        )
    }

    fun readAutoProxyEnabled(projectDir: File): Boolean {
        val cfg = File(projectDir, "hyperframes.json")
        if (!cfg.isFile) return true
        return runCatching {
            val json = JSONObject(cfg.readText(Charsets.UTF_8))
            val media = json.optJSONObject("media") ?: return@runCatching true
            media.optBoolean("autoProxy", true)
        }.getOrDefault(true)
    }

    fun readHyperframesPaths(projectDir: File): Triple<String, String, String> {
        val cfg = File(projectDir, "hyperframes.json")
        if (!cfg.isFile) return Triple("compositions", "compositions/components", "assets")
        return runCatching {
            val json = JSONObject(cfg.readText(Charsets.UTF_8))
            val paths = json.optJSONObject("paths")
            Triple(
                paths?.optString("blocks", "compositions")?.takeIf { it.isNotBlank() } ?: "compositions",
                paths?.optString("components", "compositions/components")?.takeIf { it.isNotBlank() }
                    ?: "compositions/components",
                paths?.optString("assets", "assets")?.takeIf { it.isNotBlank() } ?: "assets",
            )
        }.getOrDefault(Triple("compositions", "compositions/components", "assets"))
    }

    fun recordRegistryItemInConfig(
        projectDir: File,
        name: String,
        rawType: String,
        targetRelPath: String,
    ) {
        val cfg = File(projectDir, "hyperframes.json")
        if (!cfg.isFile) return
        runCatching {
            val json = JSONObject(cfg.readText(Charsets.UTF_8))
            val arr = json.optJSONArray("registryItems") ?: JSONArray()
            val updated = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("name") != name) {
                    updated.put(item)
                }
            }
            updated.put(
                JSONObject().apply {
                    put("name", name)
                    put("type", rawType)
                    put("target", targetRelPath)
                },
            )
            json.put("registryItems", updated)
            StudioAtomicFileStore.writeTextAtomic(cfg, json.toString(2) + "\n")
        }
    }

    fun listRenders(projectDir: File): List<StudioRenderArtifact> {
        val rendersDir = File(projectDir, "renders")
        if (!rendersDir.isDirectory) return emptyList()
        val files = rendersDir.listFiles { f -> f.isFile && f.extension.equals("mp4", ignoreCase = true) }
            ?: return emptyList()
        return files.map { mp4 ->
            val jobId = mp4.nameWithoutExtension
            val meta = runCatching {
                val mf = File(rendersDir, "$jobId.meta.json")
                if (mf.isFile) JSONObject(mf.readText(Charsets.UTF_8)) else null
            }.getOrNull()
            StudioRenderArtifact(
                jobId = jobId,
                file = mp4,
                createdAtMs = meta?.optLong("createdAtMs", mp4.lastModified()) ?: mp4.lastModified(),
                sizeBytes = mp4.length(),
                width = meta?.optInt("width", 0) ?: 0,
                height = meta?.optInt("height", 0) ?: 0,
                durationMs = meta?.optLong("durationMs", 0L) ?: 0L,
                quality = meta?.optString("quality", "").orEmpty(),
            )
        }.sortedByDescending { it.createdAtMs }
    }

    private fun extractAttr(html: String, attrName: String): String? {
        val re = Regex("""$attrName\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        return re.find(html)?.groupValues?.getOrNull(1)?.trim()
    }
}
