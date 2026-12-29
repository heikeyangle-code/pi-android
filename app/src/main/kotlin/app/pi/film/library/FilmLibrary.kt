package app.pi.film.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class FilmLibraryException(message: String) : Exception(message)

/**
 * OpenFilm Community Library client (mirrors `packages/openfilm/studio/server/community-library.mjs`).
 *
 * - Catalog v2: `${libraryBase}/community/v2/catalog.json` (every pack, its words, licence, version, shard).
 * - Shards:    `${libraryBase}/community/v2/shards/<sha256>.json` (never change once published).
 * - Blobs:     `${libraryBase}/community/v1/blobs/<sha256>` (content-addressed files, verified on every download).
 *
 * The catalog is always fetched live on refresh so newly published packs/items appear automatically.
 * Everything downloaded is cached under [cacheRoot] (`community/v2/…`, `community/v1/blobs/…`), so the
 * library keeps working offline once read.
 */
class FilmLibrary(
    private val cacheRoot: File,
    private val libraryBase: String = DEFAULT_LIBRARY_BASE,
    private val fetcher: (String) -> ByteArray = { url -> httpGet(url) },
) {
    private val base = libraryBase.trimEnd('/')
    private val catalogFile: File get() = File(cacheRoot, "community/v2/catalog.json")
    private val metaFile: File get() = File(cacheRoot, "meta.json")
    private val shardsDir: File get() = File(cacheRoot, "community/v2/shards")
    private val blobsDir: File get() = File(cacheRoot, "community/v1/blobs")
    private val lock = Any()

    companion object {
        const val DEFAULT_LIBRARY_BASE = "https://openfilm.dev/library"
        private const val MAX_CATALOG = 2 * 1024 * 1024
        private const val MAX_FILE = 8 * 1024 * 1024
        private const val MAX_MEDIA = 50 * 1024 * 1024
        private const val REFRESH_TTL_MS = 5 * 60_000L

        fun forApp(context: android.content.Context, libraryBase: String = DEFAULT_LIBRARY_BASE): FilmLibrary {
            val root = File(context.applicationContext.filesDir, "openfilm-library")
            return FilmLibrary(root, libraryBase)
        }

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        fun httpGet(url: String): ByteArray {
            var current = URL(url)
            var redirects = 0
            while (true) {
                val conn = (current.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 25000
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", "pi-android-openfilm/1.0")
                    setRequestProperty("Accept-Encoding", "identity")
                }
                val code = try {
                    conn.responseCode
                } catch (err: Exception) {
                    conn.disconnect()
                    throw FilmLibraryException("网络不可用：${err.message ?: err.javaClass.simpleName}")
                }
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) throw FilmLibraryException("HTTP $code 但没有跳转地址")
                    if (++redirects > 5) throw FilmLibraryException("跳转次数过多")
                    current = URL(URL(current, loc).toString())
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    throw FilmLibraryException("HTTP $code：$url")
                }
                val bytes = try {
                    conn.inputStream.use { readBounded(it, MAX_MEDIA) }
                } catch (err: Exception) {
                    throw FilmLibraryException("读取失败：${err.message ?: err.javaClass.simpleName}")
                } finally {
                    conn.disconnect()
                }
                return bytes
            }
        }

        private fun readBounded(input: InputStream, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) throw FilmLibraryException("响应超过大小上限")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp-${System.nanoTime()}")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun cachedCatalog(): JSONObject? {
        if (!catalogFile.isFile) return null
        return runCatching { JSONObject(catalogFile.readText(Charsets.UTF_8)) }.getOrNull()
            ?.takeIf { it.optInt("version", 0) == 2 && it.optJSONArray("packs") != null }
    }

    private fun cachedAtMs(): Long = metaFile.takeIf { it.isFile }
        ?.let { runCatching { JSONObject(it.readText(Charsets.UTF_8)).optLong("updatedAtMs", 0L) }.getOrDefault(0L) }
        ?: 0L

    /** Refreshes the catalog from the live endpoint; falls back to the cached copy when offline. */
    fun refreshCatalog(force: Boolean = true): JSONObject = synchronized(lock) {
        val cached = cachedCatalog()
        val freshEnough = cached != null && !force && System.currentTimeMillis() - cachedAtMs() < REFRESH_TTL_MS
        if (freshEnough) return packSummary(cached!!, offline = false, fromCache = true)
        return try {
            val bytes = fetcher("$base/community/v2/catalog.json")
            if (bytes.size > MAX_CATALOG) throw FilmLibraryException("catalog 超过大小上限")
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            if (json.optInt("version", 0) != 2 || json.optJSONArray("packs") == null) {
                throw FilmLibraryException("无效的社区目录（version != 2）")
            }
            writeAtomic(catalogFile, bytes)
            writeAtomic(
                metaFile,
                JSONObject()
                    .put("updatedAtMs", System.currentTimeMillis())
                    .put("packs", json.optJSONArray("packs")?.length() ?: 0)
                    .toString().toByteArray(Charsets.UTF_8),
            )
            packSummary(json, offline = false, fromCache = false)
        } catch (err: Exception) {
            if (cached != null) {
                packSummary(cached, offline = true, fromCache = true).put("warning", err.message ?: "offline")
            } else {
                throw FilmLibraryException("无法获取素材库目录（且无本地缓存）：${err.message ?: err.javaClass.simpleName}")
            }
        }
    }

    private fun currentCatalog(): JSONObject = cachedCatalog() ?: run {
        val bytes = fetcher("$base/community/v2/catalog.json")
        if (bytes.size > MAX_CATALOG) throw FilmLibraryException("catalog 超过大小上限")
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        if (json.optInt("version", 0) != 2 || json.optJSONArray("packs") == null) {
            throw FilmLibraryException("无效的社区目录（version != 2）")
        }
        writeAtomic(catalogFile, bytes)
        writeAtomic(
            metaFile,
            JSONObject()
                .put("updatedAtMs", System.currentTimeMillis())
                .put("packs", json.optJSONArray("packs")?.length() ?: 0)
                .toString().toByteArray(Charsets.UTF_8),
        )
        json
    }

    private fun localized(obj: JSONObject?, fallback: String = ""): String {
        if (obj == null) return fallback
        for (key in listOf("zh-CN", "en")) {
            val v = obj.optString(key, "").trim()
            if (v.isNotEmpty()) return v
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val v = obj.optString(keys.next(), "").trim()
            if (v.isNotEmpty()) return v
        }
        return fallback
    }

    private fun packSummary(catalog: JSONObject, offline: Boolean, fromCache: Boolean): JSONObject {
        val starter = catalog.optJSONArray("starter") ?: JSONArray()
        val starterSet = HashSet<String>()
        for (i in 0 until starter.length()) starterSet.add(starter.optString(i))
        val packsArr = JSONArray()
        val packs = catalog.optJSONArray("packs") ?: JSONArray()
        for (i in 0 until packs.length()) {
            val p = packs.optJSONObject(i) ?: continue
            val id = p.optString("id")
            val nameObj = p.optJSONObject("name")
            val shard = p.optJSONObject("shard")
            packsArr.put(JSONObject().apply {
                put("id", id)
                put("by", p.optString("by"))
                put("name", localized(nameObj, id))
                put("names", nameObj ?: JSONObject())
                put("about", p.optString("about"))
                put("license", p.optString("license"))
                put("version", p.optInt("version"))
                put("revision", p.optString("revision"))
                put("count", p.optInt("count", p.optJSONArray("items")?.length() ?: 0))
                put("starter", id in starterSet)
                put("shard", shard?.optString("sha256") ?: "")
                put("shardBytes", shard?.optLong("bytes", 0L) ?: 0L)
            })
        }
        return JSONObject().apply {
            put("ok", true)
            put("version", 2)
            put("packs", packsArr)
            put("packCount", packsArr.length())
            put("starter", starter)
            put("updatedAtMs", cachedAtMs())
            put("offline", offline)
            put("fromCache", fromCache)
            put("cacheDir", cacheRoot.absolutePath)
        }
    }

    private fun findPack(catalog: JSONObject, packId: String): JSONObject? {
        val packs = catalog.optJSONArray("packs") ?: return null
        for (i in 0 until packs.length()) {
            val p = packs.optJSONObject(i) ?: continue
            if (p.optString("id") == packId) return p
        }
        return null
    }

    private fun shardFor(pack: JSONObject): JSONObject {
        val packId = pack.optString("id")
        val shard = pack.optJSONObject("shard") ?: throw FilmLibraryException("素材包 $packId 缺少 shard")
        val sha = shard.optString("sha256")
        val bytes = shard.optLong("bytes", 0L)
        if (sha.length != 64) throw FilmLibraryException("素材包 $packId 的 shard 校验值无效")
        val cached = File(shardsDir, "$sha.json")
        if (cached.isFile) {
            val data = runCatching { cached.readBytes() }.getOrNull()
            if (data != null && (bytes <= 0L || data.size.toLong() == bytes) && sha256Hex(data) == sha) {
                return JSONObject(String(data, Charsets.UTF_8))
            }
        }
        val data = fetcher("$base/community/v2/shards/$sha.json")
        if (bytes > 0L && data.size.toLong() != bytes) throw FilmLibraryException("shard 大小不匹配（$packId）")
        if (sha256Hex(data) != sha) throw FilmLibraryException("shard 校验失败（$packId）")
        writeAtomic(cached, data)
        return JSONObject(String(data, Charsets.UTF_8))
    }

    private fun itemSummary(record: JSONObject, pack: JSONObject): JSONObject {
        val cid = record.optString("id")
        val kind = cid.substringBefore('/', "")
        val filesObj = record.optJSONObject("files") ?: JSONObject()
        val fileNames = JSONArray()
        val fk = filesObj.keys()
        while (fk.hasNext()) fileNames.put(fk.next())
        return JSONObject().apply {
            put("id", cid)
            put("kind", kind)
            put("pack", pack.optString("id"))
            put("name", localized(record.optJSONObject("name"), cid))
            put("about", record.optString("about"))
            put("tags", record.optJSONArray("tags") ?: JSONArray())
            put("by", record.optString("by"))
            put("durationMs", record.optLong("durationMs", 0L))
            put("license", record.optString("license"))
            put("version", record.optInt("version", 1))
            put("revision", record.optString("revision"))
            put("files", fileNames)
            put("totalBytes", run {
                var sum = 0L
                val keys = filesObj.keys()
                while (keys.hasNext()) sum += filesObj.optJSONObject(keys.next())?.optLong("bytes", 0L) ?: 0L
                sum
            })
        }
    }

    private fun matches(record: JSONObject, query: String?, kind: String?): Boolean {
        val cid = record.optString("id")
        if (!kind.isNullOrBlank() && !cid.startsWith("$kind/")) return false
        if (query.isNullOrBlank()) return true
        val q = query.lowercase()
        val hay = StringBuilder()
        hay.append(cid).append(' ')
        hay.append(record.optString("about")).append(' ')
        val nameObj = record.optJSONObject("name")
        if (nameObj != null) {
            val k = nameObj.keys()
            while (k.hasNext()) hay.append(nameObj.optString(k.next())).append(' ')
        }
        val tags = record.optJSONArray("tags")
        if (tags != null) for (i in 0 until tags.length()) hay.append(tags.optString(i)).append(' ')
        return hay.toString().lowercase().contains(q)
    }

    /** Lists one pack's items (filtered by optional query / kind). */
    fun packItems(packId: String, query: String? = null, kind: String? = null, limit: Int = 200): JSONObject {
        val catalog = currentCatalog()
        val pack = findPack(catalog, packId) ?: throw FilmLibraryException("未找到素材包：$packId")
        val shard = shardFor(pack)
        val items = shard.optJSONArray("items") ?: JSONArray()
        val out = JSONArray()
        val max = limit.coerceIn(1, 2000)
        var i = 0
        while (i < items.length() && out.length() < max) {
            val rec = items.optJSONObject(i)
            i++
            if (rec == null || !matches(rec, query, kind)) continue
            out.put(itemSummary(rec, pack))
        }
        return JSONObject().apply {
            put("ok", true)
            put("pack", packId)
            put("total", items.length())
            put("count", out.length())
            put("items", out)
        }
    }

    /** Searches every pack's shard (shards are cached; a pack whose shard cannot be read is skipped with a warning). */
    fun search(query: String, kind: String? = null, limit: Int = 40): JSONObject {
        val catalog = currentCatalog()
        val packs = catalog.optJSONArray("packs") ?: JSONArray()
        val out = JSONArray()
        val warnings = JSONArray()
        val max = limit.coerceIn(1, 200)
        var i = 0
        while (i < packs.length() && out.length() < max) {
            val pack = packs.optJSONObject(i)
            i++
            if (pack == null) continue
            val shard = runCatching { shardFor(pack) }.getOrElse { err ->
                warnings.put("${pack.optString("id")}: ${err.message}")
                continue
            }
            val items = shard.optJSONArray("items") ?: continue
            var j = 0
            while (j < items.length() && out.length() < max) {
                val rec = items.optJSONObject(j)
                j++
                if (rec == null || !matches(rec, query, kind)) continue
                out.put(itemSummary(rec, pack))
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("query", query)
            put("count", out.length())
            put("items", out)
            if (warnings.length() > 0) put("warnings", warnings)
        }
    }

    private fun findItem(itemCid: String, packId: String?): Pair<JSONObject, JSONObject> {
        val catalog = currentCatalog()
        if (!packId.isNullOrBlank()) {
            val pack = findPack(catalog, packId) ?: throw FilmLibraryException("未找到素材包：$packId")
            val shard = shardFor(pack)
            val items = shard.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val rec = items.optJSONObject(i) ?: continue
                if (rec.optString("id") == itemCid) return rec to pack
            }
            throw FilmLibraryException("素材包 $packId 中没有 $itemCid")
        }
        val packs = catalog.optJSONArray("packs") ?: JSONArray()
        var lastError: Exception? = null
        for (i in 0 until packs.length()) {
            val pack = packs.optJSONObject(i) ?: continue
            val shard = runCatching { shardFor(pack) }.getOrElse { err -> lastError = err as? Exception; continue }
            val items = shard.optJSONArray("items") ?: continue
            for (j in 0 until items.length()) {
                val rec = items.optJSONObject(j) ?: continue
                if (rec.optString("id") == itemCid) return rec to pack
            }
        }
        throw FilmLibraryException("未找到素材：$itemCid${lastError?.let { "（${it.message}）" } ?: ""}")
    }

    private fun blob(sha: String, bytes: Long): File {
        val cached = File(blobsDir, sha)
        if (cached.isFile) {
            val data = runCatching { cached.readBytes() }.getOrNull()
            if (data != null && (bytes <= 0L || data.size.toLong() == bytes) && sha256Hex(data) == sha) return cached
        }
        val limit = if (bytes > MAX_FILE) MAX_MEDIA else MAX_FILE
        val data = fetcher("$base/community/v1/blobs/$sha")
        if (data.size > limit) throw FilmLibraryException("素材文件超过大小上限（$sha）")
        if (bytes > 0L && data.size.toLong() != bytes) throw FilmLibraryException("素材文件大小不匹配（$sha）")
        if (sha256Hex(data) != sha) throw FilmLibraryException("素材文件校验失败（$sha）")
        writeAtomic(cached, data)
        return cached
    }

    private fun safeRelative(key: String): String {
        if (key.isBlank() || key.startsWith("/") || key.contains('\\')) throw FilmLibraryException("非法文件名：$key")
        for (part in key.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") throw FilmLibraryException("非法文件名：$key")
        }
        return key
    }

    /** Downloads and installs one library item into `<projectDir>/assets/library/<kind>-<slug>/`. */
    fun install(projectDir: File, itemCid: String, packId: String? = null): JSONObject {
        val (rec, pack) = findItem(itemCid, packId)
        val kind = itemCid.substringBefore('/', "")
        val slug = itemCid.substringAfter('/', itemCid).replace('/', '-')
        val destDir = File(projectDir, "assets/library/$kind-$slug")
        destDir.mkdirs()
        val filesObj = rec.optJSONObject("files") ?: JSONObject()
        val installed = JSONArray()
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val key = safeRelative(keys.next())
            val meta = filesObj.optJSONObject(key) ?: continue
            val sha = meta.optString("sha256")
            val bytes = meta.optLong("bytes", 0L)
            if (sha.length != 64) throw FilmLibraryException("素材文件缺少校验值：$key")
            val cached = blob(sha, bytes)
            val target = File(destDir, key)
            target.parentFile?.mkdirs()
            cached.copyTo(target, overwrite = true)
            installed.put("assets/library/$kind-$slug/$key")
        }
        val manifest = JSONObject().apply {
            put("cid", itemCid)
            put("kind", kind)
            put("pack", pack.optString("id"))
            put("name", rec.optJSONObject("name") ?: JSONObject())
            put("about", rec.optString("about"))
            put("by", rec.optString("by"))
            put("license", rec.optString("license"))
            put("durationMs", rec.optLong("durationMs", 0L))
            put("installedAtMs", System.currentTimeMillis())
            put("files", filesObj)
        }
        writeAtomic(File(destDir, "saved.json"), manifest.toString(1).toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("ok", true)
            put("id", itemCid)
            put("pack", pack.optString("id"))
            put("dir", "assets/library/$kind-$slug")
            put("files", installed)
            put("item", itemSummary(rec, pack))
        }
    }

    /** Installs every item of a pack (optionally filtered by kind/query, capped by [limit] when > 0). */
    fun installPack(projectDir: File, packId: String, kind: String? = null, query: String? = null, limit: Int = 0): JSONObject {
        val catalog = currentCatalog()
        val pack = findPack(catalog, packId) ?: throw FilmLibraryException("未找到素材包：$packId")
        val shard = shardFor(pack)
        val items = shard.optJSONArray("items") ?: JSONArray()
        val installed = JSONArray()
        val failed = JSONArray()
        var count = 0
        for (i in 0 until items.length()) {
            if (limit > 0 && count >= limit) break
            val rec = items.optJSONObject(i) ?: continue
            if (!matches(rec, query, kind)) continue
            val cid = rec.optString("id")
            val res = runCatching { install(projectDir, cid, packId) }
            if (res.isSuccess) {
                installed.put(res.getOrThrow())
                count++
            } else {
                failed.put(JSONObject().put("id", cid).put("error", res.exceptionOrNull()?.message ?: "failed"))
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("pack", packId)
            put("installed", installed)
            put("count", installed.length())
            if (failed.length() > 0) put("failed", failed)
        }
    }

    fun status(): JSONObject {
        val catalog = cachedCatalog()
        val shards = shardsDir.listFiles()?.count { it.isFile } ?: 0
        val blobs = blobsDir.listFiles()?.count { it.isFile } ?: 0
        val blobBytes = blobsDir.listFiles()?.sumOf { it.length() } ?: 0L
        return JSONObject().apply {
            put("ok", true)
            put("cacheDir", cacheRoot.absolutePath)
            put("hasCatalog", catalog != null)
            put("updatedAtMs", cachedAtMs())
            put("packs", catalog?.optJSONArray("packs")?.length() ?: 0)
            put("cachedShards", shards)
            put("cachedBlobs", blobs)
            put("cachedBytes", blobBytes)
            put("libraryBase", base)
        }
    }
}
