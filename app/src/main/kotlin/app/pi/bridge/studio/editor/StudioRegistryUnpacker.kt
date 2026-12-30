package app.pi.bridge.studio.editor

import android.content.Context
import org.brotli.dec.BrotliInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File

/**
 * 100% offline unpacker for all 461 official upstream HyperFrames v0.10.82 registry items
 * (`catalog-index.json` + Brotli-compressed `registry-bundle.json.br`) and 19 bundled SFX.
 *
 * Strictly follows upstream `packages/cli/src/commands/add.ts`:
 *  - Reads each item's `registry-item.json` `files[]` manifest and honors exact `target` paths.
 *  - Remaps `compositions/` -> `hyperframes.json#paths.blocks` and `compositions/components/`
 *    -> `hyperframes.json#paths.components`, preserving nested subdirectories (never flattening).
 *  - Resolves `primaryInstalledTarget` (`hyperframes:snippet` -> `hyperframes:composition` -> first)
 *    and inspects `<template>` `[data-composition-id]` / `data-duration` for clean mounting.
 *  - Records provenance into `hyperframes.json#registryItems[]`.
 */
object StudioRegistryUnpacker {

    private const val CATALOG_ASSET = "pi-media-v2/skills/hyperframes/catalog-index.json"
    private const val BUNDLE_ASSET = "pi-media-v2/skills/hyperframes/registry-bundle.json.br"
    private const val SFX_ASSET_DIR = "pi-media-v2/skills/media-audio-sfx/assets/sfx"

    @Volatile private var cachedCatalog: List<StudioCatalogItem>? = null
    @Volatile private var cachedBundleJson: JSONObject? = null
    @Volatile private var cachedSfx: List<StudioSfxItem>? = null

