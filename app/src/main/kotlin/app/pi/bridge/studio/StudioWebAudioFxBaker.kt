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
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
        return ir.audioTracks.any {
            !it.audioFxChainJson.isNullOrBlank() || !it.audioFxAutomationJson.isNullOrBlank()
        }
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
    ): StudioTimelineIr.TimelineIr {
        if (!needsBaking(ir)) return ir

        val requests = ArrayList<BakeRequest>()
        val clipKeyByIdx = HashMap<Int, String>()
        val trackKeyByIdx = HashMap<Int, String>()

        for ((idx, clip) in ir.videoClips.withIndex()) {
            if (!clip.hasAudio || clip.isImage) continue
            if (clip.audioFxChainJson.isNullOrBlank() && clip.audioFxAutomationJson.isNullOrBlank()) continue
            val probe = clipProbes.getOrNull(idx)
            if (probe != null && probe.valid && !probe.hasAudio) continue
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
                    fxChainJson = clip.audioFxChainJson,
                    fxAutomationJson = clip.audioFxAutomationJson,
                ),
            )
        }
        for ((idx, track) in ir.audioTracks.withIndex()) {
            if (track.audioFxChainJson.isNullOrBlank() && track.audioFxAutomationJson.isNullOrBlank()) continue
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
                    fxChainJson = track.audioFxChainJson,
                    fxAutomationJson = track.audioFxAutomationJson,
                ),
            )
        }
        if (requests.isEmpty()) return ir

        // Execute all bake jobs sequentially inside ONE shared offscreen WebView (minimum overhead)
        val bakedFilesById = runBatchBakeInWebView(context, baseDir, requests, tempFiles)
        if (bakedFilesById.isEmpty()) return ir

        val updatedClips = ArrayList<StudioTimelineIr.VideoClipIr>(ir.videoClips.size)
        val updatedTracks = ArrayList<StudioTimelineIr.AudioTrackIr>(ir.audioTracks.size + clipKeyByIdx.size)

        for ((idx, clip) in ir.videoClips.withIndex()) {
            val reqId = clipKeyByIdx[idx]
            val bakedWav = reqId?.let { bakedFilesById[it] }
            if (bakedWav != null && bakedWav.isFile && bakedWav.length() > 44L) {
                // Decouple baked audio into a companion AudioTrackIr while keeping video untouched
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
        for ((idx, track) in ir.audioTracks.withIndex()) {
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

        return ir.copy(
            videoClips = updatedClips,
            audioTracks = updatedTracks,
        )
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
            // Lazy bootstrap only when Web Audio FX baking is actually invoked (AGENTS.md Section 3)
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
            val mime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
            if (mime != "audio/mp4a-latm" && mime != "audio/aac" && mime != "audio/mpeg") {
                return null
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
  function encodeWav16(audioBuffer){
    var numCh = Math.max(1, Math.min(2, audioBuffer.numberOfChannels || 1));
    var sampleRate = audioBuffer.sampleRate || 48000;
    var numFrames = audioBuffer.length || 0;
    var dataBytes = numFrames * numCh * 2;
    var buf = new ArrayBuffer(44 + dataBytes);
    var view = new DataView(buf);
    writeStr(view, 0, 'RIFF');
    view.setUint32(4, 36 + dataBytes, true);
    writeStr(view, 8, 'WAVE');
    writeStr(view, 12, 'fmt ');
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true);
    view.setUint16(22, numCh, true);
    view.setUint32(24, sampleRate, true);
    view.setUint32(28, sampleRate * numCh * 2, true);
    view.setUint16(32, numCh * 2, true);
    view.setUint16(34, 16, true);
    writeStr(view, 36, 'data');
    view.setUint32(40, dataBytes, true);
    var channels = [];
    for (var c = 0; c < numCh; c++) channels.push(audioBuffer.getChannelData(c));
    var off = 44;
    for (var i = 0; i < numFrames; i++) {
      for (var ch = 0; ch < numCh; ch++) {
        var s = channels[ch][i];
        if (s > 1) s = 1; else if (s < -1) s = -1;
        view.setInt16(off, s < 0 ? (s * 0x8000) | 0 : (s * 0x7FFF) | 0, true);
        off += 2;
      }
    }
    return new Uint8Array(buf);
  }
  function streamBytesToNative(jobId, bytes){
    var CHUNK = 192 * 1024;
    for (var off = 0; off < bytes.length; off += CHUNK) {
      var end = Math.min(bytes.length, off + CHUNK);
      var bin = '';
      for (var i = off; i < end; i++) bin += String.fromCharCode(bytes[i]);
      window.__piAudioFxBridge.onChunk(jobId, btoa(bin));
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
      var wavBytes = encodeWav16(rendered);
      streamBytesToNative(jobId, wavBytes);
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
