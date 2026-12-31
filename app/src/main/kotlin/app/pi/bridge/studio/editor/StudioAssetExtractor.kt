package app.pi.bridge.studio.editor

import android.content.Context
import app.pi.runtime.ActiveSystemLayout
import org.brotli.dec.BrotliInputStream
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lazily unpacks the bundled official HyperFrames Studio SPA (`studio-app.pack.br`),
 * standalone Node 22 server (`studio-server.bundle.mjs.br`), and preview runtime
 * (`hyperframe.runtime.iife.js.br`) into `<activeSystem.hostMediaDir>/studio-editor/`
 * ONLY when the user opens Studio.
 *
 * Cold-start cost: 0 ms. Headless cost: 0 bytes extracted.
 * Subsequent opens hit the `.manifest-stamp` fast path in < 1 ms.
 */
object StudioAssetExtractor {

    private const val ASSET_ROOT = "studio-editor"
    private const val MANIFEST_ASSET = "$ASSET_ROOT/studio-manifest.json"
    private const val APP_PACK_ASSET = "$ASSET_ROOT/studio-app.pack.br"
    private const val SERVER_ASSET = "$ASSET_ROOT/studio-server.bundle.mjs.br"
    private const val RUNTIME_ASSET = "$ASSET_ROOT/hyperframe.runtime.iife.js.br"

    data class ExtractedRuntime(
        val rootDir: File,
        val studioDistDir: File,
        val serverScriptFile: File,
        val runtimeJsFile: File,
        val stamp: String,
    )

    fun ensureExtracted(context: Context, layout: ActiveSystemLayout): ExtractedRuntime {
        val appCtx = context.applicationContext
        val manifestRaw = appCtx.assets.open(MANIFEST_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val manifest = JSONObject(manifestRaw)
        val stamp = listOf(
            manifest.optString("version", "0"),
            manifest.optString("appPackSha256", ""),
            manifest.optString("serverSha256", ""),
            manifest.optString("runtimeSha256", ""),
        ).joinToString("|")

        val rootDir = File(layout.hostMediaDir, "studio-editor")
        val distDir = File(rootDir, "dist")
        val serverFile = File(rootDir, "studio-server.bundle.mjs")
        val runtimeFile = File(rootDir, "hyperframe.runtime.iife.js")
        val stampFile = File(rootDir, ".manifest-stamp")

        if (
            stampFile.isFile &&
            runCatching { stampFile.readText(Charsets.UTF_8).trim() }.getOrNull() == stamp &&
            File(distDir, "index.html").isFile &&
            serverFile.isFile &&
            runtimeFile.isFile
        ) {
            return ExtractedRuntime(rootDir, distDir, serverFile, runtimeFile, stamp)
        }

        rootDir.mkdirs()

        // 1. Unpack official Studio SPA archive atomically into dist/
        val stageDist = File(rootDir, "dist.stage.${System.currentTimeMillis()}")
        stageDist.mkdirs()
        val packRaw = readBrotliAsset(appCtx, APP_PACK_ASSET)
        unpackStudioPackBytes(packRaw, stageDist)
        if (distDir.exists()) distDir.deleteRecursively()
        if (!stageDist.renameTo(distDir)) {
            stageDist.copyRecursively(distDir, overwrite = true)
            stageDist.deleteRecursively()
        }

        // 2. Unpack standalone Node 22 studio-server bundle
        val serverRaw = readBrotliAsset(appCtx, SERVER_ASSET)
        StudioAtomicFileStore.writeBytesAtomic(serverFile, serverRaw)

        // 3. Unpack official HyperFrames preview runtime IIFE
        val runtimeRaw = readBrotliAsset(appCtx, RUNTIME_ASSET)
        StudioAtomicFileStore.writeBytesAtomic(runtimeFile, runtimeRaw)

        // 4. Write stamp last so interrupted extraction always self-heals on next open
        StudioAtomicFileStore.writeTextAtomic(stampFile, "$stamp\n")
        return ExtractedRuntime(rootDir, distDir, serverFile, runtimeFile, stamp)
    }

    /**
     * Unpacks the binary pack emitted by `tools/studio-mobile/build-studio.mjs`:
     *   [4-byte uint32 BE headerLen][UTF-8 JSON { version: 1, files: [{ path, offset, length }] }][raw bytes]
     */
    internal fun unpackStudioPackBytes(raw: ByteArray, destDir: File): List<String> {
        require(raw.size >= 8) { "studio-app.pack is truncated (${raw.size} bytes)" }
        val headerLen = ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        require(headerLen > 0 && 4 + headerLen <= raw.size) { "Invalid pack header length: $headerLen" }
        val headerJson = JSONObject(String(raw, 4, headerLen, Charsets.UTF_8))
        val files = headerJson.getJSONArray("files")
        val bodyOffset = 4 + headerLen
        val canonicalDest = destDir.canonicalFile
        val written = ArrayList<String>(files.length())

        for (i in 0 until files.length()) {
            val entry = files.getJSONObject(i)
            val relPath = entry.getString("path").replace('\\', '/').trimStart('/')
            require(!relPath.contains("..") && relPath.isNotEmpty()) { "Unsafe pack entry path: $relPath" }
            val offset = entry.getInt("offset")
            val length = entry.getInt("length")
            require(offset >= 0 && length >= 0 && bodyOffset + offset + length <= raw.size) {
                "Pack entry out of bounds: $relPath"
            }
            val target = File(destDir, relPath).canonicalFile
            require(target.path.startsWith(canonicalDest.path + File.separator)) {
                "Pack entry escaped destination: $relPath"
            }
            target.parentFile?.mkdirs()
            target.outputStream().use { out ->
                out.write(raw, bodyOffset + offset, length)
            }
            written.add(relPath)
        }
        return written
    }

    private fun readBrotliAsset(context: Context, assetPath: String): ByteArray {
        return context.assets.open(assetPath).use { raw ->
            BrotliInputStream(raw).use { br ->
                val out = ByteArrayOutputStream(256 * 1024)
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = br.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }
    }
}
