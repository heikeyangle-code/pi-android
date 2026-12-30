package app.pi.bridge.studio.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-job serial Media3 hardware short-GOP preview proxy transcoder (aligned with upstream
 * `proxyTranscoder.ts` + `hyperframes.json#media.autoProxy`).
 *
 * Guarantees:
 *  - Strictly serial (1 hardware encoder at a time — never spawns unbounded parallel Media3 jobs).
 *  - Only transcodes heavy media (> 1080p, HEVC/10-bit, or bitrate > 12 Mbps) into 540p H.264
 *    with short GOP (0.5s keyframe interval) for zero-lag scrubbing/reverse-scrub.
 *  - Stores proxies in Android `appCtx.cacheDir/hyperframes/projects/<historyId>/transcode-cache/`
 *    (safely reclaimable, never pollutes the project directory).
 *  - Final hardware exports ALWAYS bypass this map and encode the original source media.
 *  - [cancelAll] immediately cancels any active [Transformer] on its owning looper thread.
 */
@OptIn(UnstableApi::class)
class StudioPreviewProxyTranscoder(
    private val appContext: Context,
    private val cacheRootDir: File,
    private val onProxyReady: (originalKey: String, proxyFile: File) -> Unit = { _, _ -> },
) {
    private val transcodeDir = File(cacheRootDir, "transcode-cache").apply { mkdirs() }
    private val proxyBySourceKey = ConcurrentHashMap<String, File>()
    private val enqueuedKeys = ConcurrentHashMap.newKeySet<String>()
    private val activeTransformer = AtomicReference<Transformer?>(null)
    private val cancelled = AtomicBoolean(false)

    private val txThread = HandlerThread("StudioProxyTx").apply { start() }
    private val txHandler = Handler(txThread.looper)

    private data class ProxyTask(val sourceKey: String, val sourceFile: File)

    private val queue = Channel<ProxyTask>(capacity = Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            for (task in queue) {
                if (cancelled.get()) break
                runSerialTranscode(task)
            }
        }
    }

    /** Returns the ready preview proxy file for [originalFile], or `null` to fall back to the original. */
    fun proxyForOriginal(originalFile: File): File? {
        val key = canonicalKey(originalFile)
        val cached = proxyBySourceKey[key]
        if (cached != null && cached.isFile && cached.length() > 0L) return cached
        return null
    }

    /** Enqueues [originalFile] for background short-GOP proxy transcoding if it exceeds preview thresholds. */
    fun enqueueIfNeeded(originalFile: File) {
        if (cancelled.get() || !originalFile.isFile) return
        val key = canonicalKey(originalFile)
        if (!enqueuedKeys.add(key)) return
        queue.trySend(ProxyTask(key, originalFile))
    }

    /** Cancels any active Media3 [Transformer] and tears down the serial worker thread immediately. */
    fun cancelAll() {
        if (!cancelled.compareAndSet(false, true)) return
        queue.close()
        val active = activeTransformer.getAndSet(null)
        if (active != null) {
            txHandler.post { runCatching { active.cancel() } }
        }
        scope.cancel()
        txHandler.post { runCatching { txThread.quitSafely() } }
    }

    private fun runSerialTranscode(task: ProxyTask) {
        if (cancelled.get() || !task.sourceFile.isFile) return
        val sig = "${task.sourceKey}:${task.sourceFile.length()}:${task.sourceFile.lastModified()}"
        val hash = StudioAtomicFileStore.sha256Text(sig).take(24)
        val finalProxy = File(transcodeDir, "$hash.mp4")
        if (finalProxy.isFile && finalProxy.length() > 1024L) {
            proxyBySourceKey[task.sourceKey] = finalProxy
            onProxyReady(task.sourceKey, finalProxy)
            return
        }

        if (!needsProxy(task.sourceFile)) return

        val tmpOut = File(transcodeDir, ".$hash.part.mp4")
        if (tmpOut.exists()) tmpOut.delete()
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)

        txHandler.post {
            if (cancelled.get()) {
                latch.countDown()
                return@post
            }
            try {
                val encFactory = DefaultEncoderFactory.Builder(appContext)
                    .setEnableFallback(true)
                    .setEnableFormatFallback(true)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(2_500_000)
                            .setiFrameIntervalSeconds(0.5f)
                            .build(),
                    )
                    .build()

                val transformer = Transformer.Builder(appContext)
                    .setLooper(txThread.looper)
                    .setUsePlatformDiagnostics(false)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setEncoderFactory(encFactory)
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                activeTransformer.set(null)
                                ok.set(true)
                                latch.countDown()
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                activeTransformer.set(null)
                                ok.set(false)
                                latch.countDown()
                            }
                        },
                    )
                    .build()

                val videoEffects: List<Effect> = listOf(Presentation.createForShortSide(540))
                val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(task.sourceFile)))
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()

                activeTransformer.set(transformer)
                transformer.start(edited, tmpOut.absolutePath)
            } catch (_: Throwable) {
                activeTransformer.set(null)
                ok.set(false)
                latch.countDown()
            }
        }

        // Wait cleanly for this single serial job (max 3 minutes per clip)
        runCatching { latch.await(180L, TimeUnit.SECONDS) }
        if (!cancelled.get() && ok.get() && tmpOut.isFile && tmpOut.length() > 1024L) {
            if (!tmpOut.renameTo(finalProxy)) {
                tmpOut.copyTo(finalProxy, overwrite = true)
                tmpOut.delete()
            }
            proxyBySourceKey[task.sourceKey] = finalProxy
            pruneProxyCacheLru()
            onProxyReady(task.sourceKey, finalProxy)
        } else {
            runCatching { tmpOut.delete() }
        }
    }

    private fun needsProxy(file: File): Boolean {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val mime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty().lowercase()
            val maxDim = maxOf(w, h)
            maxDim > 1080 || bitrate > 12_000_000L || mime.contains("hevc") || mime.contains("h265")
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun pruneProxyCacheLru(maxBytes: Long = 256L * 1024L * 1024L) {
        val files = transcodeDir.listFiles { f -> f.isFile && f.extension == "mp4" && !f.name.startsWith(".") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= (maxBytes * 0.75).toLong()) break
            val sz = f.length()
            if (f.delete()) total -= sz
        }
    }

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
}
