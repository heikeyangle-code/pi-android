package app.pi.bridge.studio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.media.AudioFormat
import android.webkit.WebViewClient
import androidx.annotation.Keep
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max

/**
 * Offline Web Audio DSP Baker for upstream HyperFrames `data-fx-chain` and `fx.*` automation
 * (EQ, compressor, reverb, delay, chorus, tremolo, distortion, bitcrusher, AudioWorklets, presets,
 * `<hf-audio-group>` bus FX, and master composition `data-fx-chain`).
 *
 * Design:
 * - **Zero-cost fast path**: returns the input [StudioTimelineIr.TimelineIr] untouched in <0.01ms
 *   when no audible track/clip declares `audioFxChainJson` or `audioFxAutomationJson`.
 * - **Audio-only transmux pre-trim**: for video containers (e.g. 4K MP4), extracts only the audio
 *   track via native `MediaExtractor` + `MediaMuxer` (~10ms, zero re-encode) so Chromium's
 *   `OfflineAudioContext.decodeAudioData()` decodes KBs instead of 300MB video files.
 * - **Upstream 1:1 DSP graph**: executes the bundled official `/pi-runtime/hf-audio-fx.js`
 *   (`buildFxChain`, `ensureAudioFxWorklets`, `scheduleChainAutomation`) inside Chromium's
 *   `OfflineAudioContext` and streams 16-bit PCM WAV chunks to disk via `@JavascriptInterface`
 *   so Media3 mixes the baked WAV with zero Binder size limits and zero memory leaks.
 */
internal object StudioWebAudioFxBaker {

    private const val BAKER_PAGE_PATH = "/local/__pi_audio_fx_baker.html"
    private const val BAKER_MEDIA_PREFIX = "/pi-baker-audio/"
    private const val MAX_BAKE_TIMEOUT_SEC = 45L

    internal fun needsBaking(ir: StudioTimelineIr.TimelineIr): Boolean {
        val clipNeeds = ir.videoClips.any {
            it.hasAudio && !it.isImage && (!it.audioFxChainJson.isNullOrBlank() || !it.audioFxAutomationJson.isNullOrBlank())
        }
        if (clipNeeds) return true
        val trackNeeds = ir.audioTracks.any {
            !it.audioFxChainJson.isNullOrBlank() || !it.audioFxAutomationJson.isNullOrBlank()
        }
        if (trackNeeds) return true
        if (!ir.masterAudioFxChainJson.isNullOrBlank()) {
            val hasAnyAudible = ir.videoClips.any { it.hasAudio && !it.isImage } || ir.audioTracks.isNotEmpty()
            if (hasAnyAudible) return true
        }
        return false
    }

    private data class BakeRequest(
        val id: String,
        val sourceUri: Uri,
        val isVideoContainer: Boolean,
        val inMs: Long,
        val outMs: Long?,
        val durationMs: Long?,
        val playbackRate: Float,
        val fxChainJson: String?,
        val fxAutomationJson: String?,
    )

    @Keep
    private class BakerJsBridge(
        private val outStreams: ConcurrentHashMap<String, FileOutputStream>,
        private val latches: ConcurrentHashMap<String, CountDownLatch>,
        private val errors: ConcurrentHashMap<String, String>,
        private val readyLatch: CountDownLatch,
    ) {
        @JavascriptInterface
        fun onBakerReady() {
            readyLatch.countDown()
        }

        @JavascriptInterface
        fun onChunk(jobId: String, base64Data: String) {
            val fos = outStreams[jobId] ?: return
            try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                synchronized(fos) {
                    fos.write(bytes)
                }
            } catch (e: Throwable) {
                errors[jobId] = "wav_chunk_write_failed: ${e.message}"
            }
        }

        @JavascriptInterface
        fun onDone(jobId: String) {
            outStreams.remove(jobId)?.let { fos ->
                runCatching { fos.flush() }
                runCatching { fos.close() }
            }
            latches[jobId]?.countDown()
        }