    fun loadCatalog(context: Context): List<StudioCatalogItem> {
        cachedCatalog?.let { return it }
        val items = runCatching {
            val raw = context.assets.open(CATALOG_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    val tagsArr = o.optJSONArray("tags")
                    val tags = ArrayList<String>()
                    if (tagsArr != null) {
                        for (j in 0 until tagsArr.length()) {
                            tagsArr.optString(j)?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
                        }
                    }
                    val type = o.optString("type", "component")
                    add(
                        StudioCatalogItem(
                            name = name,
                            title = o.optString("title", name).ifBlank { name },
                            type = type,
                            rawType = "hyperframes:$type",
                            category = tags.firstOrNull() ?: type,
                            description = o.optString("description", ""),
                            tags = tags,
                            previewUrl = o.optString("preview", "").trim(),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
        if (items.isNotEmpty()) cachedCatalog = items
        return items
    }

    fun loadBundledSfx(context: Context): List<StudioSfxItem> {
        cachedSfx?.let { return it }
        val list = runCatching {
            val files = context.assets.list(SFX_ASSET_DIR)?.sorted().orEmpty()
            files.filter { it.endsWith(".mp3", ignoreCase = true) || it.endsWith(".wav", ignoreCase = true) }
                .map { fileName ->
                    val stem = fileName.substringBeforeLast('.')
                    val category = when {
                        stem.contains("whoosh") || stem.contains("riser") -> "Transition"
                        stem.contains("impact") || stem.contains("glitch") -> "Impact"
                        stem.contains("click") || stem.contains("pop") || stem.contains("key") || stem.contains("typing") -> "UI"
                        else -> "Accent"
                    }
                    StudioSfxItem(
                        name = stem,
                        label = stem.replace('-', ' ').replaceFirstChar { it.uppercaseChar() },
                        assetPath = "$SFX_ASSET_DIR/$fileName",
                        category = category,
                    )
                }
        }.getOrDefault(emptyList())
        if (list.isNotEmpty()) cachedSfx = list
        return list
    }

    data class InstallResult(
        val ok: Boolean,
        val name: String,
        val entryRelativePath: String? = null,
        val compositionId: String? = null,
        val durationSec: Double? = null,
        val isMountableSubComposition: Boolean = false,
        val filesWritten: List<String> = emptyList(),
        val error: String? = null,
    )

    /** Upstream `packages/cli/src/commands/add.ts#remapTarget` 1:1 port. */
    internal fun remapTarget(
        rawType: String,
        originalTarget: String,
        blocksDir: String,
        componentsDir: String,
    ): String {
        val cleanTarget = originalTarget.trim().replace('\\', '/').trimStart('/')
        val cleanBlocks = blocksDir.trimEnd('/')
        val cleanComponents = componentsDir.trimEnd('/')
        return when (rawType) {
            "hyperframes:block" -> {
                if (cleanTarget.startsWith("compositions/")) {
                    "$cleanBlocks/${cleanTarget.removePrefix("compositions/")}"
                } else {
                    cleanTarget
                }
            }
            "hyperframes:component" -> {
                if (cleanTarget.startsWith("compositions/components/")) {
                    "$cleanComponents/${cleanTarget.removePrefix("compositions/components/")}"
                } else {
                    cleanTarget
                }
            }
            else -> cleanTarget
        }
    }

    /**
     * Decompresses `registry-bundle.json.br` offline, extracts every file belonging to [itemName]
     * with full upstream target remapping & nested subdirectory preservation, and records
     * provenance in `hyperframes.json#registryItems[]`.
     */
    fun installRegistryItem(
        context: Context,
        projectDir: File,
        itemName: String,
    ): InstallResult {
        val bundle = loadBundle(context)
            ?: return InstallResult(false, itemName, error = "Unable to open offline registry bundle")
        val entry = bundle.optJSONObject(itemName)
            ?: return InstallResult(false, itemName, error = "Item not found in offline bundle: $itemName")
        val filesObj = entry.optJSONObject("files")
            ?: return InstallResult(false, itemName, error = "No files in registry entry: $itemName")
        val rawType = entry.optString("type", "hyperframes:component")
        val (blocksDir, componentsDir, _) = StudioProjectScanner.readHyperframesPaths(projectDir)

        // Parse upstream `registry-item.json` manifest when present to get exact `target` paths and primary entry
        val manifestObj = filesObj.optString("registry-item.json", "").takeIf { it.isNotBlank() }?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        val manifestFiles = manifestObj?.optJSONArray("files")
        val targetBySourcePath = LinkedHashMap<String, Pair<String, String>>() // sourcePath -> (remappedTarget, fileType)
        if (manifestFiles != null) {
            for (i in 0 until manifestFiles.length()) {
                val f = manifestFiles.optJSONObject(i) ?: continue
                val srcPath = f.optString("path", "").trim().replace('\\', '/').trimStart('/')
                val rawTarget = f.optString("target", "").trim().replace('\\', '/').trimStart('/')
                val fType = f.optString("type", "")
                if (srcPath.isNotEmpty() && rawTarget.isNotEmpty() && !rawTarget.contains("..")) {
                    val remapped = remapTarget(rawType, rawTarget, blocksDir, componentsDir)
                    targetBySourcePath[srcPath] = remapped to fType
                }
            }
        }

        val written = ArrayList<String>()
        var snippetTarget: String? = null
        var compTarget: String? = null
        var fallbackHtmlTarget: String? = null
        var primaryHtmlContent: String? = null

        val canonicalRoot = projectDir.canonicalFile
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val rawRel = keys.next().trim().replace('\\', '/').trimStart('/')
            if (rawRel.isEmpty() || rawRel.contains("..") || rawRel == "registry-item.json" || rawRel == "TEMPLATE.md") continue
            val content = filesObj.optString(rawRel, "")
            val mapped = targetBySourcePath[rawRel]
            val targetRel = when {
                mapped != null -> mapped.first
                rawType == "hyperframes:example" -> "$blocksDir/$itemName/$rawRel"
                rawType == "hyperframes:component" -> "$componentsDir/$itemName/$rawRel"
                else -> "$blocksDir/$itemName/$rawRel"
            }
            if (targetRel.contains("..")) continue
            val outFile = File(projectDir, targetRel)
            // Enforce directory containment
            if (!outFile.canonicalFile.path.startsWith(canonicalRoot.path)) continue
            outFile.parentFile?.mkdirs()
            StudioAtomicFileStore.writeTextAtomic(outFile, content)
            written.add(targetRel)

            val fType = mapped?.second.orEmpty()
            if (fType == "hyperframes:snippet" && snippetTarget == null) {
                snippetTarget = targetRel
                primaryHtmlContent = content
            } else if (fType == "hyperframes:composition" && compTarget == null) {
                compTarget = targetRel
                if (primaryHtmlContent == null) primaryHtmlContent = content
            } else if (fallbackHtmlTarget == null && targetRel.endsWith(".html", ignoreCase = true) && !targetRel.endsWith("/demo.html", ignoreCase = true)) {
                fallbackHtmlTarget = targetRel
                if (primaryHtmlContent == null) primaryHtmlContent = content
            }
        }

        val primaryTarget = snippetTarget ?: compTarget ?: fallbackHtmlTarget ?: written.firstOrNull()
        var compId: String? = null
        var durSec: Double? = null
        var mountable = false
        if (primaryHtmlContent != null) {
            val inspected = inspectInstalledHtml(primaryHtmlContent)
            compId = inspected.first
            durSec = inspected.second
            mountable = compId != null
        }

        if (primaryTarget != null) {
            StudioProjectScanner.recordRegistryItemInConfig(projectDir, itemName, rawType, primaryTarget)
        }
        return InstallResult(
            ok = written.isNotEmpty(),
            name = itemName,
            entryRelativePath = primaryTarget,
            compositionId = compId,
            durationSec = durSec,
            isMountableSubComposition = mountable,
            filesWritten = written,
            error = if (written.isEmpty()) "No files extracted" else null,
        )
    }

    /**
     * Copies a bundled offline SFX asset into `<projectDir>/assets/audio/<name>.mp3`
     * and returns its project-relative path (e.g. `assets/audio/whoosh.mp3`).
     */
    fun copyBundledSfxToProject(
        context: Context,
        projectDir: File,
        sfx: StudioSfxItem,
    ): String? = runCatching {
        val fileName = sfx.assetPath.substringAfterLast('/')
        val outFile = File(projectDir, "assets/audio/$fileName")
        val bytes = context.assets.open(sfx.assetPath).use { it.readBytes() }
        StudioAtomicFileStore.writeBytesAtomic(outFile, bytes)
        "assets/audio/$fileName"
    }.getOrNull()

    fun clearMemoryCaches() {
        cachedBundleJson = null
    }

    /** Mirrors upstream `componentMount` / `compositionRootId` from `packages/cli/src/commands/add.ts`. */
    internal fun inspectInstalledHtml(html: String): Pair<String?, Double?> = runCatching {
        val doc = Jsoup.parse(html)
        val tpl = doc.selectFirst("template")
        val searchRoot = tpl?.let { Jsoup.parseBodyFragment(it.html()).body() } ?: doc
        val compEl = searchRoot.selectFirst("[data-composition-id]")
        val id = compEl?.attr("data-composition-id")?.trim()?.takeIf { it.isNotEmpty() }
        val durRaw = doc.selectFirst("html")?.attr("data-composition-duration")?.trim()?.takeIf { it.isNotEmpty() }
            ?: compEl?.attr("data-duration")?.trim()?.takeIf { it.isNotEmpty() }
        val durMs = durRaw?.let { app.pi.bridge.studio.StudioTimelineParsingHelpers.parseDurationMs(it) }
        id to durMs?.let { it / 1000.0 }
    }.getOrDefault(null to null)

    private fun loadBundle(context: Context): JSONObject? {
        cachedBundleJson?.let { return it }
        val loaded = runCatching {
            context.assets.open(BUNDLE_ASSET).use { raw ->
                BrotliInputStream(raw).bufferedReader(Charsets.UTF_8).use { reader ->
                    JSONObject(reader.readText())
                }
            }
        }.getOrNull()
        if (loaded != null) cachedBundleJson = loaded
        return loaded
    }
}
