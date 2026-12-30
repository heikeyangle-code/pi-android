package app.pi.bridge.studio.editor

import android.content.Context
import org.brotli.dec.BrotliInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 100% offline unpacker for the 461 official upstream HyperFrames registry items
 * (`catalog-index.json` + Brotli-compressed `registry-bundle.json.br`) and 19 bundled SFX.
 *
 * Installs real template/component files honoring `hyperframes.json#paths` and atomically
 * records installed provenance into `hyperframes.json#registryItems[]` (1:1 upstream `add`).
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
        val filesWritten: List<String> = emptyList(),
        val error: String? = null,
    )

    /**
     * Decompresses `registry-bundle.json.br` offline, extracts every file belonging to [itemName]
     * into `<projectDir>/<paths.components|paths.blocks>/<itemName>/`, and records provenance in
     * `hyperframes.json#registryItems[]`.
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
        val isComponent = rawType.endsWith("component", ignoreCase = true)

        val (blocksDir, componentsDir, _) = StudioProjectScanner.readHyperframesPaths(projectDir)
        val destBaseRel = if (isComponent) "$componentsDir/$itemName" else "$blocksDir/$itemName"
        val destBase = File(projectDir, destBaseRel).apply { mkdirs() }

        val written = ArrayList<String>()
        var entryHtmlRel: String? = null
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val rawRel = keys.next().trim().replace('\\', '/').trimStart('/')
            if (rawRel.isEmpty() || rawRel.contains("..")) continue
            val content = filesObj.optString(rawRel, "")
            val leafName = rawRel.substringAfterLast('/')
            val outFile = File(destBase, leafName)
            StudioAtomicFileStore.writeTextAtomic(outFile, content)
            val projectRel = "$destBaseRel/$leafName"
            written.add(projectRel)
            if (entryHtmlRel == null && (leafName.equals("index.html", ignoreCase = true) || leafName.endsWith(".html", ignoreCase = true))) {
                entryHtmlRel = projectRel
            }
        }
        if (entryHtmlRel != null) {
            StudioProjectScanner.recordRegistryItemInConfig(projectDir, itemName, rawType, entryHtmlRel)
        }
        return InstallResult(
            ok = written.isNotEmpty(),
            name = itemName,
            entryRelativePath = entryHtmlRel,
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