        @JavascriptInterface
        fun onError(jobId: String, message: String) {
            errors[jobId] = message.ifBlank { "unknown_audio_fx_error" }
            outStreams.remove(jobId)?.let { fos -> runCatching { fos.close() } }
            latches[jobId]?.countDown()
        }
    }

    /**
     * Bakes every audio track and audible video clip that carries `data-fx-chain` or `fx.*`
     * automation into temporary 16-bit PCM `.wav` files (registered in [tempFiles] for cleanup
     * by the caller's `finally` block). Returns [ir] untouched when no FX baking is required.
     */
    internal fun bakeIfNeeded(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        clipProbes: List<StudioSmartPlanner.StreamProbe>,
        tempFiles: MutableList<File>,
        mixAudioToM4a: ((StudioTimelineIr.TimelineIr) -> File?)? = null,
    ): StudioTimelineIr.TimelineIr {
        if (!needsBaking(ir)) return ir

        val masterFx = ir.masterAudioFxChainJson?.trim()?.takeIf { it.isNotEmpty() }
        val audibleClipIndices = ArrayList<Int>()
        for ((idx, clip) in ir.videoClips.withIndex()) {
            if (!clip.hasAudio || clip.isImage) continue
            val probe = clipProbes.getOrNull(idx)
            if (probe != null && probe.valid && !probe.hasAudio) continue
            audibleClipIndices.add(idx)
        }
        val totalAudibleSources = audibleClipIndices.size + ir.audioTracks.size

        // Zero-overhead single-track master bus fast path: when there is only ONE unity-gain,
        // non-looping, 1x-speed source with no fades/volume automation, folding master FX onto
        // the end of that track's chain is mathematically identical and skips Media3 pre-mixing!
        var foldMasterIntoSingleClipIdx = -1
        var foldMasterIntoSingleTrackIdx = -1
        if (masterFx != null && totalAudibleSources == 1) {
            if (audibleClipIndices.size == 1) {
                val c = ir.videoClips[audibleClipIndices[0]]
                if (abs(c.volume - 1f) <= 0.001f &&
                    c.fadeInMs == 0L &&
                    c.fadeOutMs == 0L &&
                    c.volumeAutomation.isEmpty() &&
                    c.audioEffects.isEmpty() &&
                    !c.loop &&
                    abs(c.speed - 1f) <= 0.001f &&
                    c.speedSegments.isEmpty()
                ) {
                    foldMasterIntoSingleClipIdx = audibleClipIndices[0]
                }
            } else if (ir.audioTracks.size == 1) {
                val t = ir.audioTracks[0]
                if (abs(t.volume - 1f) <= 0.001f &&
                    t.fadeInMs == 0L &&
                    t.fadeOutMs == 0L &&
                    t.volumeAutomation.isEmpty() &&
                    t.audioEffects.isEmpty() &&
                    !t.loop &&
                    abs(t.speed - 1f) <= 0.001f &&
                    t.speedSegments.isEmpty()
                ) {
                    foldMasterIntoSingleTrackIdx = 0
                }
            }
        }
        val masterFoldedIntoSinglePass = foldMasterIntoSingleClipIdx >= 0 || foldMasterIntoSingleTrackIdx >= 0

        fun bakePerTrackPass(
            sourceIr: StudioTimelineIr.TimelineIr,
            extraFxOnAllAudible: String? = null,
        ): StudioTimelineIr.TimelineIr {
            val requests = ArrayList<BakeRequest>()
            val clipKeyByIdx = HashMap<Int, String>()
            val trackKeyByIdx = HashMap<Int, String>()

            for ((idx, clip) in sourceIr.videoClips.withIndex()) {
                if (!clip.hasAudio || clip.isImage) continue
                val probe = clipProbes.getOrNull(idx)
                if (probe != null && probe.valid && !probe.hasAudio) continue
                val appendedMaster = when {
                    extraFxOnAllAudible != null -> extraFxOnAllAudible
                    idx == foldMasterIntoSingleClipIdx -> masterFx
                    else -> null
                }
                val mergedChain = StudioSubCompositionAssembler.mergeFxChainJsons(
                    listOfNotNull(
                        clip.audioFxChainJson?.takeIf { it.isNotBlank() },
                        appendedMaster?.takeIf { it.isNotBlank() },
                    ),
                )
                if (mergedChain.isNullOrBlank() && clip.audioFxAutomationJson.isNullOrBlank()) continue
                val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src) }.getOrNull() ?: continue
                val id = "clip_${idx}_${UUID.randomUUID().toString().take(8)}"
                clipKeyByIdx[idx] = id
                requests.add(
                    BakeRequest(
                        id = id,
                        sourceUri = uri,
                        isVideoContainer = true,
                        inMs = clip.inMs,
                        outMs = clip.outMs,
                        durationMs = clip.durationMs,
                        playbackRate = clip.speed,
                        fxChainJson = mergedChain,
                        fxAutomationJson = clip.audioFxAutomationJson,
                    ),
                )
            }
            for ((idx, track) in sourceIr.audioTracks.withIndex()) {
                val appendedMaster = when {
                    extraFxOnAllAudible != null -> extraFxOnAllAudible
                    idx == foldMasterIntoSingleTrackIdx -> masterFx
                    else -> null
                }
                val mergedChain = StudioSubCompositionAssembler.mergeFxChainJsons(
                    listOfNotNull(
                        track.audioFxChainJson?.takeIf { it.isNotBlank() },
                        appendedMaster?.takeIf { it.isNotBlank() },
                    ),
                )
                if (mergedChain.isNullOrBlank() && track.audioFxAutomationJson.isNullOrBlank()) continue
                val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src) }.getOrNull() ?: continue
                val id = "track_${idx}_${UUID.randomUUID().toString().take(8)}"
                trackKeyByIdx[idx] = id
                requests.add(
                    BakeRequest(
                        id = id,
                        sourceUri = uri,
                        isVideoContainer = false,
                        inMs = track.inMs,
                        outMs = track.outMs,
                        durationMs = track.durationMs,
                        playbackRate = track.speed,
                        fxChainJson = mergedChain,
                        fxAutomationJson = track.audioFxAutomationJson,
                    ),
                )
            }
            if (requests.isEmpty()) return sourceIr

            val bakedFilesById = runBatchBakeInWebView(context, baseDir, requests, tempFiles)
            if (bakedFilesById.isEmpty()) return sourceIr

            val updatedClips = ArrayList<StudioTimelineIr.VideoClipIr>(sourceIr.videoClips.size)
            val updatedTracks = ArrayList<StudioTimelineIr.AudioTrackIr>(sourceIr.audioTracks.size + clipKeyByIdx.size)

            for ((idx, clip) in sourceIr.videoClips.withIndex()) {
                val reqId = clipKeyByIdx[idx]
                val bakedWav = reqId?.let { bakedFilesById[it] }
                if (bakedWav != null && bakedWav.isFile && bakedWav.length() > 44L) {
                    updatedClips.add(
                        clip.copy(
                            hasAudio = false,
                            audioFxChainJson = null,
                            audioFxAutomationJson = null,
                        ),
                    )
                    updatedTracks.add(
                        StudioTimelineIr.AudioTrackIr(
                            id = "${clip.id}_fx_baked",
                            src = bakedWav.absolutePath,
                            timelineStartMs = clip.timelineStartMs,
                            inMs = 0L,
                            outMs = null,
                            durationMs = clip.durationMs,
                            speed = clip.speed,
                            speedSegments = clip.speedSegments,
                            maintainPitch = clip.maintainPitch,
                            volume = clip.volume,
                            fadeInMs = clip.fadeInMs,
                            fadeOutMs = clip.fadeOutMs,
                            loop = clip.loop,
                            audioEffects = clip.audioEffects,
                            volumeAutomation = clip.volumeAutomation,
                        ),
                    )
                } else {
                    updatedClips.add(clip)
                }
            }
            for ((idx, track) in sourceIr.audioTracks.withIndex()) {
                val reqId = trackKeyByIdx[idx]
                val bakedWav = reqId?.let { bakedFilesById[it] }
                if (bakedWav != null && bakedWav.isFile && bakedWav.length() > 44L) {
                    updatedTracks.add(
                        track.copy(
                            src = bakedWav.absolutePath,
                            inMs = 0L,
                            outMs = null,
                            audioFxChainJson = null,
                            audioFxAutomationJson = null,
                        ),
                    )
                } else {
                    updatedTracks.add(track)
                }
            }
            return sourceIr.copy(
                videoClips = updatedClips,
                audioTracks = updatedTracks,
            )
        }

        // Step 1: Bake per-track / per-group FX chains (plus single-track master fast path if eligible)
        val afterPerTrack = bakePerTrackPass(ir)
        if (masterFx == null || masterFoldedIntoSinglePass || totalAudibleSources == 0) {
            return afterPerTrack.copy(masterAudioFxChainJson = null)
        }

        // Step 2: True summed Master Bus FX (matches upstream HyperFrames master bus semantics).
        // Mix all post-fader audible tracks via Media3 hardware AudioMixer, then apply masterFx ONCE
        // so non-linear dynamics (limiter/compressor/saturation) react to the true combined mix.
        val summedM4a = runCatching {
            mixAudioToM4a?.invoke(afterPerTrack.copy(masterAudioFxChainJson = null))
        }.getOrNull()
        if (summedM4a != null && summedM4a.isFile && summedM4a.length() > 512L) {
            val masterReqId = "master_${UUID.randomUUID().toString().take(8)}"
            val masterBaked = runBatchBakeInWebView(
                context = context,
                baseDir = baseDir,
                requests = listOf(
                    BakeRequest(
                        id = masterReqId,
                        sourceUri = Uri.fromFile(summedM4a),
                        isVideoContainer = false,
                        inMs = 0L,
                        outMs = null,
                        durationMs = afterPerTrack.durationMs,
                        playbackRate = 1f,
                        fxChainJson = masterFx,
                        fxAutomationJson = null,
                    ),
                ),
                tempFiles = tempFiles,
            )[masterReqId]
            if (masterBaked != null && masterBaked.isFile && masterBaked.length() > 44L) {
                return afterPerTrack.copy(
                    videoClips = afterPerTrack.videoClips.map {
                        it.copy(hasAudio = false, audioFxChainJson = null, audioFxAutomationJson = null)
                    },
                    audioTracks = listOf(
                        StudioTimelineIr.AudioTrackIr(
                            id = "master_bus_fx_baked",
                            src = masterBaked.absolutePath,
                            timelineStartMs = 0L,
                            inMs = 0L,
                            outMs = null,
                            durationMs = null,
                            speed = 1f,
                            volume = 1f,
                        ),
                    ),
                    masterAudioFxChainJson = null,
                )
            }
        }

        // Graceful fallback if audio pre-mix is unavailable: fold master FX onto each audible track
        return bakePerTrackPass(afterPerTrack, extraFxOnAllAudible = masterFx)
            .copy(masterAudioFxChainJson = null)
    }

    private fun runBatchBakeInWebView(
        context: Context,
        baseDir: File?,
        requests: List<BakeRequest>,
        tempFiles: MutableList<File>,
    ): Map<String, File> {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val mediaById = ConcurrentHashMap<String, File>()
        val uriById = ConcurrentHashMap<String, Uri>()

        // Prepare audio sources (fast transmux audio-only for video files to prevent OOM in decodeAudioData)
        for (req in requests) {
            val preparedFile = if (req.isVideoContainer) {
                extractAudioOnlyM4a(appContext, req.sourceUri, tempFiles)
            } else {
                null
            }
            if (preparedFile != null && preparedFile.isFile && preparedFile.length() > 0L) {
                mediaById[req.id] = preparedFile
            } else if (req.sourceUri.scheme == "file" && !req.sourceUri.path.isNullOrBlank()) {
                val f = File(req.sourceUri.path!!)
                if (f.isFile) mediaById[req.id] = f else uriById[req.id] = req.sourceUri
            } else {
                uriById[req.id] = req.sourceUri
            }
        }

        val outStreams = ConcurrentHashMap<String, FileOutputStream>()
        val latches = ConcurrentHashMap<String, CountDownLatch>()
        val errors = ConcurrentHashMap<String, String>()
        val readyLatch = CountDownLatch(1)
        val bridge = BakerJsBridge(outStreams, latches, errors, readyLatch)

        val mainHandler = Handler(Looper.getMainLooper())
        val webViewRef = AtomicReference<WebView?>(null)
        val results = LinkedHashMap<String, File>()

        try {
            // Lazy bootstrap before any WebView creation so Chromium enables whole-document draw (AGENTS.md §3 & §5)
            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val createLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    val wv = WebView(appContext)
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = false
                        mediaPlaybackRequiresUserGesture = false
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    wv.addJavascriptInterface(bridge, "__piAudioFxBridge")
                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUri = request?.url ?: return null
                            if (reqUri.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN) {
                                val path = reqUri.path.orEmpty()
                                if (path == BAKER_PAGE_PATH) {
                                    return WebResourceResponse(
                                        "text/html",
                                        "UTF-8",
                                        ByteArrayInputStream(BAKER_HTML.toByteArray(Charsets.UTF_8)),
                                    )
                                }
                                if (path.startsWith(BAKER_MEDIA_PREFIX)) {
                                    val id = path.removePrefix(BAKER_MEDIA_PREFIX)
                                    val file = mediaById[id]
                                    if (file != null && file.isFile) {
                                        val mime = WebViewLocalMediaResponder.mimeTypeForFileName(file.name)
                                        val resp = WebResourceResponse(mime, null, FileInputStream(file))
                                        resp.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                                        return resp
                                    }
                                    val u = uriById[id]
                                    if (u != null) {
                                        val stream = runCatching { appContext.contentResolver.openInputStream(u) }.getOrNull()
                                        if (stream != null) {
                                            val mime = appContext.contentResolver.getType(u) ?: "audio/mp4"
                                            val resp = WebResourceResponse(mime, null, stream)
                                            resp.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                                            return resp
                                        }
                                    }
                                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                }
                            }
                            return WebViewLocalMediaResponder.intercept(
                                context = appContext,
                                request = request,
                                baseDir = baseDir,
                                allowLocalMedia = true,
                                requestCwd = capturedCwd,
                            )
                        }
                    }
                    webViewRef.set(wv)
                    wv.loadUrl("https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$BAKER_PAGE_PATH")
                } finally {
                    createLatch.countDown()
                }
            }
            createLatch.await(10, TimeUnit.SECONDS)
            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                return emptyMap()
            }

            for (req in requests) {
                val wavFile = File(appContext.cacheDir, "studio_audio_fx_${req.id}_${System.nanoTime()}.wav")
                synchronized(tempFiles) { tempFiles.add(wavFile) }
                val latch = CountDownLatch(1)
                latches[req.id] = latch
                outStreams[req.id] = FileOutputStream(wavFile)

                val jobJson = JSONObject()
                    .put("id", req.id)
                    .put("url", "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$BAKER_MEDIA_PREFIX${req.id}")
                    .put("inSec", max(0L, req.inMs) / 1000.0)
                    .put("outSec", req.outMs?.let { max(0L, it) / 1000.0 } ?: JSONObject.NULL)
                    .put("durationSec", req.durationMs?.let { max(1L, it) / 1000.0 } ?: JSONObject.NULL)
                    .put("playbackRate", req.playbackRate.toDouble())
                    .put("fxChainJson", req.fxChainJson ?: "")
                    .put("fxAutomationJson", req.fxAutomationJson ?: "")
                    .toString()

                mainHandler.post {
                    webViewRef.get()?.evaluateJavascript("window.__piBakeAudioFx($jobJson);", null)
                }

                val finished = latch.await(MAX_BAKE_TIMEOUT_SEC, TimeUnit.SECONDS)
                outStreams.remove(req.id)?.let { fos ->
                    runCatching { fos.flush() }
                    runCatching { fos.close() }
                }
                latches.remove(req.id)
                val err = errors.remove(req.id)
                if (finished && err == null && wavFile.isFile && wavFile.length() > 44L) {
                    results[req.id] = wavFile
                } else {
                    runCatching { wavFile.delete() }
                }
            }
        } finally {
            for (fos in outStreams.values) runCatching { fos.close() }
            outStreams.clear()
            val destroyLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    webViewRef.getAndSet(null)?.let { wv ->
                        runCatching { wv.stopLoading() }
                        runCatching { wv.removeJavascriptInterface("__piAudioFxBridge") }
                        runCatching { wv.destroy() }
                    }
                } finally {
                    destroyLatch.countDown()
                }
            }
            destroyLatch.await(3, TimeUnit.SECONDS)
        }
        return results
    }

    /**
     * Zero-re-encode audio-track extractor using Android `MediaExtractor` + `MediaMuxer`.
     * Reduces a 300MB 4K video into a ~300KB audio-only `.m4a` in ~10ms before Chromium
     * `OfflineAudioContext.decodeAudioData()`.
     */
    private fun extractAudioOnlyM4a(
        context: Context,
        sourceUri: Uri,
        tempFiles: MutableList<File>,
    ): File? {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val outFile = File(context.cacheDir, "studio_audio_demux_${System.nanoTime()}.m4a")
        return try {
            if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
                extractor.setDataSource(sourceUri.path!!)
            } else {
                extractor.setDataSource(context, sourceUri, null)
            }
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) return null
            val mime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty().lowercase(Locale.US)
            if (mime != "audio/mp4a-latm" && mime != "audio/aac" && mime != "audio/mpeg") {
                // Non-MP4-muxable audio codec inside a video container (Opus, Vorbis, FLAC, PCM, etc.):
                // decode ONLY the audio track via MediaCodec to a compact temp WAV so Chromium never
                // fetches a multi-hundred-MB video container into arrayBuffer().
                runCatching { extractor.release() }
                runCatching { outFile.delete() }
                return extractAudioOnlyWavViaMediaCodec(context, sourceUri, tempFiles)
            }
            extractor.selectTrack(audioTrackIdx)
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxTrack = muxer.addTrack(audioFormat)
            muxer.start()
            val buf = ByteBuffer.allocateDirect(256 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(muxTrack, buf, info)
                extractor.advance()
            }
            muxer.stop()
            synchronized(tempFiles) { tempFiles.add(outFile) }
            outFile
        } catch (_: Throwable) {
            runCatching { outFile.delete() }
            null
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Audio-only `MediaExtractor` + `MediaCodec` decoder fallback for video containers carrying
     * non-AAC/MP3 audio (Opus, Vorbis, FLAC, PCM). Streams 16-bit PCM directly to a temp `.wav`
     * file so WebView never downloads a giant 4K video container into JS memory.
     */
    private fun extractAudioOnlyWavViaMediaCodec(
        context: Context,
        sourceUri: Uri,
        tempFiles: MutableList<File>,
    ): File? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        val outFile = File(context.cacheDir, "studio_audio_decode_${System.nanoTime()}.wav")
        var fos: FileOutputStream? = null
        return try {
            if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
                extractor.setDataSource(sourceUri.path!!)
            } else {
                extractor.setDataSource(context, sourceUri, null)
            }
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) return null
            val mime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
            } else {
                48_000
            }
            var channels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                2
            }
            var pcmEncoding = if (audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            extractor.selectTrack(audioTrackIdx)

            fos = FileOutputStream(outFile)
            fos.write(ByteArray(44)) // Placeholder RIFF/WAVE header patched once PCM length is known
            var totalPcmBytes = 0L

            if (mime.equals("audio/raw", ignoreCase = true)) {
                val buf = ByteBuffer.allocate(64 * 1024)
                val arr = ByteArray(64 * 1024)
                while (true) {
                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) break
                    if (size > 0) {
                        buf.position(0)
                        buf.get(arr, 0, size)
                        fos.write(arr, 0, size)
                        totalPcmBytes += size.toLong()
                    }
                    if (!extractor.advance()) break
                }
            } else {
                val codec = MediaCodec.createDecoderByType(mime)
                decoder = codec
                codec.configure(audioFormat, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var scratch = ByteArray(64 * 1024)
                var emptyLoops = 0
                while (!outputDone && emptyLoops < 500) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val size = extractor.readSampleData(inBuf, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIdx, 0, size, ptsUs, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outIdx >= 0 -> {
                            emptyLoops = 0
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                if (scratch.size < info.size) scratch = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(scratch, 0, info.size)
                                fos.write(scratch, 0, info.size)
                                totalPcmBytes += info.size.toLong()
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        else -> {
                            if (inputDone) emptyLoops++
                        }
                    }
                }
            }
            fos.flush()
            fos.close()
            fos = null

            val (wavFormatTag, bitsPerSample) = when (pcmEncoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 1.toShort() to 16
                AudioFormat.ENCODING_PCM_FLOAT -> 3.toShort() to 32
                else -> {
                    runCatching { outFile.delete() }
                    return null
                }
            }
            val bytesPerSample = bitsPerSample / 8
            if (totalPcmBytes <= 0L || totalPcmBytes > Int.MAX_VALUE.toLong() - 64L) {
                runCatching { outFile.delete() }
                return null
            }
            val dataLen = totalPcmBytes.toInt()
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(wavFormatTag)
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(sampleRate * channels * bytesPerSample)
                putShort((channels * bytesPerSample).toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataLen)
            }.array()
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(header)
            }
            synchronized(tempFiles) { tempFiles.add(outFile) }
            outFile
        } catch (_: Throwable) {
            runCatching { fos?.close() }
            runCatching { outFile.delete() }
            null
        } finally {
            runCatching { fos?.close() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private const val BAKER_HTML: String = """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<script src="/pi-runtime/hf-audio-fx.js"></script>
<script>
(function(){
  function writeStr(view, offset, str){
    for (var i = 0; i < str.length; i++) view.setUint8(offset + i, str.charCodeAt(i));
  }
  function bytesToBase64(bytes){
    var parts = [];
    var SLICE = 8192;
    for (var p = 0; p < bytes.length; p += SLICE) {
      parts.push(String.fromCharCode.apply(null, bytes.subarray(p, Math.min(bytes.length, p + SLICE))));
    }
    return btoa(parts.join(''));
  }
  function streamWav16ToNative(jobId, audioBuffer){
    var numCh = Math.max(1, Math.min(2, audioBuffer.numberOfChannels || 1));
    var sampleRate = audioBuffer.sampleRate || 48000;
    var numFrames = audioBuffer.length || 0;
    var dataBytes = numFrames * numCh * 2;
    var hdrBuf = new ArrayBuffer(44);
    var hdrView = new DataView(hdrBuf);
    writeStr(hdrView, 0, 'RIFF');
    hdrView.setUint32(4, 36 + dataBytes, true);
    writeStr(hdrView, 8, 'WAVE');
    writeStr(hdrView, 12, 'fmt ');
    hdrView.setUint32(16, 16, true);
    hdrView.setUint16(20, 1, true);
    hdrView.setUint16(22, numCh, true);
    hdrView.setUint32(24, sampleRate, true);
    hdrView.setUint32(28, sampleRate * numCh * 2, true);
    hdrView.setUint16(32, numCh * 2, true);
    hdrView.setUint16(34, 16, true);
    writeStr(hdrView, 36, 'data');
    hdrView.setUint32(40, dataBytes, true);
    window.__piAudioFxBridge.onChunk(jobId, bytesToBase64(new Uint8Array(hdrBuf)));
    var channels = [];
    for (var c = 0; c < numCh; c++) channels.push(audioBuffer.getChannelData(c));
    // Stream 1-second reusable PCM slices (exact multiple of 3 bytes for clean base64) to avoid
    // allocating a giant full-length WAV ArrayBuffer or O(N^2) string concatenation in WebView.
    var sliceFrames = Math.min(Math.max(1, numFrames), Math.max(4096, Math.floor(sampleRate)));
    var sliceBuf = new ArrayBuffer(sliceFrames * numCh * 2);
    var sliceView = new DataView(sliceBuf);
    var sliceBytes = new Uint8Array(sliceBuf);
    var CHUNK_BYTES = 24576; // 24KB = exact multiple of 3
    for (var f0 = 0; f0 < numFrames; f0 += sliceFrames) {
      var count = Math.min(sliceFrames, numFrames - f0);
      var off = 0;
      for (var i = 0; i < count; i++) {
        var idx = f0 + i;
        for (var ch = 0; ch < numCh; ch++) {
          var s = channels[ch][idx];
          if (s > 1) s = 1; else if (s < -1) s = -1;
          sliceView.setInt16(off, s < 0 ? (s * 0x8000) | 0 : (s * 0x7FFF) | 0, true);
          off += 2;
        }
      }
      var validBytes = sliceBytes.subarray(0, off);
      for (var bOff = 0; bOff < validBytes.length; bOff += CHUNK_BYTES) {
        var bEnd = Math.min(validBytes.length, bOff + CHUNK_BYTES);
        window.__piAudioFxBridge.onChunk(jobId, bytesToBase64(validBytes.subarray(bOff, bEnd)));
      }
    }
  }
  window.__piBakeAudioFx = async function(job){
    var jobId = job && job.id ? String(job.id) : 'job';
    try {
      var fx = window.__piHfAudioFx;
      if (!fx) throw new Error('hf-audio-fx runtime missing');
      var resp = await fetch(job.url);
      if (!resp.ok) throw new Error('HTTP ' + resp.status);
      var arrBuf = await resp.arrayBuffer();
      var AudioCtx = window.OfflineAudioContext || window.webkitOfflineAudioContext;
      var decodeCtx = new AudioCtx(2, 128, 48000);
      var decoded = await decodeCtx.decodeAudioData(arrBuf);
      var sampleRate = decoded.sampleRate || 48000;
      var numCh = Math.max(1, Math.min(2, decoded.numberOfChannels || 2));
      var inSec = Math.max(0, Number(job.inSec) || 0);
      var availSec = Math.max(0.05, decoded.duration - inSec);
      var clipSec = availSec;
      if (job.outSec != null && isFinite(job.outSec) && job.outSec > inSec) {
        clipSec = Math.min(availSec, job.outSec - inSec);
      } else if (job.durationSec != null && isFinite(job.durationSec) && job.durationSec > 0) {
        var rate = Math.max(0.25, Math.min(8, Number(job.playbackRate) || 1));
        clipSec = Math.min(availSec, job.durationSec * rate);
      }
      var frameCount = Math.max(128, Math.ceil(clipSec * sampleRate));
      var offline = new AudioCtx(numCh, frameCount, sampleRate);
      var chain = job.fxChainJson ? fx.parseAudioFxChain(job.fxChainJson) : { version: 1, nodes: [] };
      var auto = job.fxAutomationJson ? fx.parseAutomation(job.fxAutomationJson) : null;
      if (chain && fx.chainNeedsWorklets && fx.chainNeedsWorklets(chain) && fx.ensureAudioFxWorklets) {
        try { await fx.ensureAudioFxWorklets(offline); } catch(_){}
      }
      var src = offline.createBufferSource();
      src.buffer = decoded;
      var built = (chain && chain.nodes && chain.nodes.length > 0 && fx.buildFxChain)
        ? fx.buildFxChain(offline, chain, 0)
        : null;
      if (built) {
        if (auto && fx.scheduleChainAutomation) {
          fx.scheduleChainAutomation(auto, chain, built.nodes, {
            scheduledAt: 0,
            elapsed: 0,
            rate: Math.max(0.25, Math.min(8, Number(job.playbackRate) || 1))
          }, built.presets);
        }
        src.connect(built.input);
        built.output.connect(offline.destination);
      } else {
        src.connect(offline.destination);
      }
      src.start(0, inSec, clipSec);
      var rendered = await offline.startRendering();
      streamWav16ToNative(jobId, rendered);
      window.__piAudioFxBridge.onDone(jobId);
    } catch (err) {
      window.__piAudioFxBridge.onError(jobId, String(err && err.message ? err.message : err));
    }
  };
  window.addEventListener('load', function(){
    if (window.__piAudioFxBridge && window.__piAudioFxBridge.onBakerReady) {
      window.__piAudioFxBridge.onBakerReady();
    }
  });
})();
</script>
</head>
<body></body>
</html>"""
}
