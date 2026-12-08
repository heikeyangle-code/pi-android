package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.DisplayMetrics
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import app.pi.PiActivityTracker
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.SpeedParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation as Media3Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Android-native HyperFrames producer (`PiFrameProducer`).
 *
 * Three hardware-backed render paths:
 *  1. `PASSTHROUGH`   — Media3 Transformer zero-reencode transmux for pure video cuts/concats.
 *  2. `HYBRID_MEDIA3` — Media3 hardware video/audio pipeline (with fade-in + fade-out) +
 *                       transparent GPU WebView overlay.
 *  3. `HTML_ONLY`     — True GPU zero-copy pipeline:
 *                       `WebView -> VirtualDisplay -> SurfaceTexture (OES) -> EglSurfaceBlitter -> MediaCodec InputSurface`
 *                       (zero ImageReader/Bitmap readbacks, `eglPresentationTimeANDROID` exact CFR,
 *                       async `<video>` frame-accurate seek + `window.__hf` + per-scene local clocks
 *                       + static-frame GPU texture reuse), with automatic software fallback if an OEM
 *                       ROM disallows VirtualDisplay.
 */
@OptIn(UnstableApi::class)
object PiFrameProducer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pi-frame-producer").apply { isDaemon = true }
    }

    /** Shared async JS evaluation wrapper reused by [HeadlessBrowserEngine]. */
    internal fun buildAsyncEvalWrapper(
        bridgeName: String,
        secret: String,
        token: String,
        script: String,
    ): String {
        val secretJson = quoteJsonString(secret)
        val tokenJson = quoteJsonString(token)
        val scriptJson = quoteJsonString(script)
        return """
            (async () => {
              const __send = (payload) => {
                if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') {
                  window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload }));
                }
              };
              const __serialize = (v) => {
                if (v === undefined) return 'null';
                try {
                  const s = JSON.stringify(v);
                  return s === undefined ? 'null' : s;
                } catch (_) {
                  return JSON.stringify(String(v));
                }
              };
              const __src = $scriptJson;
              const __AF = Object.getPrototypeOf(async function () {}).constructor;
              let __fn = null;
              let __useBlockEval = false;
              try {
                __fn = new __AF('return (\n' + __src + '\n);');
              } catch (__syntaxErr) {
                const __trimmedExpr = __src.replace(/;\s*$/, '');
                if (__trimmedExpr !== __src && __trimmedExpr.trim().length > 0) {
                  try { __fn = new __AF('return (\n' + __trimmedExpr + '\n);'); } catch (_) {}
                }
                if (!__fn) {
                  try {
                    __fn = new __AF(__src);
                    if (!/\b(return|await)\b/.test(__src)) __useBlockEval = true;
                  } catch (__syntaxErr2) {
                    __send(JSON.stringify({ error: 'SyntaxError: ' + String(__syntaxErr2 && __syntaxErr2.message ? __syntaxErr2.message : __syntaxErr2) }));
                    return;
                  }
                }
              }
              try {
                let __v;
                if (__useBlockEval) {
                  try { __v = await (0, eval)('{\n' + __src + '\n}'); }
                  catch (__evalErr) { __v = (__evalErr instanceof SyntaxError) ? await __fn() : (() => { throw __evalErr; })(); }
                } else {
                  __v = await __fn();
                }
                __send(__serialize(__v));
              } catch (__runErr) {
                __send(JSON.stringify({ error: String(__runErr && __runErr.message ? __runErr.message : __runErr) }));
              }
            })();
        """.trimIndent()
    }

    fun trimMemory(@Suppress("UNUSED_PARAMETER") aggressive: Boolean) {
        // Offscreen WebViews and EGL blitters are scoped per job and released in finally blocks.
    }

    // -------------------------------------------------------------- Actions ----

    fun check(context: Context, spec: JSONObject): JSONObject {
        val (html, baseDir, entryPath) = loadInputHtml(context, spec)
        val plan = HyperFramesCompiler.compileHtml(
            html = html,
            baseDir = baseDir,
            overrideWidth = spec.optInt("width", 0).takeIf { it > 0 },
            overrideHeight = spec.optInt("height", 0).takeIf { it > 0 },
            overrideFps = spec.optInt("fps", 0).takeIf { it > 0 },
            overrideDurationMs = spec.optLong("durationMs", 0L).takeIf { it > 0L },
            overrideVariables = parseStringMap(spec.optJSONObject("variables")),
        )
        return plan.toSummaryJson().apply {
            if (entryPath != null) put("entry", entryPath)
            put("ok", plan.issues.none { it.severity == "error" })
        }
    }

    fun startRender(context: Context, mode: String, spec: JSONObject): JSONObject {
        val cleanMode = mode.trim().lowercase().ifEmpty { "video" }
        val (html, baseDir, _) = loadInputHtml(context, spec)
        val plan = HyperFramesCompiler.compileHtml(
            html = html,
            baseDir = baseDir,
            overrideWidth = spec.optInt("width", 0).takeIf { it > 0 },
            overrideHeight = spec.optInt("height", 0).takeIf { it > 0 },
            overrideFps = spec.optInt("fps", 0).takeIf { it > 0 },
            overrideDurationMs = spec.optLong("durationMs", 0L).takeIf { it > 0L },
            overrideVariables = parseStringMap(spec.optJSONObject("variables")),
        )
        val errors = plan.issues.filter { it.severity == "error" }
        if (errors.isNotEmpty()) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "HyperFrames 检查未通过（${errors.size} 个错误）：${errors.first().message}",
                    hint = errors.first().fix,
                ),
            )
        }

        val format = spec.optString("format", if (cleanMode == "still") "png" else "mp4").trim().lowercase()
        val useJpeg = format == "jpg" || format == "jpeg"
        val ext = if (cleanMode == "still") (if (useJpeg) "jpg" else "png") else "mp4"
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "render_${System.currentTimeMillis()}.$ext",
        )
        val bitrate = spec.optInt("bitrate", 10_000_000).coerceIn(500_000, 80_000_000)
        val videoMime = when (spec.optString("codec").trim().lowercase()) {
            "hevc", "h265" -> MimeTypes.VIDEO_H265
            else -> MimeTypes.VIDEO_H264
        }
        val timeMs = spec.optLong("timeMs", 0L).coerceAtLeast(0L)
        val verifyFrames = spec.optInt("verifyFrames", if (cleanMode == "preview") 4 else 0).coerceIn(0, 8)
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

        val job = MediaJobManager.create("render_$cleanMode")
        job.updateProgress(0, "compiled_${plan.renderPath.wire}")

        workerPool.execute {
            if (job.isCancelled) return@execute
            try {
                val result = when (cleanMode) {
                    "still" -> renderStill(context, baseDir, plan, timeMs, useJpeg, outFile, job)
                    "preview", "video" -> {
                        val effectivePlan = if (cleanMode == "preview") {
                            plan.copy(
                                width = alignEven(minOf(plan.width, 720)),
                                height = alignEven((plan.height * minOf(plan.width, 720)) / plan.width.coerceAtLeast(1)),
                                fps = minOf(plan.fps, 24),
                            )
                        } else {
                            plan
                        }
                        when (effectivePlan.renderPath) {
                            HyperFramesCompiler.RenderPath.PASSTHROUGH ->
                                renderWithMedia3(context, baseDir, effectivePlan, htmlOverlay = null, bitrate = bitrate, videoMime = videoMime, passthrough = true, outFile = outFile, job = job)
                            HyperFramesCompiler.RenderPath.HYBRID_MEDIA3 ->
                                renderHybridMedia3(context, baseDir, effectivePlan, bitrate, videoMime, outFile, job)
                            HyperFramesCompiler.RenderPath.HTML_ONLY ->
                                renderHtmlVideoZeroCopy(context, baseDir, effectivePlan, bitrate, videoMime, outFile, job)
                        }
                    }
                    else -> throw IllegalArgumentException("未知渲染模式：$cleanMode（支持 check / still / preview / video）")
                }

                if (!job.isCancelled) {
                    if (cleanMode != "still" && verifyFrames > 0 && outFile.isFile) {
                        runCatching {
                            val dur = result.optLong("durationMs", plan.durationMs).coerceAtLeast(1L)
                            val times = (0 until verifyFrames).map { i ->
                                if (verifyFrames == 1) dur / 2 else (dur * i) / (verifyFrames - 1).coerceAtLeast(1)
                            }
                            val extracted = MediaLibraryEngine.extractFrames(
                                context = context,
                                source = outFile.absolutePath,
                                timestampsMs = times,
                                intervalMs = 0L,
                                exact = false,
                                maxWidth = 720,
                                outputDir = null,
                                format = "jpg",
                            )
                            result.put("verifyFrames", extracted.optJSONArray("frames") ?: JSONArray())
                        }
                    }
                    if (saveToGallery && outFile.isFile) {
                        runCatching {
                            result.put(
                                "gallery",
                                MediaLibraryEngine.saveToGallery(context, outFile.absolutePath, outFile.name, album),
                            )
                        }.onFailure { result.put("galleryError", it.message ?: "save failed") }
                    }
                    job.complete(result)
                }
            } catch (error: Exception) {
                job.fail("渲染失败：${error.message}")
            }
        }
        return job.toJson()
    }

    // ------------------------------------------------- Path 1 & 2: Media3 ----

    private fun renderHybridMedia3(
        context: Context,
        baseDir: File?,
        plan: HyperFramesCompiler.CompiledPlan,
        bitrate: Int,
        videoMime: String,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val overlayHtml = plan.assembledHtml.replace(
            "</head>",
            "<style>html,body{background:transparent!important;}video{visibility:hidden!important;}</style></head>",
            ignoreCase = true,
        )
        val host = createWebHost(
            context = context,
            html = overlayHtml,
            baseDir = baseDir,
            width = plan.authoredWidth,
            height = plan.authoredHeight,
            transparent = true,
            sceneSlots = plan.sceneSlots,
            externalSurface = null,
        )
        try {
            val frameCache = AtomicReference<Bitmap?>(null)
            var lastRenderedBucket = -1L
            val overlay = object : BitmapOverlay() {
                override fun getBitmap(presentationTimeUs: Long): Bitmap {
                    val bucket = (presentationTimeUs * plan.fps) / 1_000_000L
                    val existing = frameCache.get()
                    if (existing != null && bucket == lastRenderedBucket) return existing
                    val tMs = presentationTimeUs / 1000L
                    val unchanged = seekHyperFrames(host.webView, tMs)
                    if (unchanged && existing != null) {
                        lastRenderedBucket = bucket
                        return existing
                    }
                    waitVisualCommit(host.webView)
                    val rawBmp = captureHostBitmap(host, plan.authoredWidth, plan.authoredHeight)
                    val fresh = scaleBitmapIfNeeded(rawBmp, plan.width, plan.height)
                    frameCache.getAndSet(fresh)?.recycle()
                    lastRenderedBucket = bucket
                    return fresh
                }

                override fun release() {
                    super.release()
                    frameCache.getAndSet(null)?.recycle()
                }
            }
            return renderWithMedia3(
                context = context,
                baseDir = baseDir,
                plan = plan,
                htmlOverlay = OverlayEffect(listOf(overlay)),
                bitrate = bitrate,
                videoMime = videoMime,
                passthrough = false,
                outFile = outFile,
                job = job,
            )
        } finally {
            destroyWebHost(host)
        }
    }

    private fun renderWithMedia3(
        context: Context,
        baseDir: File?,
        plan: HyperFramesCompiler.CompiledPlan,
        htmlOverlay: Effect?,
        bitrate: Int,
        videoMime: String,
        passthrough: Boolean,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        if (outFile.exists()) outFile.delete()
        val sequences = ArrayList<EditedMediaItemSequence>()

        val videoSeqBuilder = EditedMediaItemSequence.Builder(emptyList())
        var cursorMs = 0L
        for (clip in plan.videoClips) {
            if (clip.startMs > cursorMs) {
                videoSeqBuilder.addGap((clip.startMs - cursorMs) * 1000L)
                cursorMs = clip.startMs
            }
            val uri = resolveMediaUri(context, baseDir, clip.src)
            val itemBuilder = MediaItem.Builder().setUri(uri)
            val trimEnd = clip.trimEndMs ?: clip.durationMs?.let { clip.trimStartMs + it }
            if (clip.trimStartMs > 0L || trimEnd != null) {
                itemBuilder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().apply {
                        if (clip.trimStartMs > 0L) setStartPositionMs(clip.trimStartMs)
                        if (trimEnd != null) setEndPositionMs(trimEnd)
                    }.build(),
                )
            }
            val audioProcessors = ArrayList<AudioProcessor>()
            if (clip.hasAudio && clip.volume != 1f) audioProcessors.add(gainProcessor(clip.volume))
            if (clip.hasAudio && (clip.fadeInMs > 0L || clip.fadeOutMs > 0L)) {
                audioProcessors.add(FadeAudioProcessor(clip.fadeInMs, clip.fadeOutMs, clip.durationMs ?: plan.durationMs))
            }
            val editedBuilder = EditedMediaItem.Builder(itemBuilder.build())
                .setRemoveAudio(!clip.hasAudio)
                .setEffects(Effects(audioProcessors, emptyList()))
            if (clip.playbackRate != 1f) {
                val rate = clip.playbackRate
                editedBuilder.setSpeed(
                    SpeedParameters(
                        object : SpeedProvider {
                            override fun getSpeed(timeUs: Long): Float = rate
                            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
                        },
                        true,
                    ),
                )
            }
            videoSeqBuilder.addItem(editedBuilder.build())
            cursorMs += clip.durationMs ?: 0L
        }
        sequences.add(videoSeqBuilder.build())

        for (clip in plan.audioClips) {
            val uri = resolveMediaUri(context, baseDir, clip.src)
            val itemBuilder = MediaItem.Builder().setUri(uri)
            val trimEnd = clip.trimEndMs ?: clip.durationMs?.let { clip.trimStartMs + it }
            if (clip.trimStartMs > 0L || trimEnd != null) {
                itemBuilder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().apply {
                        if (clip.trimStartMs > 0L) setStartPositionMs(clip.trimStartMs)
                        if (trimEnd != null) setEndPositionMs(trimEnd)
                    }.build(),
                )
            }
            val audioProcessors = ArrayList<AudioProcessor>()
            if (clip.volume != 1f) audioProcessors.add(gainProcessor(clip.volume))
            if (clip.fadeInMs > 0L || clip.fadeOutMs > 0L) {
                audioProcessors.add(FadeAudioProcessor(clip.fadeInMs, clip.fadeOutMs, clip.durationMs ?: plan.durationMs))
            }
            val edited = EditedMediaItem.Builder(itemBuilder.build())
                .setRemoveVideo(true)
                .setEffects(Effects(audioProcessors, emptyList()))
                .build()
            val seqBuilder = EditedMediaItemSequence.Builder(emptyList())
            if (clip.startMs > 0L) seqBuilder.addGap(clip.startMs * 1000L)
            seqBuilder.addItem(edited)
            if (clip.loop) seqBuilder.setIsLooping(true)
            sequences.add(seqBuilder.build())
        }

        val compBuilder = Composition.Builder(sequences)
        if (passthrough) {
            compBuilder.setTransmuxVideo(true)
            compBuilder.setTransmuxAudio(true)
        } else {
            val effects = ArrayList<Effect>()
            effects.add(
                Media3Presentation.createForWidthAndHeight(
                    plan.width,
                    plan.height,
                    Media3Presentation.LAYOUT_SCALE_TO_FIT,
                ),
            )
            if (htmlOverlay != null) effects.add(htmlOverlay)
            compBuilder.setEffects(Effects(emptyList(), effects))
        }
        val composition = compBuilder.build()

        val doneLatch = CountDownLatch(1)
        val exportResultRef = AtomicReference<ExportResult?>()
        val exportErrorRef = AtomicReference<String?>()

        mainHandler.post {
            if (job.isCancelled) {
                doneLatch.countDown()
                return@post
            }
            val tBuilder = Transformer.Builder(context.applicationContext)
            if (!passthrough) {
                tBuilder.setVideoMimeType(videoMime)
                tBuilder.setAudioMimeType(MimeTypes.AUDIO_AAC)
                val encFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    .build()
                tBuilder.setEncoderFactory(encFactory)
            }
            var pollRunnable: Runnable? = null
            val transformer = tBuilder.addListener(
                object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let { mainHandler.removeCallbacks(it) }
                        exportResultRef.set(exportResult)
                        doneLatch.countDown()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        pollRunnable?.let { mainHandler.removeCallbacks(it) }
                        exportErrorRef.set("${exportException.errorCodeName}: ${exportException.message}")
                        doneLatch.countDown()
                    }
                },
            ).build()

            job.setCancelHook {
                mainHandler.post {
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    runCatching { transformer.cancel() }
                    doneLatch.countDown()
                }
            }
            try {
                job.updateProgress(5, if (passthrough) "passthrough" else "encoding")
                transformer.start(composition, outFile.absolutePath)
                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        if (job.isCancelled || doneLatch.count == 0L) return
                        val state = runCatching { transformer.getProgress(holder) }
                            .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            job.updateProgress(holder.progress, if (passthrough) "passthrough" else "encoding")
                        }
                        mainHandler.postDelayed(this, 200L)
                    }
                }
                pollRunnable = poll
                mainHandler.postDelayed(poll, 200L)
            } catch (e: Exception) {
                exportErrorRef.set("Media3 启动失败：${e.message}")
                doneLatch.countDown()
            }
        }

        doneLatch.await(15, TimeUnit.MINUTES)
        exportErrorRef.get()?.let { throw IllegalStateException(it) }
        val res = exportResultRef.get()
        return JSONObject().apply {
            put("renderPath", if (passthrough) "passthrough" else "hybrid_media3")
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("bytes", outFile.length())
            put("durationMs", res?.durationMs ?: plan.durationMs)
            put("width", res?.width ?: plan.width)
            put("height", res?.height ?: plan.height)
            res?.videoFrameCount?.let { put("videoFrameCount", it) }
            res?.videoEncoderName?.let { put("videoEncoder", it) }
        }
    }

    // ----------------------------------------- Path 3: Zero-Copy GPU Video ----

    private fun renderStill(
        context: Context,
        baseDir: File?,
        plan: HyperFramesCompiler.CompiledPlan,
        timeMs: Long,
        useJpeg: Boolean,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        job.updateProgress(20, "loading_html")
        val host = createWebHost(
            context = context,
            html = plan.assembledHtml,
            baseDir = baseDir,
            width = plan.authoredWidth,
            height = plan.authoredHeight,
            transparent = false,
            sceneSlots = plan.sceneSlots,
            externalSurface = null,
        )
        try {
            seekHyperFrames(host.webView, timeMs)
            waitVisualCommit(host.webView)
            val rawBmp = captureHostBitmap(host, plan.authoredWidth, plan.authoredHeight)
            val bmp = scaleBitmapIfNeeded(rawBmp, plan.width, plan.height)
            try {
                FileOutputStream(outFile).use { stream ->
                    bmp.compress(
                        if (useJpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG,
                        if (useJpeg) 92 else 100,
                        stream,
                    )
                }
            } finally {
                bmp.recycle()
            }
            return JSONObject().apply {
                put("mode", "still")
                put("hardware", host.isHardware)
                put("timeMs", timeMs)
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                put("width", plan.width)
                put("height", plan.height)
                put("bytes", outFile.length())
            }
        } finally {
            destroyWebHost(host)
        }
    }

    /**
     * Zero-copy GPU HTML video renderer:
     *   `WebView -> VirtualDisplay -> SurfaceTexture (GL_TEXTURE_EXTERNAL_OES) -> EglSurfaceBlitter -> MediaCodec InputSurface`
     * Eliminates all `ImageReader` / `Bitmap` CPU readbacks and automatically falls back
     * to `EglSurfaceBlitter.drawBitmap` if an OEM ROM refuses VirtualDisplay creation.
     */
    private fun renderHtmlVideoZeroCopy(
        context: Context,
        baseDir: File?,
        plan: HyperFramesCompiler.CompiledPlan,
        bitrate: Int,
        videoMime: String,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        if (outFile.exists()) outFile.delete()
        val width = plan.width
        val height = plan.height
        val fps = plan.fps
        val totalFrames = ((plan.durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
        val frameDurationUs = 1_000_000L / fps.toLong()

        val format = MediaFormat.createVideoFormat(videoMime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }

        val codec = MediaCodec.createEncoderByType(videoMime)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var inputSurface: Surface? = null
        var blitter: EglSurfaceBlitter? = null
        var extInput: EglSurfaceBlitter.ExternalSurfaceInput? = null
        var host: OffscreenWebHost? = null
        var swBmp: Bitmap? = null
        var swCanvas: Canvas? = null
        var muxerStarted = false
        var trackIndex = -1
        var writtenFrames = 0L
        var dedupHits = 0
        var zeroCopyUsed = false
        val bufferInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) codec.signalEndOfInputStream()
            val timeoutUs = if (endOfStream) 10_000L else 0L
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encoded: ByteBuffer? = codec.getOutputBuffer(outIndex)
                        if (encoded != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0 && muxerStarted) {
                            bufferInfo.presentationTimeUs = writtenFrames * frameDurationUs
                            writtenFrames++
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()

            val webW = plan.authoredWidth
            val webH = plan.authoredHeight
            blitter = EglSurfaceBlitter(inputSurface, width, height)
            extInput = blitter.createExternalInputSurface(webW, webH)

            job.updateProgress(5, "loading_html")
            host = createWebHost(
                context = context,
                html = plan.assembledHtml,
                baseDir = baseDir,
                width = webW,
                height = webH,
                transparent = false,
                sceneSlots = plan.sceneSlots,
                externalSurface = extInput.surface,
            )
            zeroCopyUsed = host.virtualDisplay != null

            if (!zeroCopyUsed) {
                swBmp = Bitmap.createBitmap(webW, webH, Bitmap.Config.ARGB_8888)
                swCanvas = Canvas(swBmp)
            }

            var hasDrawnFirst = false
            for (i in 0 until totalFrames) {
                if (job.isCancelled) return JSONObject()
                val ptsUs = i * frameDurationUs
                val tMs = ptsUs / 1000L

                if (zeroCopyUsed) {
                    val (prevSeq, latch) = extInput.armWaiter()
                    val unchanged = seekAndCommitFrame(host.webView, tMs, allowUnchanged = hasDrawnFirst)
                    if (unchanged) {
                        dedupHits++
                        // Zero-copy GPU texture reuse: blit the already-bound OES frame directly.
                        blitter.drawExternalTexture(extInput, ptsUs)
                    } else {
                        extInput.awaitFrame(prevSeq, latch, timeoutMs = 120L)
                        blitter.drawExternalTexture(extInput, ptsUs)
                        hasDrawnFirst = true
                    }
                } else {
                    val unchanged = hasDrawnFirst && seekHyperFrames(host.webView, tMs)
                    if (unchanged) {
                        dedupHits++
                    } else {
                        if (!hasDrawnFirst) seekHyperFrames(host.webView, tMs)
                        waitVisualCommit(host.webView)
                        drawSoftwareWebView(host.webView, requireNotNull(swBmp), requireNotNull(swCanvas))
                        hasDrawnFirst = true
                    }
                    blitter.drawBitmap(requireNotNull(swBmp), ptsUs)
                }

                drainEncoder(endOfStream = false)
                job.updateProgress((((i + 1) * 95) / totalFrames).coerceIn(1, 95), "frame_${i + 1}/$totalFrames")
            }
            drainEncoder(endOfStream = true)

            return JSONObject().apply {
                put("renderPath", "html_only")
                put("zeroCopyGpu", zeroCopyUsed)
                put("hardware", zeroCopyUsed)
                put("codec", videoMime)
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                put("width", width)
                put("height", height)
                put("fps", fps)
                put("durationMs", plan.durationMs)
                put("frames", totalFrames)
                put("dedupFrames", dedupHits)
                put("bytes", outFile.length())
            }
        } finally {
            destroyWebHost(host)
            swBmp?.recycle()
            runCatching { extInput?.release() }
            runCatching { blitter?.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface?.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    // --------------------------------------------------- WebView Host & __hf ----

    private class OffscreenWebHost(
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val readerThread: HandlerThread?,
        val frameSeq: AtomicLong,
        val imageWaitLatch: AtomicReference<CountDownLatch?>,
    ) {
        val isHardware: Boolean get() = virtualDisplay != null
    }

    private fun createPinnedDensityContext(base: Context, densityDpi: Int): Context {
        val cfg = Configuration(base.resources.configuration).apply {
            this.densityDpi = densityDpi
            fontScale = 1.0f
        }
        return base.createConfigurationContext(cfg)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebHost(
        context: Context,
        html: String,
        baseDir: File?,
        width: Int,
        height: Int,
        transparent: Boolean,
        sceneSlots: List<HyperFramesCompiler.SceneSlot>,
        externalSurface: Surface?,
    ): OffscreenWebHost {
        val hostRef = AtomicReference<OffscreenWebHost?>()
        val loadLatch = CountDownLatch(1)
        val errRef = AtomicReference<String?>()

        mainHandler.post {
            val appContext = context.applicationContext
            val activeActivity = PiActivityTracker.currentActivity()
            val densityDpi = DisplayMetrics.DENSITY_DEFAULT
            var vDisplay: VirtualDisplay? = null
            var presentation: Presentation? = null
            var reader: ImageReader? = null
            var readerThread: HandlerThread? = null
            val frameSeq = AtomicLong(0L)
            val imageWaitLatch = AtomicReference<CountDownLatch?>(null)
            var wv: WebView? = null

            try {
                var displayCtx: Context = createPinnedDensityContext(appContext, densityDpi)

                if (activeActivity != null) {
                    runCatching {
                        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                        val targetSurface: Surface = if (externalSurface != null) {
                            externalSurface
                        } else {
                            val thread = HandlerThread("pi-hf-still-${System.nanoTime()}").apply { start() }
                            readerThread = thread
                            val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                            imgReader.setOnImageAvailableListener({
                                frameSeq.incrementAndGet()
                                imageWaitLatch.getAndSet(null)?.countDown()
                            }, Handler(thread.looper))
                            reader = imgReader
                            imgReader.surface
                        }
                        val vd = dm.createVirtualDisplay(
                            "pi-hf-${System.nanoTime()}",
                            width,
                            height,
                            densityDpi,
                            targetSurface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (vd != null) {
                            vDisplay = vd
                            displayCtx = createPinnedDensityContext(activeActivity.createDisplayContext(vd.display), densityDpi)
                        } else {
                            runCatching { reader?.close() }
                            reader = null
                        }
                    }.onFailure {
                        runCatching { reader?.close() }
                        runCatching { vDisplay?.release() }
                        reader = null
                        vDisplay = null
                        displayCtx = createPinnedDensityContext(appContext, densityDpi)
                    }
                }

                fun configureWebView(target: WebView, isSoftware: Boolean) {
                    if (isSoftware) {
                        target.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    target.setBackgroundColor(if (transparent) Color.TRANSPARENT else Color.BLACK)
                    target.isVerticalScrollBarEnabled = false
                    target.isHorizontalScrollBarEnabled = false
                    target.overScrollMode = View.OVER_SCROLL_NEVER
                    target.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        allowContentAccess = false
                        allowFileAccess = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        useWideViewPort = false
                        loadWithOverviewMode = false
                        layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                        textZoom = 100
                        setSupportZoom(false)
                        builtInZoomControls = false
                    }
                    target.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean = true
                    }
                    target.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? = WebViewLocalMediaResponder.intercept(
                            context = appContext,
                            request = request,
                            baseDir = baseDir,
                            allowLocalMedia = true,
                        )

                        override fun onPageFinished(view: WebView, url: String?) {
                            loadLatch.countDown()
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            if (request.isForMainFrame) {
                                errRef.compareAndSet(null, "页面加载失败（${error.errorCode}）：${error.description}")
                                loadLatch.countDown()
                            }
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            errRef.compareAndSet(null, "WebView 渲染进程异常终止（didCrash=${detail.didCrash()}）。")
                            loadLatch.countDown()
                            return true
                        }
                    }
                }

                fun layoutSoftware(target: WebView) {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                    target.measure(wSpec, hSpec)
                    target.layout(0, 0, width, height)
                }

                var webView = WebView(displayCtx)
                configureWebView(webView, isSoftware = vDisplay == null)

                if (vDisplay != null && activeActivity != null) {
                    val pres = object : Presentation(activeActivity, vDisplay!!.display) {}
                    pres.window?.apply {
                        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                        setFormat(PixelFormat.TRANSLUCENT)
                        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    }
                    val container = FrameLayout(displayCtx).apply {
                        setBackgroundColor(if (transparent) Color.TRANSPARENT else Color.BLACK)
                        clipChildren = true
                        clipToPadding = true
                        addView(webView, FrameLayout.LayoutParams(width, height))
                    }
                    pres.setContentView(container)
                    val shown = runCatching { pres.show() }.isSuccess
                    if (shown) {
                        presentation = pres
                    } else {
                        runCatching { pres.dismiss() }
                        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                        runCatching { webView.destroy() }
                        runCatching { vDisplay?.release() }
                        runCatching { reader?.setOnImageAvailableListener(null, null) }
                        runCatching { reader?.close() }
                        runCatching { readerThread?.quitSafely() }
                        vDisplay = null
                        readerThread = null
                        reader = null
                        val swCtx = createPinnedDensityContext(appContext, densityDpi)
                        webView = WebView(swCtx)
                        configureWebView(webView, isSoftware = true)
                        layoutSoftware(webView)
                    }
                } else {
                    layoutSoftware(webView)
                }

                wv = webView
                hostRef.set(OffscreenWebHost(webView, vDisplay, presentation, reader, readerThread, frameSeq, imageWaitLatch))

                val injectedHtml = injectHyperFramesShim(html, sceneSlots)
                val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}"
                webView.loadDataWithBaseURL(baseUrl, injectedHtml, "text/html", "UTF-8", null)
            } catch (e: Exception) {
                runCatching { presentation?.dismiss() }
                runCatching { (wv?.parent as? ViewGroup)?.removeView(wv) }
                runCatching { wv?.destroy() }
                runCatching { vDisplay?.release() }
                runCatching { reader?.close() }
                errRef.set(e.message ?: "WebView init failed")
                loadLatch.countDown()
            }
        }

        if (!loadLatch.await(20, TimeUnit.SECONDS)) {
            destroyWebHost(hostRef.get())
            throw IllegalStateException("HyperFrames 页面加载超时（20s）。")
        }
        errRef.get()?.let {
            destroyWebHost(hostRef.get())
            throw IllegalStateException(it)
        }
        return hostRef.get() ?: throw IllegalStateException("WebView 初始化失败。")
    }

    /**
     * Injects deterministic HyperFrames runtime (`window.__piSeek(ms)`):
     *  - Drives `window.__hf.seek(ms)` and `window.__renderAt(ms)`
     *  - Drives each mounted sub-composition's `window.__timelines[id]` using its local clock
     *  - Drives native CSS/WAAPI `document.getAnimations()`
     *  - Frame-accurately seeks any complex inline `<video>` elements (`currentTime` + `seeked`)
     *  - Toggles `.clip[data-start][data-duration]` visibility and detects unchanged static frames
     */
    private fun injectHyperFramesShim(html: String, sceneSlots: List<HyperFramesCompiler.SceneSlot>): String {
        val slotsMapJson = JSONObject().apply {
            for (s in sceneSlots) {
                put(s.id, JSONObject().put("startMs", s.startMs).put("durationMs", s.durationMs))
            }
        }
        val shim = """
            <script>
            (function(){
              window.__timelines = window.__timelines || {};
              var sceneSlots = $slotsMapJson;
              var lastClipMask = null;
              var GRADE_PRESETS = {
                'warm-daylight': { temperature: 0.22, contrast: 0.08, saturation: 0.10, exposure: 0.08 },
                'cool-twilight': { temperature: -0.26, tint: 0.06, contrast: 0.14, saturation: -0.08, exposure: -0.06 },
                'teal-orange-blockbuster': { contrast: 0.18, saturation: 0.08, temperature: 0.10, tint: -0.08 },
                'bleach-bypass': { contrast: 0.55, saturation: -0.72, temperature: -0.02, whites: 0.18 },
                'film-fade': { blacks: 0.35, contrast: -0.28, temperature: 0.16, saturation: -0.12 },
                'vivid': { contrast: 0.18, saturation: 0.35, exposure: 0.05 },
                'noir': { saturation: -1.0, contrast: 0.35, blacks: -0.05 },
                'vintage-warm': { sepia: 0.35, contrast: -0.10, temperature: 0.20, saturation: -0.18 },
                'crisp-clean': { contrast: 0.14, saturation: 0.08, exposure: 0.04, sharpen: 0.25 },
                'ins-clear': { contrast: -0.06, saturation: -0.08, exposure: 0.08, temperature: 0.06 },
                'golden-hour': { temperature: 0.36, exposure: 0.10, contrast: 0.06, saturation: 0.15 },
                'cyberpunk': { contrast: 0.28, saturation: 0.42, tint: 0.24, temperature: -0.16 },
                'muted-editorial': { contrast: -0.12, saturation: -0.28, blacks: 0.12 }
              };
              function ensureSvgFilterHost() {
                var svg = document.getElementById('__pi_grade_svg');
                if (svg) return svg;
                svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
                svg.id = '__pi_grade_svg';
                svg.setAttribute('width', '0');
                svg.setAttribute('height', '0');
                svg.style.cssText = 'position:absolute;width:0;height:0;pointer-events:none;overflow:hidden;';
                var defs = document.createElementNS('http://www.w3.org/2000/svg', 'defs');
                svg.appendChild(defs);
                (document.body || document.documentElement).appendChild(svg);
                return svg;
              }
              var _hasGraded = null;
              function applyColorGrading() {
                if (_hasGraded === false) return;
                var graded = document.querySelectorAll('[data-color-grading]');
                if (_hasGraded === null) _hasGraded = graded.length > 0;
                if (!_hasGraded) return;
                for (var gIdx = 0; gIdx < graded.length; gIdx++) {
                  var el = graded[gIdx];
                  var raw = el.getAttribute('data-color-grading');
                  if (!raw) continue;
                  var cfg;
                  try { cfg = JSON.parse(raw); } catch (_) { continue; }
                  var cs = window.getComputedStyle(el);
                  var cssInt = parseFloat(cs.getPropertyValue('--hf-color-grading-intensity'));
                  var intensity = isFinite(cssInt) ? cssInt : (typeof cfg.intensity === 'number' ? cfg.intensity : 1);
                  intensity = Math.max(0, Math.min(1, intensity));
                  if (intensity <= 0.0001) {
                    if (el.dataset.piBaseFilter !== undefined) {
                      el.style.filter = el.dataset.piBaseFilter;
                    } else if (el.style.filter && el.style.filter.indexOf('__pi_grade_') !== -1) {
                      el.style.filter = '';
                    }
                    continue;
                  }
                  if (el.dataset.piBaseFilter === undefined) {
                    el.dataset.piBaseFilter = el.style.filter || '';
                  }
                  var p = {};
                  var preset = cfg.preset && GRADE_PRESETS[cfg.preset];
                  if (preset) { for (var pk in preset) p[pk] = preset[pk]; }
                  if (cfg.params && typeof cfg.params === 'object') { for (var ppk in cfg.params) p[ppk] = cfg.params[ppk]; }
                  for (var ck in cfg) {
                    if (typeof cfg[ck] === 'number' && ck !== 'intensity') p[ck] = cfg[ck];
                  }
                  var cssExp = parseFloat(cs.getPropertyValue('--hf-color-grading-exposure'));
                  if (isFinite(cssExp)) p.exposure = cssExp;
                  var cssBlur = parseFloat(cs.getPropertyValue('--hf-color-grading-blur'));
                  if (isFinite(cssBlur)) p.blur = cssBlur;

                  var exp = (p.exposure || 0) * intensity;
                  var con = (p.contrast || 0) * intensity;
                  var sat = (p.saturation || 0) * intensity;
                  var temp = (p.temperature || 0) * intensity;
                  var tint = (p.tint || 0) * intensity;
                  var blacks = (p.blacks || 0) * intensity;
                  var sep = (p.sepia || 0) * intensity;
                  var blurPx = Math.max(0, (p.blur || 0) * intensity * 12);

                  var bright = Math.max(0.05, Math.pow(2, exp) + blacks * 0.18);
                  var contrastCss = Math.max(0.1, 1 + con * 0.85 - blacks * 0.15);
                  var satCss = Math.max(0, 1 + sat);

                  var filterParts = [];
                  if (el.dataset.piBaseFilter) filterParts.push(el.dataset.piBaseFilter);
                  filterParts.push('brightness(' + bright.toFixed(4) + ')');
                  filterParts.push('contrast(' + contrastCss.toFixed(4) + ')');
                  filterParts.push('saturate(' + satCss.toFixed(4) + ')');
                  if (sep > 0.001) filterParts.push('sepia(' + Math.min(1, sep).toFixed(4) + ')');
                  if (blurPx > 0.01) filterParts.push('blur(' + blurPx.toFixed(2) + 'px)');

                  if (Math.abs(temp) > 0.001 || Math.abs(tint) > 0.001 || (p.sharpen || 0) * intensity > 0.001) {
                    var fid = '__pi_grade_' + gIdx;
                    var svg = ensureSvgFilterHost();
                    var defs = svg.firstChild;
                    var flt = document.getElementById(fid);
                    if (!flt) {
                      flt = document.createElementNS('http://www.w3.org/2000/svg', 'filter');
                      flt.id = fid;
                      flt.setAttribute('color-interpolation-filters', 'sRGB');
                      defs.appendChild(flt);
                    }
                    while (flt.firstChild) flt.removeChild(flt.firstChild);
                    var rGain = 1 + temp * 0.28 + tint * 0.08;
                    var gGain = 1 + temp * 0.04 - tint * 0.14;
                    var bGain = 1 - temp * 0.28 + tint * 0.08;
                    var cm = document.createElementNS('http://www.w3.org/2000/svg', 'feColorMatrix');
                    cm.setAttribute('type', 'matrix');
                    cm.setAttribute('values',
                      rGain.toFixed(4) + ' 0 0 0 0 ' +
                      '0 ' + gGain.toFixed(4) + ' 0 0 0 ' +
                      '0 0 ' + bGain.toFixed(4) + ' 0 0 ' +
                      '0 0 0 1 0');
                    flt.appendChild(cm);
                    var sh = (p.sharpen || 0) * intensity;
                    if (sh > 0.001) {
                      var center = 1 + 4 * sh;
                      var edge = -sh;
                      var conv = document.createElementNS('http://www.w3.org/2000/svg', 'feConvolveMatrix');
                      conv.setAttribute('order', '3');
                      conv.setAttribute('kernelMatrix', '0 ' + edge + ' 0 ' + edge + ' ' + center + ' ' + edge + ' 0 ' + edge + ' 0');
                      conv.setAttribute('preserveAlpha', 'true');
                      flt.appendChild(conv);
                    }
                    filterParts.push('url(#' + fid + ')');
                  }
                  el.style.filter = filterParts.join(' ');
                }
              }
              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', applyColorGrading);
              } else {
                applyColorGrading();
              }

              window.__piSeek = function(ms) {
                var sec = ms / 1000;
                var dynamic = false;
                if (window.__hf && typeof window.__hf.seek === 'function') {
                  var res = window.__hf.seek(ms);
                  if (res === 'unchanged') return 'unchanged';
                  dynamic = true;
                }
                if (typeof window.__renderAt === 'function') {
                  window.__renderAt(ms);
                  dynamic = true;
                }
                var tls = window.__timelines;
                for (var k in tls) {
                  var tl = tls[k];
                  if (!tl) continue;
                  var slot = sceneSlots[k];
                  var localMs = slot ? Math.max(0, ms - slot.startMs) : ms;
                  if (slot && slot.durationMs > 0 && localMs > slot.durationMs) localMs = slot.durationMs;
                  if (typeof tl.time === 'function') {
                    if (typeof tl.pause === 'function') tl.pause();
                    tl.time(localMs / 1000);
                    dynamic = true;
                  } else if (typeof tl.seek === 'function') {
                    tl.seek(localMs);
                    dynamic = true;
                  }
                }
                if (document.getAnimations) {
                  var anims = document.getAnimations();
                  for (var i = 0; i < anims.length; i++) {
                    var a = anims[i];
                    if (a.playState !== 'paused') a.pause();
                    a.currentTime = ms;
                    dynamic = true;
                  }
                }
                var vids = document.querySelectorAll('video');
                for (var vIdx = 0; vIdx < vids.length; vIdx++) {
                  var v = vids[vIdx];
                  if (v.style.visibility === 'hidden') continue;
                  var vStart = parseFloat(v.getAttribute('data-start') || '0');
                  var vDur = parseFloat(v.getAttribute('data-duration') || '999999');
                  var vMediaStart = parseFloat(v.getAttribute('data-media-start') || v.getAttribute('data-trim-start') || '0');
                  var vRate = parseFloat(v.getAttribute('data-playback-rate') || '1') || 1;
                  if (sec >= vStart && sec < vStart + vDur) {
                    var target = Math.max(0, vMediaStart + (sec - vStart) * vRate);
                    if (v.readyState >= 1 && Math.abs(v.currentTime - target) > 0.008) {
                      try { v.pause(); v.currentTime = target; } catch (_) {}
                    }
                    dynamic = true;
                  }
                }
                var clips = document.querySelectorAll('.clip[data-start]');
                var mask = '';
                for (var j = 0; j < clips.length; j++) {
                  var el = clips[j];
                  var s = parseFloat(el.getAttribute('data-start') || '0');
                  var d = parseFloat(el.getAttribute('data-duration') || '999999');
                  var vis = (sec >= s && sec < s + d);
                  el.style.visibility = vis ? 'visible' : 'hidden';
                  mask += vis ? '1' : '0';
                }
                applyColorGrading();
                if (!dynamic && lastClipMask !== null && mask === lastClipMask) {
                  return 'unchanged';
                }
                lastClipMask = mask;
                return 'drawn';
              };
            })();
            </script>
        """.trimIndent()
        return if (html.contains("</head>", ignoreCase = true)) {
            html.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), "$shim</head>")
        } else {
            "$shim\n$html"
        }
    }

    private fun seekAndCommitFrame(wv: WebView, timeMs: Long, allowUnchanged: Boolean): Boolean {
        val latch = CountDownLatch(1)
        val unchangedRef = AtomicReference(false)
        mainHandler.post {
            wv.evaluateJavascript("window.__piSeek($timeMs)") { value ->
                val isUnchanged = allowUnchanged && value?.trim('"') == "unchanged"
                if (isUnchanged) {
                    unchangedRef.set(true)
                    latch.countDown()
                } else {
                    wv.postVisualStateCallback(System.nanoTime(), object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            wv.invalidate()
                            latch.countDown()
                        }
                    })
                }
            }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return unchangedRef.get()
    }

    private fun seekHyperFrames(wv: WebView, timeMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        mainHandler.post {
            wv.evaluateJavascript("window.__piSeek($timeMs)") { value ->
                out.set(value ?: "")
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return out.get().trim('"') == "unchanged"
    }

    private fun waitVisualCommit(wv: WebView) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            if (wv.layerType != View.LAYER_TYPE_SOFTWARE) {
                wv.postVisualStateCallback(System.nanoTime(), object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        latch.countDown()
                    }
                })
            } else {
                wv.evaluateJavascript("new Promise(r => requestAnimationFrame(() => r(1)))") {
                    latch.countDown()
                }
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (src.width == targetW && src.height == targetH) return src
        val scaled = Bitmap.createScaledBitmap(src, targetW, targetH, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    private fun captureHostBitmap(host: OffscreenWebHost, width: Int, height: Int): Bitmap {
        val reader = host.imageReader
        if (reader != null && host.virtualDisplay != null) {
            runCatching { reader.acquireLatestImage()?.close() }
            val latch = CountDownLatch(1)
            host.imageWaitLatch.set(latch)
            mainHandler.post {
                host.webView.invalidate()
            }
            latch.await(900L, TimeUnit.MILLISECONDS)
            host.imageWaitLatch.compareAndSet(latch, null)

            for (attempt in 0 until 12) {
                val img = reader.acquireLatestImage()
                if (img != null) {
                    return try {
                        imageToBitmap(img, width, height)
                    } finally {
                        img.close()
                    }
                }
                Thread.sleep(20L)
            }
        }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawSoftwareWebView(host.webView, bmp, canvas)
        return bmp
    }

    private fun drawSoftwareWebView(wv: WebView, bmp: Bitmap, canvas: Canvas) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            bmp.eraseColor(Color.TRANSPARENT)
            wv.draw(canvas)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun destroyWebHost(host: OffscreenWebHost?) {
        if (host == null) return
        mainHandler.post {
            runCatching { host.webView.stopLoading() }
            runCatching { host.presentation?.dismiss() }
            runCatching { (host.webView.parent as? ViewGroup)?.removeView(host.webView) }
            runCatching { host.webView.destroy() }
            runCatching { host.virtualDisplay?.release() }
            runCatching { host.imageReader?.setOnImageAvailableListener(null, null) }
            runCatching { host.imageReader?.close() }
            runCatching { host.readerThread?.quitSafely() }
        }
    }

    // -------------------------------------------------------------- Helpers ----

    private fun loadInputHtml(context: Context, spec: JSONObject): Triple<String, File?, String?> {
        val inline = spec.optString("html").trim()
        if (inline.isNotEmpty()) {
            val ws = DeviceWorkspace.shellPath()?.let { File(it) }
            return Triple(inline, ws, null)
        }
        val rawPath = spec.optString("project").trim().ifEmpty { spec.optString("htmlPath").trim() }
        if (rawPath.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "render 需要提供 project（目录或 index.html 路径）或 html。"),
            )
        }
        val resolved = runCatching { MediaPathResolver.resolveExistingFile(context, rawPath) }
            .getOrElse {
                val dir = MediaPathResolver.resolveOutputDir(context, rawPath, "")
                HyperFramesCompiler.resolveEntryHtml(dir)
            }
        val entry = HyperFramesCompiler.resolveEntryHtml(resolved)
        return Triple(entry.readText(Charsets.UTF_8), entry.parentFile, MediaPathResolver.toGuestPath(context, entry))
    }

    private fun resolveMediaUri(context: Context, baseDir: File?, src: String): Uri {
        val trimmed = src.trim()
        if (trimmed.startsWith("content://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return Uri.parse(trimmed)
        }
        if (baseDir != null) {
            val rel = File(baseDir, trimmed)
            if (rel.isFile) return Uri.fromFile(rel)
        }
        return MediaPathResolver.resolveInputUri(context, trimmed)
    }

    private fun gainProcessor(gain: Float): AudioProcessor =
        ChannelMixingAudioProcessor().apply {
            putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 2).scaleBy(gain))
            putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(gain))
        }

    /** Linear PCM-16 fade-in + fade-out processor for HyperFrames `data-fade-in` & `data-fade-out`. */
    internal class FadeAudioProcessor(
        private val fadeInMs: Long,
        private val fadeOutMs: Long,
        private val totalDurationMs: Long,
    ) : BaseAudioProcessor() {
        private var fadeInFrames: Long = 0L
        private var fadeOutFrames: Long = 0L
        private var totalFrames: Long = 0L
        private var processedFrames: Long = 0L

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || (fadeInMs <= 0L && fadeOutMs <= 0L)) {
                return AudioProcessor.AudioFormat.NOT_SET
            }
            val sr = inputAudioFormat.sampleRate.toLong()
            fadeInFrames = (sr * fadeInMs.coerceAtLeast(0L)) / 1000L
            fadeOutFrames = (sr * fadeOutMs.coerceAtLeast(0L)) / 1000L
            totalFrames = (sr * totalDurationMs.coerceAtLeast(0L)) / 1000L
            processedFrames = 0L
            return inputAudioFormat
        }

        internal fun gainAtFrame(frameIndex: Long): Float {
            var g = 1f
            if (fadeInFrames > 0L && frameIndex < fadeInFrames) {
                g = minOf(g, frameIndex.toFloat() / fadeInFrames.toFloat())
            }
            if (fadeOutFrames > 0L && totalFrames > 0L) {
                val fadeOutStart = (totalFrames - fadeOutFrames).coerceAtLeast(0L)
                if (frameIndex >= fadeOutStart) {
                    val remaining = (totalFrames - frameIndex).coerceAtLeast(0L)
                    g = minOf(g, remaining.toFloat() / fadeOutFrames.toFloat())
                }
            }
            return g.coerceIn(0f, 1f)
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining == 0) return
            val out = replaceOutputBuffer(remaining)
            val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
            val frameBytes = channels * 2
            var offset = inputBuffer.position()
            val limit = inputBuffer.limit()
            while (offset + frameBytes <= limit) {
                val factor = gainAtFrame(processedFrames)
                for (ch in 0 until channels) {
                    val sample = inputBuffer.getShort(offset + ch * 2)
                    val scaled = (sample * factor).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    out.putShort(scaled)
                }
                offset += frameBytes
                processedFrames++
            }
            inputBuffer.position(limit)
            out.flip()
        }

        override fun onFlush() {
            processedFrames = 0L
        }
    }

    private fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!obj.isNull(k)) out[k] = obj.opt(k)?.toString().orEmpty()
        }
        return out
    }

    private fun imageToBitmap(image: android.media.Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val rowPadding = plane.rowStride - plane.pixelStride * width
        val paddedWidth = width + rowPadding / plane.pixelStride
        val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(plane.buffer)
        if (paddedWidth == width) return raw
        val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
        raw.recycle()
        return cropped
    }

    private fun quoteJsonString(raw: String): String = buildString(raw.length + 2) {
        append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch.code < 0x20) append(String.format(java.util.Locale.US, "\\u%04x", ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
