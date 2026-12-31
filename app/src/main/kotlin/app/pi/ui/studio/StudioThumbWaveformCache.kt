package app.pi.ui.studio

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.AudioAnalysisReport
import app.pi.bridge.media.MediaAnalyzerEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Memory-bounded LRU cache (<= 24 MB) for Studio timeline video filmstrip thumbnails,
 * audio waveform peak arrays, and ITU-R BS.1770-5 LUFS / BPM beat timestamps.
 *
 * Registered directly with `PiMemoryTrimmer` so background / low-memory trim events
 * reclaim all cached bitmaps immediately.
 */
internal object StudioThumbWaveformCache {

    private const val MAX_BITMAP_CACHE_BYTES = 24 * 1024 * 1024 // 24 MB hard ceiling

    private val thumbCache = object : LruCache<String, Bitmap>(MAX_BITMAP_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    private val audioReports = ConcurrentHashMap<String, AudioAnalysisReport>()

    fun getCachedThumbnail(key: String): Bitmap? = thumbCache.get(key)

    fun getCachedAudioReport(key: String): AudioAnalysisReport? = audioReports[key]

    suspend fun loadVideoThumbnails(
        context: Context,
        projectDir: File,
        src: String,
        mediaInMs: Long,
        durationMs: Long,
        count: Int,
        thumbHeightPx: Int = 72,
    ): List<Bitmap> = withContext(Dispatchers.IO) {
        val safeCount = count.coerceIn(1, 12)
        val sourceFile = resolveLocalFile(context, projectDir, src) ?: return@withContext emptyList()
        val results = ArrayList<Bitmap>(safeCount)
        val baseKey = "${sourceFile.absolutePath}:${sourceFile.lastModified()}:$mediaInMs:$durationMs:$safeCount"

        var allHit = true
        for (i in 0 until safeCount) {
            val cached = thumbCache.get("$baseKey#$i")
            if (cached != null && !cached.isRecycled) {
                results.add(cached)
            } else {
                allHit = false
                break
            }
        }
        if (allHit && results.size == safeCount) return@withContext results

        results.clear()
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(sourceFile.absolutePath)
            val stepMs = (durationMs.coerceAtLeast(200L) / safeCount.coerceAtLeast(1)).coerceAtLeast(100L)
            for (i in 0 until safeCount) {
                val tsUs = (mediaInMs + i * stepMs) * 1000L
                val raw = mmr.getFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val scale = thumbHeightPx.toFloat() / raw.height.coerceAtLeast(1).toFloat()
                val targetW = (raw.width * scale).toInt().coerceIn(32, 220)
                val scaled = if (raw.height > thumbHeightPx) {
                    Bitmap.createScaledBitmap(raw, targetW, thumbHeightPx, true).also {
                        if (it !== raw) raw.recycle()
                    }
                } else {
                    raw
                }
                thumbCache.put("$baseKey#$i", scaled)
                results.add(scaled)
            }
        } catch (_: Throwable) {
            // Best-effort filmstrip; timeline renders clean placeholder bars if probe fails
        } finally {
            runCatching { mmr.release() }
        }
        results
    }

    suspend fun loadAudioAnalysis(
        context: Context,
        projectDir: File,
        src: String,
    ): AudioAnalysisReport? = withContext(Dispatchers.IO) {
        val clean = src.trim()
        if (clean.isEmpty()) return@withContext null
        val resolved = resolveLocalPathOrUri(projectDir, clean)
        audioReports[resolved]?.let { return@withContext it }
        val report = runCatching {
            MediaAnalyzerEngine.analyzeAudio(
                context = context.applicationContext,
                source = resolved,
                waveformBuckets = 72,
                computeBeats = true,
            )
        }.getOrNull()
        if (report != null) {
            audioReports[resolved] = report
        }
        report
    }

    /**
     * Lazily loads & caches official HyperFrames catalog preview thumbnails (`https://static.heygen.ai/...`)
     * into Android `appCacheDir/hyperframes/catalog-thumbs/` + the bounded 24 MB memory LRU.
     * Returns null immediately offline or on timeout so the UI cleanly renders a lightweight badge.
     */
    suspend fun loadCatalogThumb(
        context: Context,
        previewUrl: String,
        maxWidthPx: Int = 240,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val url = previewUrl.trim()
        if (!url.startsWith("https://", ignoreCase = true)) return@withContext null
        val memKey = "cat:$url"
        thumbCache.get(memKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val cacheDir = File(context.applicationContext.cacheDir, "hyperframes/catalog-thumbs").apply { mkdirs() }
        val fileName = "${app.pi.bridge.studio.editor.StudioAtomicFileStore.sha256Text(url).take(24)}.img"
        val diskFile = File(cacheDir, fileName)

        val bytes = if (diskFile.isFile && diskFile.length() in 64L..(2 * 1024 * 1024L)) {
            runCatching { diskFile.readBytes() }.getOrNull()
        } else {
            runCatching {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 3500
                    readTimeout = 4500
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode == 200) {
                        val data = conn.inputStream.use { it.readBytes() }
                        if (data.size in 64..(2 * 1024 * 1024)) {
                            runCatching { diskFile.writeBytes(data) }
                            data
                        } else null
                    } else null
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        } ?: return@withContext null

        val decoded = runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidthPx && bounds.outWidth > 0) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull() ?: return@withContext null

        thumbCache.put(memKey, decoded)
        decoded
    }

    fun clearAll() {
        thumbCache.evictAll()
        audioReports.clear()
    }

    fun trimHalf() {
        thumbCache.trimToSize(MAX_BITMAP_CACHE_BYTES / 3)
    }

    private fun resolveLocalFile(context: Context, projectDir: File, rawSrc: String): File? {
        val clean = rawSrc.trim()
        if (clean.isEmpty()) return null
        val rel = File(projectDir, clean)
        if (rel.isFile) return rel
        return runCatching { MediaPathResolver.resolveExistingFile(context, clean) }.getOrNull()
    }

    private fun resolveLocalPathOrUri(projectDir: File, rawSrc: String): String {
        val rel = File(projectDir, rawSrc)
        return if (rel.isFile) rel.absolutePath else rawSrc
    }
}
