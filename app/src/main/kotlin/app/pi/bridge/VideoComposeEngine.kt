package app.pi.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.text.Spannable
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.SpeedParameters
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GaussianBlur
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware video editing & GPU effects engine powered by Jetpack Media3 Transformer (1.11.1).
 *
 * Accepts a declarative JSON timeline:
 *  - `clips`: ordered video/image clips with trim, leading gap (`gapMs`), speed (`speed` +
 *    `maintainPitch`), still-image duration, rotation/scale/crop, built-in color/blur effects
 *    (`contrast`, `brightness`, `blur`, `rgb`, `hue`, `saturation`, `lightness`, `grayscale`,
 *    `invert`), audio (`gain`, `fadeInMs`, `fadeOutMs`), and custom OpenGL ES fragment shaders
 *    (`glsl: { fragment, uniforms }`).
 *  - `audioTracks`: optional BGM / voiceover tracks with `gapMs`, trim, loop, `gain`, `fadeInMs`,
 *    and `fadeOutMs`.
 *  - `videoTracks`: optional secondary video tracks for multi-track PiP / split-screen.
 *  - `overlays`: static or time-ranged (`startMs`/`endMs`) text or image overlays on GPU.
 *  - `output`: resolution/layout (`Presentation`), bitrate, codec MIME, transmux, HDR mode,
 *    and optional Gallery export.
 */
@OptIn(UnstableApi::class)
object VideoComposeEngine {

    private const val MAX_CONCURRENT_JOBS = 2
    private const val PROGRESS_POLL_INTERVAL_MS = 500L
    private const val DEFAULT_IMAGE_DURATION_MS = 3000L
    private const val DEFAULT_IMAGE_FRAME_RATE = 30

    private val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif", "avif",
    )

    private val transformerThread: HandlerThread by lazy {
        HandlerThread("pi-media3-transformer").apply { start() }
    }

    private val transformerHandler: Handler by lazy {
        Handler(transformerThread.looper)
    }

    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pi-media3-io").apply { isDaemon = true }
    }

    private val composeSemaphore = Semaphore(MAX_CONCURRENT_JOBS, true)

    private data class ClipBuildResult(
        val item: EditedMediaItem,
        val uri: Uri,
        val isImage: Boolean,
        val hasClipping: Boolean,
        val hasVideoEffect: Boolean,
        val hasAudioEffect: Boolean,
        val hasSpeedChange: Boolean,
        val removeAudio: Boolean,
        val removeVideo: Boolean,
    )

    private data class CompositionBuildResult(
        val composition: Composition,
        val canTrimOptimize: Boolean,
    )

    fun startCompose(context: Context, spec: JSONObject): JSONObject {
        val appContext = context.applicationContext
        val clipsJson = spec.optJSONArray("clips")
        if (clipsJson == null || clipsJson.length() == 0) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "video_compose 需要至少 1 个 clips 片段。"),
            )
        }

        val job = MediaJobManager.create("video_compose")
        val overlayBitmaps = ArrayList<Bitmap>()

        val outputSpec = spec.optJSONObject("output") ?: JSONObject()
        val outFile: File
        val built: CompositionBuildResult
        val transformerBuilder: Transformer.Builder
        try {
            outFile = MediaPathResolver.resolveOutputFile(
                appContext,
                outputSpec.optString("path").takeIf { it.isNotBlank() },
                "compose_${job.id}.mp4",
            )
            if (outFile.exists()) outFile.delete()

            built = buildComposition(appContext, spec, clipsJson, outputSpec, overlayBitmaps)

            transformerBuilder = Transformer.Builder(appContext)
                .setLooper(transformerThread.looper)

            val videoMime = normalizeVideoMime(outputSpec.optString("videoMime"))
            if (videoMime != null) transformerBuilder.setVideoMimeType(videoMime)
            val audioMime = normalizeAudioMime(outputSpec.optString("audioMime"))
            if (audioMime != null) transformerBuilder.setAudioMimeType(audioMime)

            val bitrate = outputSpec.optInt("bitrate", 0)
            if (bitrate > 0) {
                val videoSettings = VideoEncoderSettings.Builder()
                    .setBitrate(bitrate.coerceIn(200_000, 80_000_000))
                    .build()
                val encoderFactory = DefaultEncoderFactory.Builder(appContext)
                    .setRequestedVideoEncoderSettings(videoSettings)
                    .build()
                transformerBuilder.setEncoderFactory(encoderFactory)
            }

            if (built.canTrimOptimize && videoMime == null && audioMime == null && bitrate <= 0) {
                transformerBuilder.experimentalSetTrimOptimizationEnabled(true)
            }
        } catch (error: Throwable) {
            recycleBitmaps(overlayBitmaps)
            job.fail(error.message ?: "视频合成参数校验失败")
            throw error
        }

        val saveToGallery = outputSpec.optBoolean("saveToGallery", false)
        val album = outputSpec.optString("album").takeIf { it.isNotBlank() }

        val activeTransformer = AtomicReference<Transformer?>(null)
        val activePoll = AtomicReference<Runnable?>(null)
        val permitAcquired = AtomicBoolean(false)
        val permitReleased = AtomicBoolean(false)
        val fallbacks = JSONArray()

        fun releasePermitOnce() {
            if (permitAcquired.get() && permitReleased.compareAndSet(false, true)) {
                composeSemaphore.release()
            }
        }

        fun cleanupResources(deleteOutput: Boolean) {
            activePoll.getAndSet(null)?.let { transformerHandler.removeCallbacks(it) }
            recycleBitmaps(overlayBitmaps)
            if (deleteOutput) {
                runCatching { if (outFile.exists()) outFile.delete() }
            }
            releasePermitOnce()
        }

        // Register cancel hook BEFORE dispatching so early cancellation is never lost.
        job.setCancelHook {
            transformerHandler.post {
                activePoll.getAndSet(null)?.let { transformerHandler.removeCallbacks(it) }
                activeTransformer.getAndSet(null)?.let { t ->
                    runCatching { t.cancel() }
                }
                cleanupResources(deleteOutput = true)
            }
        }

        job.updateProgress(0, "queued")

        ioExecutor.execute {
            while (!job.isCancelled) {
                val acquired = try {
                    composeSemaphore.tryAcquire(200L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (acquired) {
                    permitAcquired.set(true)
                    break
                }
            }
            if (job.isCancelled) {
                cleanupResources(deleteOutput = true)
                return@execute
            }

            job.updateProgress(0, "preparing")

            transformerHandler.post {
                if (job.isCancelled) {
                    cleanupResources(deleteOutput = true)
                    return@post
                }

                val transformer = transformerBuilder
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult,
                            ) {
                                activeTransformer.set(null)
                                cleanupResources(deleteOutput = false)

                                val safeDurationMs =
                                    if (exportResult.durationMs == C.TIME_UNSET || exportResult.durationMs < 0L) {
                                        0L
                                    } else {
                                        exportResult.durationMs
                                    }
                                val result = JSONObject().apply {
                                    put("path", MediaPathResolver.toGuestPath(appContext, outFile))
                                    put("hostPath", outFile.absolutePath)
                                    put("bytes", outFile.length())
                                    put("durationMs", safeDurationMs)
                                    put("width", exportResult.width)
                                    put("height", exportResult.height)
                                    put("videoFrameCount", exportResult.videoFrameCount)
                                    exportResult.videoEncoderName?.let { put("videoEncoder", it) }
                                    exportResult.audioEncoderName?.let { put("audioEncoder", it) }
                                    if (fallbacks.length() > 0) {
                                        put("fallbacks", fallbacks)
                                    }
                                }
                                if (saveToGallery) {
                                    job.updateProgress(99, "saving_to_gallery")
                                    ioExecutor.execute {
                                        if (job.isCancelled) return@execute
                                        runCatching {
                                            val saved = MediaLibraryEngine.saveToGallery(
                                                context = appContext,
                                                sourcePath = outFile.absolutePath,
                                                displayName = outFile.name,
                                                album = album,
                                            )
                                            result.put("gallery", saved)
                                        }.onFailure { err ->
                                            result.put("galleryError", err.message ?: "save failed")
                                        }
                                        job.complete(result)
                                    }
                                } else {
                                    job.complete(result)
                                }
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                activeTransformer.set(null)
                                cleanupResources(deleteOutput = true)
                                val detail = buildString {
                                    append(exportException.errorCodeName)
                                    exportException.message?.let { append(": ").append(it) }
                                }
                                job.fail(detail)
                            }

                            override fun onFallbackApplied(
                                composition: Composition,
                                originalTransformationRequest: TransformationRequest,
                                fallbackTransformationRequest: TransformationRequest,
                            ) {
                                val entry = JSONObject().apply {
                                    originalTransformationRequest.videoMimeType?.let { put("originalVideoMime", it) }
                                    fallbackTransformationRequest.videoMimeType?.let { put("fallbackVideoMime", it) }
                                    originalTransformationRequest.audioMimeType?.let { put("originalAudioMime", it) }
                                    fallbackTransformationRequest.audioMimeType?.let { put("fallbackAudioMime", it) }
                                    if (originalTransformationRequest.outputHeight != C.LENGTH_UNSET) {
                                        put("originalOutputHeight", originalTransformationRequest.outputHeight)
                                    }
                                    if (fallbackTransformationRequest.outputHeight != C.LENGTH_UNSET) {
                                        put("fallbackOutputHeight", fallbackTransformationRequest.outputHeight)
                                    }
                                    put("originalHdrMode", originalTransformationRequest.hdrMode)
                                    put("fallbackHdrMode", fallbackTransformationRequest.hdrMode)
                                }
                                fallbacks.put(entry)
                            }
                        },
                    )
                    .build()

                activeTransformer.set(transformer)

                if (job.isCancelled) {
                    activeTransformer.set(null)
                    cleanupResources(deleteOutput = true)
                    return@post
                }

                try {
                    job.updateProgress(1, "encoding")
                    transformer.start(built.composition, outFile.absolutePath)
                    val holder = ProgressHolder()
                    val poll = object : Runnable {
                        override fun run() {
                            if (job.isCancelled || job.finishedAtMs != null) return
                            val state = runCatching { transformer.getProgress(holder) }
                                .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                            if (state == Transformer.PROGRESS_STATE_NOT_STARTED) {
                                return
                            }
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                job.updateProgress(holder.progress, "encoding")
                            }
                            transformerHandler.postDelayed(this, PROGRESS_POLL_INTERVAL_MS)
                        }
                    }
                    activePoll.set(poll)
                    transformerHandler.postDelayed(poll, PROGRESS_POLL_INTERVAL_MS)
                } catch (error: Exception) {
                    activeTransformer.set(null)
                    cleanupResources(deleteOutput = true)
                    job.fail("Transformer 启动失败：${error.message}")
                }
            }
        }

        return job.toJson()
    }

    private fun buildComposition(
        context: Context,
        spec: JSONObject,
        clipsJson: JSONArray,
        outputSpec: JSONObject,
        overlayBitmaps: MutableList<Bitmap>,
    ): CompositionBuildResult {
        val primaryClips = ArrayList<Pair<Long, ClipBuildResult>>(clipsJson.length())
        for (i in 0 until clipsJson.length()) {
            val clip = clipsJson.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i] 必须是对象。"))
            val gapMs = clip.optLong("gapMs", 0L)
            if (gapMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i].gapMs 不能为负数。"))
            }
            primaryClips.add(gapMs to buildClip(context, clip, applyTransform = true))
        }

        val allRemoveVideo = primaryClips.all { it.second.removeVideo }
        val allRemoveAudio = primaryClips.all { it.second.removeAudio || it.second.isImage }
        val primaryTrackTypes = when {
            allRemoveVideo -> setOf(C.TRACK_TYPE_AUDIO)
            allRemoveAudio -> setOf(C.TRACK_TYPE_VIDEO)
            else -> setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
        }
        val primarySeqBuilder = EditedMediaItemSequence.Builder(primaryTrackTypes)
        for ((gapMs, builtClip) in primaryClips) {
            if (gapMs > 0L) primarySeqBuilder.addGap(gapMs * 1000L)
            primarySeqBuilder.addItem(builtClip.item)
        }

        val sequences = ArrayList<EditedMediaItemSequence>()
        sequences.add(primarySeqBuilder.build())

        var hasExtraAudioTracks = false
        var hasAudioTrackEffects = false
        val audioTracks = spec.optJSONArray("audioTracks")
        if (audioTracks != null) {
            for (i in 0 until audioTracks.length()) {
                val track = audioTracks.optJSONObject(i) ?: continue
                val source = track.optString("source").trim()
                if (source.isEmpty()) continue
                val uri = MediaPathResolver.resolveInputUri(context, source)
                val itemBuilder = MediaItem.Builder().setUri(uri)
                val (startMs, endMs) = validateAndApplyClipping(itemBuilder, track, "audioTracks[$i]")

                val audioProcessors = ArrayList<AudioProcessor>()
                if (track.has("gain")) {
                    val gain = track.optDouble("gain", 1.0).toFloat().coerceIn(0f, 4f)
                    audioProcessors.add(createGainProcessor(gain))
                    hasAudioTrackEffects = true
                }
                val trackFadeIn = track.optLong("fadeInMs", 0L).coerceAtLeast(0L)
                val trackFadeOut = track.optLong("fadeOutMs", 0L).coerceAtLeast(0L)
                if (trackFadeIn > 0L || trackFadeOut > 0L) {
                    val totalDurMs = if (trackFadeOut > 0L) {
                        resolveEffectiveDurationMs(context, uri, track, startMs, endMs, speed = 1f)
                    } else {
                        -1L
                    }
                    audioProcessors.add(FadeAudioProcessor(trackFadeIn, trackFadeOut, totalDurMs))
                    hasAudioTrackEffects = true
                }
                val edited = EditedMediaItem.Builder(itemBuilder.build())
                    .setRemoveVideo(true)
                    .setEffects(Effects(audioProcessors, emptyList()))
                    .build()
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                val gapMs = track.optLong("gapMs", 0L)
                if (gapMs < 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audioTracks[$i].gapMs 不能为负数。"))
                }
                if (gapMs > 0L) seqBuilder.addGap(gapMs * 1000L)
                seqBuilder.addItem(edited)
                if (track.optBoolean("loop", false)) {
                    seqBuilder.setIsLooping(true)
                }
                sequences.add(seqBuilder.build())
                hasExtraAudioTracks = true
            }
        }

        // Optional secondary video tracks for multi-track PiP / split-screen via VideoCompositorSettings.
        // Video compositor inputId counts video sequences only (0 = primary, 1+ = extra videoTracks).
        val trackOverlayMap = LinkedHashMap<Int, OverlaySettings>()
        var videoInputIndex = 1
        val extraVideoTracks = spec.optJSONArray("videoTracks")
        if (extraVideoTracks != null) {
            for (i in 0 until extraVideoTracks.length()) {
                val track = extraVideoTracks.optJSONObject(i) ?: continue
                val trackClips = track.optJSONArray("clips")
                val builtTrackClips = ArrayList<Pair<Long, ClipBuildResult>>()
                if (trackClips != null && trackClips.length() > 0) {
                    for (j in 0 until trackClips.length()) {
                        val c = trackClips.optJSONObject(j) ?: continue
                        val g = c.optLong("gapMs", 0L)
                        if (g < 0L) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "videoTracks[$i].clips[$j].gapMs 不能为负数。"),
                            )
                        }
                        builtTrackClips.add(g to buildClip(context, c, applyTransform = true))
                    }
                } else if (track.optString("source").isNotBlank()) {
                    // Shorthand single-source track: track-level scale/rotation go into StaticOverlaySettings only.
                    builtTrackClips.add(0L to buildClip(context, track, applyTransform = false))
                } else {
                    continue
                }
                if (builtTrackClips.isEmpty()) continue

                val trackAllNoAudio = builtTrackClips.all { it.second.removeAudio || it.second.isImage }
                val trackTypes = if (trackAllNoAudio) {
                    setOf(C.TRACK_TYPE_VIDEO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                }
                val trackSeqBuilder = EditedMediaItemSequence.Builder(trackTypes)
                val trackGapMs = track.optLong("gapMs", 0L)
                if (trackGapMs < 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "videoTracks[$i].gapMs 不能为负数。"))
                }
                if (trackGapMs > 0L) trackSeqBuilder.addGap(trackGapMs * 1000L)
                for ((g, builtClip) in builtTrackClips) {
                    if (g > 0L) trackSeqBuilder.addGap(g * 1000L)
                    trackSeqBuilder.addItem(builtClip.item)
                }
                if (track.optBoolean("loop", false)) trackSeqBuilder.setIsLooping(true)

                val inputId = videoInputIndex++
                sequences.add(trackSeqBuilder.build())
                val settings = StaticOverlaySettings.Builder()
                    .setBackgroundFrameAnchor(
                        track.optDouble("x", 0.0).toFloat().coerceIn(-1f, 1f),
                        track.optDouble("y", 0.0).toFloat().coerceIn(-1f, 1f),
                    )
                    .setOverlayFrameAnchor(0f, 0f)
                    .setScale(
                        track.optDouble("scale", 0.5).toFloat().coerceIn(0.05f, 4f),
                        track.optDouble("scale", 0.5).toFloat().coerceIn(0.05f, 4f),
                    )
                    .setAlphaScale(track.optDouble("alpha", 1.0).toFloat().coerceIn(0f, 1f))
                    .setRotationDegrees(track.optDouble("rotation", 0.0).toFloat())
                    .build()
                trackOverlayMap[inputId] = settings
            }
        }

        val compositionVideoEffects = ArrayList<Effect>()
        val firstClipUri = primaryClips.first().second.uri
        buildPresentation(context, outputSpec, firstClipUri)?.let { compositionVideoEffects.add(it) }
        val outputFps = outputSpec.optDouble("frameRate", 0.0).toFloat()
        if (outputFps > 0f) {
            compositionVideoEffects.add(FrameDropEffect.createDefaultFrameDropEffect(outputFps.coerceIn(1f, 120f)))
        }
        buildOverlayEffect(context, spec.optJSONArray("overlays"), overlayBitmaps)?.let {
            compositionVideoEffects.add(it)
        }
        spec.optJSONObject("glsl")?.let { glsl ->
            compositionVideoEffects.add(parseGlslEffect(glsl))
        }

        val transmuxVideo = outputSpec.optBoolean("transmuxVideo", false)
        val transmuxAudio = outputSpec.optBoolean("transmuxAudio", false)

        val anyClipVideoEffect = primaryClips.any { it.second.hasVideoEffect }
        val anyClipAudioEffect = primaryClips.any { it.second.hasAudioEffect }
        val anyClipSpeedChange = primaryClips.any { it.second.hasSpeedChange }
        val anyClipImage = primaryClips.any { it.second.isImage }

        if (transmuxVideo && (
                anyClipVideoEffect ||
                    anyClipSpeedChange ||
                    anyClipImage ||
                    compositionVideoEffects.isNotEmpty() ||
                    trackOverlayMap.isNotEmpty()
                )
        ) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "transmuxVideo 不能与视频特效、变速、分辨率/帧率调整、叠加层、多视频轨或静态图片同时使用。",
                ),
            )
        }
        if (transmuxAudio && (
                anyClipAudioEffect ||
                    anyClipSpeedChange ||
                    hasExtraAudioTracks ||
                    hasAudioTrackEffects
                )
        ) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "transmuxAudio 不能与音频滤镜（gain/fade）、变速或多音轨混音同时使用。",
                ),
            )
        }

        val compBuilder = Composition.Builder(sequences)
        if (trackOverlayMap.isNotEmpty()) {
            val defaultSettings = StaticOverlaySettings.Builder().build()
            compBuilder.setVideoCompositorSettings(
                object : VideoCompositorSettings {
                    override fun getOutputSize(inputSizes: List<Size>): Size =
                        inputSizes.firstOrNull() ?: Size(1080, 1920)
                    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings =
                        trackOverlayMap[inputId] ?: defaultSettings
                },
            )
        }
        if (compositionVideoEffects.isNotEmpty()) {
            compBuilder.setEffects(Effects(emptyList(), compositionVideoEffects))
        }
        if (transmuxVideo) compBuilder.setTransmuxVideo(true)
        if (transmuxAudio) compBuilder.setTransmuxAudio(true)
        compBuilder.setHdrMode(resolveHdrMode(outputSpec.optString("hdrMode")))

        val canTrimOptimize = primaryClips.size == 1 &&
            primaryClips[0].first == 0L &&
            primaryClips[0].second.hasClipping &&
            !anyClipImage &&
            !anyClipVideoEffect &&
            !anyClipAudioEffect &&
            !anyClipSpeedChange &&
            !hasExtraAudioTracks &&
            trackOverlayMap.isEmpty() &&
            compositionVideoEffects.isEmpty() &&
            !transmuxVideo &&
            !transmuxAudio

        return CompositionBuildResult(
            composition = compBuilder.build(),
            canTrimOptimize = canTrimOptimize,
        )
    }

    private fun buildClip(
        context: Context,
        clip: JSONObject,
        applyTransform: Boolean,
    ): ClipBuildResult {
        val source = clip.optString("source").trim()
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val isImage = isImageSource(context, uri, source, clip)
        val itemBuilder = MediaItem.Builder().setUri(uri)

        val (startMs, endMs) = validateAndApplyClipping(itemBuilder, clip, "clip")
        val hasClipping = startMs >= 0L || endMs > 0L

        if (isImage) {
            val imgDurationMs = clip.optLong("durationMs", -1L).takeIf { it > 0L } ?: DEFAULT_IMAGE_DURATION_MS
            itemBuilder.setImageDurationMs(imgDurationMs)
        }

        val videoEffects = ArrayList<Effect>()
        val audioProcessors = ArrayList<AudioProcessor>()

        // Crop: [left, right, bottom, top] in normalized device coordinates (-1..1)
        clip.optJSONArray("crop")?.let { c ->
            if (c.length() != 4) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "crop 必须是长度为 4 的数组 [left, right, bottom, top]。"),
                )
            }
            val left = c.optDouble(0, Double.NaN).toFloat()
            val right = c.optDouble(1, Double.NaN).toFloat()
            val bottom = c.optDouble(2, Double.NaN).toFloat()
            val top = c.optDouble(3, Double.NaN).toFloat()
            if (left.isNaN() || right.isNaN() || bottom.isNaN() || top.isNaN() ||
                left < -1f || right > 1f || left >= right ||
                bottom < -1f || top > 1f || bottom >= top
            ) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "crop 参数无效：需满足 -1 <= left < right <= 1 且 -1 <= bottom < top <= 1。",
                    ),
                )
            }
            videoEffects.add(Crop(left, right, bottom, top))
        }

        if (applyTransform) {
            val rotation = clip.optDouble("rotation", 0.0).toFloat()
            val scale = clip.optDouble("scale", 1.0).toFloat()
            if (rotation != 0f || scale != 1f) {
                videoEffects.add(
                    ScaleAndRotateTransformation.Builder()
                        .setRotationDegrees(rotation)
                        .setScale(scale, scale)
                        .build(),
                )
            }
        }

        if (clip.has("contrast")) {
            val contrast = clip.optDouble("contrast", 0.0).toFloat().coerceIn(-1f, 1f)
            if (contrast != 0f) videoEffects.add(Contrast(contrast))
        }

        if (clip.has("brightness")) {
            val brightness = clip.optDouble("brightness", 0.0).toFloat().coerceIn(-1f, 1f)
            if (brightness != 0f) videoEffects.add(Brightness(brightness))
        }

        if (clip.has("blur")) {
            val sigma = clip.optDouble("blur", 0.0).toFloat()
            if (sigma < 0f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "blur sigma 不能为负数。"))
            }
            if (sigma > 0f) {
                videoEffects.add(GaussianBlur(sigma.coerceAtMost(50f)))
            }
        }

        clip.optJSONObject("rgb")?.let { rgb ->
            val r = (if (rgb.has("r")) rgb.optDouble("r", 1.0) else rgb.optDouble("red", 1.0)).toFloat()
            val g = (if (rgb.has("g")) rgb.optDouble("g", 1.0) else rgb.optDouble("green", 1.0)).toFloat()
            val b = (if (rgb.has("b")) rgb.optDouble("b", 1.0) else rgb.optDouble("blue", 1.0)).toFloat()
            if (r < 0f || g < 0f || b < 0f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "rgb 增益值不能为负数。"))
            }
            if (r != 1f || g != 1f || b != 1f) {
                videoEffects.add(
                    RgbAdjustment.Builder()
                        .setRedScale(r.coerceAtMost(4f))
                        .setGreenScale(g.coerceAtMost(4f))
                        .setBlueScale(b.coerceAtMost(4f))
                        .build(),
                )
            }
        }

        if (clip.has("hue") || clip.has("saturation") || clip.has("lightness")) {
            val hsl = HslAdjustment.Builder()
                .adjustHue(clip.optDouble("hue", 0.0).toFloat())
                .adjustSaturation(clip.optDouble("saturation", 0.0).toFloat().coerceIn(-100f, 100f))
                .adjustLightness(clip.optDouble("lightness", 0.0).toFloat().coerceIn(-100f, 100f))
                .build()
            videoEffects.add(hsl)
        }

        if (clip.optBoolean("grayscale", false)) {
            videoEffects.add(RgbFilter.createGrayscaleFilter())
        }
        if (clip.optBoolean("invert", false)) {
            videoEffects.add(RgbFilter.createInvertedFilter())
        }

        clip.optJSONObject("glsl")?.let { glsl ->
            videoEffects.add(parseGlslEffect(glsl))
        }

        val speed = clip.optDouble("speed", 1.0).toFloat()
        val hasSpeedChange = speed > 0f && speed != 1f
        val effectiveSpeed = if (hasSpeedChange) speed.coerceIn(0.1f, 16f) else 1f

        if (clip.has("gain")) {
            val gain = clip.optDouble("gain", 1.0).toFloat().coerceIn(0f, 4f)
            audioProcessors.add(createGainProcessor(gain))
        }
        val clipFadeIn = clip.optLong("fadeInMs", 0L).coerceAtLeast(0L)
        val clipFadeOut = clip.optLong("fadeOutMs", 0L).coerceAtLeast(0L)
        if (clipFadeIn > 0L || clipFadeOut > 0L) {
            val totalDurMs = if (clipFadeOut > 0L) {
                resolveEffectiveDurationMs(context, uri, clip, startMs, endMs, effectiveSpeed)
            } else {
                -1L
            }
            audioProcessors.add(FadeAudioProcessor(clipFadeIn, clipFadeOut, totalDurMs))
        }

        val removeAudio = clip.optBoolean("removeAudio", false)
        val removeVideo = clip.optBoolean("removeVideo", false)

        val editedBuilder = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveAudio(removeAudio)
            .setRemoveVideo(removeVideo)
            .setFlattenForSlowMotion(clip.optBoolean("flattenForSlowMotion", false))
            .setEffects(Effects(audioProcessors, videoEffects))

        if (hasSpeedChange) {
            val maintainPitch = clip.optBoolean("maintainPitch", true)
            val provider = object : SpeedProvider {
                override fun getSpeed(timeUs: Long): Float = effectiveSpeed
                override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
            }
            editedBuilder.setSpeed(SpeedParameters(provider, maintainPitch))
        }

        val durationMs = clip.optLong("durationMs", -1L)
        if (!isImage && durationMs > 0L) {
            editedBuilder.setDurationUs(durationMs * 1000L)
        }

        val frameRate = clip.optInt("frameRate", -1)
        if (isImage) {
            val targetFps = if (frameRate > 0) frameRate.coerceIn(1, 120) else DEFAULT_IMAGE_FRAME_RATE
            editedBuilder.setFrameRate(targetFps)
        } else if (frameRate > 0) {
            editedBuilder.setFrameRate(frameRate.coerceIn(1, 120))
        }

        return ClipBuildResult(
            item = editedBuilder.build(),
            uri = uri,
            isImage = isImage,
            hasClipping = hasClipping,
            hasVideoEffect = videoEffects.isNotEmpty(),
            hasAudioEffect = audioProcessors.isNotEmpty(),
            hasSpeedChange = hasSpeedChange,
            removeAudio = removeAudio,
            removeVideo = removeVideo,
        )
    }

    private fun validateAndApplyClipping(
        itemBuilder: MediaItem.Builder,
        obj: JSONObject,
        label: String,
    ): Pair<Long, Long> {
        val hasStart = obj.has("startMs")
        val hasEnd = obj.has("endMs")
        val startMs = if (hasStart) obj.optLong("startMs", -1L) else -1L
        val endMs = if (hasEnd) obj.optLong("endMs", -1L) else -1L

        if (hasStart && startMs < 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.startMs 不能小于 0。"))
        }
        if (hasEnd && endMs <= 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.endMs 必须大于 0。"))
        }
        if (hasStart && hasEnd && endMs <= startMs) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 的裁剪区间无效：endMs($endMs) 必须大于 startMs($startMs)。"),
            )
        }

        if (startMs >= 0L || endMs > 0L) {
            val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                if (startMs >= 0L) setStartPositionMs(startMs)
                if (endMs > 0L) setEndPositionMs(endMs)
            }.build()
            itemBuilder.setClippingConfiguration(clipCfg)
        }
        return startMs to endMs
    }

    private fun buildPresentation(
        context: Context,
        outputSpec: JSONObject,
        firstClipUri: Uri,
    ): Presentation? {
        val width = outputSpec.optInt("width", 0)
        val height = outputSpec.optInt("height", 0)
        if (width <= 0 && height <= 0) return null
        val layout = when (outputSpec.optString("layout").trim().lowercase()) {
            "crop", "scale_to_fit_with_crop" -> Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
            "stretch", "stretch_to_fit" -> Presentation.LAYOUT_STRETCH_TO_FIT
            else -> Presentation.LAYOUT_SCALE_TO_FIT
        }
        return when {
            width > 0 && height > 0 ->
                Presentation.createForWidthAndHeight(width, height, layout)
            height > 0 ->
                Presentation.createForHeight(height.coerceAtLeast(16))
            else -> {
                // Media3 Presentation has no createForWidth(); probe first clip aspect ratio to compute even height.
                val safeWidth = roundToEven(width.coerceAtLeast(16))
                val (srcW, srcH) = probeMediaDimensions(context, firstClipUri)
                val computedHeight = if (srcW > 0 && srcH > 0) {
                    roundToEven(((safeWidth.toLong() * srcH.toLong()) / srcW.toLong()).toInt().coerceAtLeast(16))
                } else {
                    roundToEven(((safeWidth * 9) / 16).coerceAtLeast(16))
                }
                Presentation.createForWidthAndHeight(safeWidth, computedHeight, layout)
            }
        }
    }

    private fun roundToEven(value: Int): Int {
        val clamped = value.coerceAtLeast(16)
        return if (clamped % 2 == 0) clamped else clamped + 1
    }

    private fun probeMediaDimensions(context: Context, uri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (w > 0 && h > 0) {
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                return if (rot == 90 || rot == 270) h to w else w to h
            }
        } catch (_: Exception) {
            // Fall through to image bounds probe.
        } finally {
            runCatching { retriever.release() }
        }

        return runCatching {
            fun open() = if (uri.scheme == "file") {
                File(requireNotNull(uri.path)).inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@runCatching 0 to 0
            val orientation = runCatching {
                open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE,
                -> h to w
                else -> w to h
            }
        }.getOrDefault(0 to 0)
    }

    private fun resolveEffectiveDurationMs(
        context: Context,
        uri: Uri,
        obj: JSONObject,
        startMs: Long,
        endMs: Long,
        speed: Float,
    ): Long {
        val explicitDuration = obj.optLong("durationMs", -1L)
        val rawMs = when {
            endMs > 0L -> endMs - startMs.coerceAtLeast(0L)
            explicitDuration > 0L -> explicitDuration
            else -> {
                val probed = probeMediaDurationMs(context, uri)
                if (probed > 0L) (probed - startMs.coerceAtLeast(0L)).coerceAtLeast(0L) else -1L
            }
        }
        if (rawMs <= 0L) return -1L
        return if (speed > 0f && speed != 1f) (rawMs / speed).toLong().coerceAtLeast(1L) else rawMs
    }

    private fun probeMediaDurationMs(context: Context, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } catch (_: Exception) {
            -1L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun isImageSource(context: Context, uri: Uri, rawSource: String, clip: JSONObject): Boolean {
        if (clip.optBoolean("isImage", false)) return true
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            if (mime != null && mime.startsWith("image/", ignoreCase = true)) return true
        }
        val pathForExt = uri.path ?: rawSource
        val dot = pathForExt.lastIndexOf('.')
        if (dot >= 0 && dot < pathForExt.length - 1) {
            val ext = pathForExt.substring(dot + 1).lowercase()
            if (ext in IMAGE_EXTENSIONS) return true
        }
        return false
    }

    private fun resolveHdrMode(raw: String?): Int = when (raw?.trim()?.lowercase()) {
        "mediacodec", "tone_map_mediacodec" -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            else -> Composition.HDR_MODE_KEEP_HDR
        }
        "tone_map_sdr", "sdr", "opengl", "tone_map_opengl" ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            } else {
                Composition.HDR_MODE_KEEP_HDR
            }
        else -> Composition.HDR_MODE_KEEP_HDR
    }

    private fun createGainProcessor(gain: Float): ChannelMixingAudioProcessor {
        val mixer = ChannelMixingAudioProcessor()
        mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 2).scaleBy(gain))
        mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(gain))
        for (ch in 3..6) {
            mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(ch, 2).scaleBy(gain))
        }
        return mixer
    }

    private fun buildOverlayEffect(
        context: Context,
        overlaysJson: JSONArray?,
        trackedBitmaps: MutableList<Bitmap>,
    ): OverlayEffect? {
        if (overlaysJson == null || overlaysJson.length() == 0) return null
        val list = ArrayList<TextureOverlay>()
        val hiddenSettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()

        for (i in 0 until overlaysJson.length()) {
            val spec = overlaysJson.optJSONObject(i) ?: continue
            val visibleSettings = StaticOverlaySettings.Builder()
                .setBackgroundFrameAnchor(
                    spec.optDouble("x", 0.0).toFloat().coerceIn(-1f, 1f),
                    spec.optDouble("y", 0.0).toFloat().coerceIn(-1f, 1f),
                )
                .setOverlayFrameAnchor(0f, 0f)
                .setScale(
                    spec.optDouble("scale", 1.0).toFloat().coerceIn(0.05f, 4f),
                    spec.optDouble("scale", 1.0).toFloat().coerceIn(0.05f, 4f),
                )
                .setAlphaScale(spec.optDouble("alpha", 1.0).toFloat().coerceIn(0f, 1f))
                .setRotationDegrees(spec.optDouble("rotation", 0.0).toFloat())
                .build()

            val hasStart = spec.has("startMs")
            val hasEnd = spec.has("endMs")
            val startMs = if (hasStart) spec.optLong("startMs", -1L) else -1L
            val endMs = if (hasEnd) spec.optLong("endMs", -1L) else -1L
            if (hasStart && startMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].startMs 不能小于 0。"))
            }
            if (hasEnd && endMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].endMs 不能小于 0。"))
            }
            if (hasStart && hasEnd && endMs < startMs) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "overlays[$i] 时间窗无效：endMs($endMs) 必须大于等于 startMs($startMs)。",
                    ),
                )
            }
            val startUs = if (hasStart) startMs * 1000L else -1L
            val endUs = if (hasEnd) endMs * 1000L else -1L
            val hasWindow = startUs >= 0L || endUs >= 0L

            when (spec.optString("type").trim().lowercase()) {
                "text" -> {
                    val text = spec.optString("text")
                    if (text.isEmpty()) continue
                    val span = SpannableString(text)
                    val fg = parseColorOrDefault(spec.optString("color"), Color.WHITE)
                    span.setSpan(ForegroundColorSpan(fg), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val sizePx = spec.optInt("sizePx", 48).coerceIn(12, 240)
                    span.setSpan(AbsoluteSizeSpan(sizePx), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val bgRaw = spec.optString("background").trim()
                    if (bgRaw.isNotEmpty()) {
                        val bg = parseColorOrDefault(bgRaw, Color.argb(160, 0, 0, 0))
                        span.setSpan(BackgroundColorSpan(bg), 0, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (!hasWindow) {
                        list.add(TextOverlay.createStaticTextOverlay(span, visibleSettings))
                    } else {
                        list.add(
                            object : TextOverlay() {
                                override fun getText(presentationTimeUs: Long): SpannableString = span
                                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                                    val afterStart = startUs < 0L || presentationTimeUs >= startUs
                                    val beforeEnd = endUs < 0L || presentationTimeUs <= endUs
                                    return if (afterStart && beforeEnd) visibleSettings else hiddenSettings
                                }
                            },
                        )
                    }
                }

                "image" -> {
                    val source = spec.optString("source").trim()
                    if (source.isEmpty()) continue
                    val bmp = MediaPathResolver.decodeBitmap(
                        context = context,
                        rawSource = source,
                        maxSide = 2048,
                    )
                    trackedBitmaps.add(bmp)
                    if (!hasWindow) {
                        list.add(BitmapOverlay.createStaticBitmapOverlay(bmp, visibleSettings))
                    } else {
                        list.add(
                            object : BitmapOverlay() {
                                override fun getBitmap(presentationTimeUs: Long): Bitmap = bmp
                                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                                    val afterStart = startUs < 0L || presentationTimeUs >= startUs
                                    val beforeEnd = endUs < 0L || presentationTimeUs <= endUs
                                    return if (afterStart && beforeEnd) visibleSettings else hiddenSettings
                                }
                            },
                        )
                    }
                }
            }
        }
        return if (list.isEmpty()) null else OverlayEffect(list)
    }

    private fun recycleBitmaps(bitmaps: MutableList<Bitmap>) {
        synchronized(bitmaps) {
            for (bmp in bitmaps) {
                runCatching {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            bitmaps.clear()
        }
    }

    private fun parseGlslEffect(glsl: JSONObject): CustomGlslEffect {
        val fragment = glsl.optString("fragment").trim()
        if (fragment.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "glsl.fragment 不能为空。"))
        }
        val uniforms = LinkedHashMap<String, FloatArray>()
        glsl.optJSONObject("uniforms")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val raw = obj.opt(key)
                when (raw) {
                    is Number -> uniforms[key] = floatArrayOf(raw.toFloat())
                    is JSONArray -> {
                        val arr = FloatArray(raw.length()) { idx -> raw.optDouble(idx, 0.0).toFloat() }
                        uniforms[key] = arr
                    }
                }
            }
        }
        return CustomGlslEffect(fragmentShader = fragment, uniforms = uniforms)
    }

    private fun parseColorOrDefault(raw: String?, fallback: Int): Int {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        return runCatching { Color.parseColor(trimmed) }.getOrDefault(fallback)
    }

    private fun normalizeVideoMime(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "h264", "avc", "video/avc" -> MimeTypes.VIDEO_H264
        "h265", "hevc", "video/hevc" -> MimeTypes.VIDEO_H265
        "av1", "video/av01" -> MimeTypes.VIDEO_AV1
        else -> null
    }

    private fun normalizeAudioMime(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "aac", "audio/mp4a-latm" -> MimeTypes.AUDIO_AAC
        "opus", "audio/opus" -> MimeTypes.AUDIO_OPUS
        else -> null
    }

    /**
     * Custom OpenGL ES fragment shader effect running zero-copy inside Media3 Transformer.
     */
    class CustomGlslEffect(
        private val fragmentShader: String,
        private val uniforms: Map<String, FloatArray>,
    ) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            CustomGlslShaderProgram(useHdr, fragmentShader, uniforms)
    }

    private class CustomGlslShaderProgram(
        useHdr: Boolean,
        fragmentShader: String,
        uniforms: Map<String, FloatArray>,
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private val timeUniform = FloatArray(1)
        private val resolutionUniform = FloatArray(2)

        init {
            val vertexShader = if (fragmentShader.trimStart().startsWith("#version 300 es")) {
                VERTEX_SHADER_300
            } else {
                VERTEX_SHADER_100
            }
            try {
                glProgram = GlProgram(vertexShader, fragmentShader)
                glProgram.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    4,
                )
                for ((name, values) in uniforms) {
                    glProgram.setFloatsUniformIfPresent(name, values)
                }
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException("GLSL 编译失败：${error.message}", error)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            resolutionUniform[0] = inputWidth.toFloat()
            resolutionUniform[1] = inputHeight.toFloat()
            glProgram.setFloatsUniformIfPresent("uResolution", resolutionUniform)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                timeUniform[0] = presentationTimeUs / 1_000_000f
                glProgram.setFloatsUniformIfPresent("uTime", timeUniform)
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException("GLSL 绘制失败：${error.message}", error)
            }
        }

        override fun release() {
            super.release()
            runCatching { glProgram.delete() }
        }

        companion object {
            private const val VERTEX_SHADER_100 = """
                #version 100
                attribute vec4 aFramePosition;
                varying vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
                }
            """

            private const val VERTEX_SHADER_300 = """
                #version 300 es
                in vec4 aFramePosition;
                out vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
                }
            """
        }
    }

    /**
     * Linear PCM fade-in & fade-out audio processor supporting both PCM-16 and PCM-Float,
     * with a zero-loop pass-through fast path outside fade windows and safe tail-byte retention.
     */
    private class FadeAudioProcessor(
        private val fadeInMs: Long,
        private val fadeOutMs: Long = 0L,
        private val totalDurationMs: Long = -1L,
    ) : BaseAudioProcessor() {
        private var totalFadeInFrames: Long = 0L
        private var totalFrames: Long = -1L
        private var totalFadeOutFrames: Long = 0L
        private var fadeOutStartFrame: Long = Long.MAX_VALUE
        private var processedFrames: Long = 0L
        private var bytesPerSample: Int = 2
        private var frameBytes: Int = 2
        private var pendingTail: ByteArray = ByteArray(0)
        private var pendingTailSize: Int = 0

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            val isSupported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            val hasFadeIn = fadeInMs > 0L
            val hasFadeOut = fadeOutMs > 0L && totalDurationMs > 0L
            if (!isSupported || (!hasFadeIn && !hasFadeOut)) {
                return AudioProcessor.AudioFormat.NOT_SET
            }
            bytesPerSample = if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) 4 else 2
            val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
            frameBytes = channels * bytesPerSample
            totalFadeInFrames = if (hasFadeIn) (inputAudioFormat.sampleRate.toLong() * fadeInMs) / 1000L else 0L
            totalFrames = if (totalDurationMs > 0L) (inputAudioFormat.sampleRate.toLong() * totalDurationMs) / 1000L else -1L
            totalFadeOutFrames = if (hasFadeOut && totalFrames > 0L) {
                ((inputAudioFormat.sampleRate.toLong() * fadeOutMs) / 1000L).coerceAtMost(totalFrames)
            } else {
                0L
            }
            fadeOutStartFrame = if (totalFadeOutFrames > 0L) {
                (totalFrames - totalFadeOutFrames).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            processedFrames = 0L
            pendingTail = ByteArray(frameBytes)
            pendingTailSize = 0
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining == 0) return

            val totalAvailable = pendingTailSize + remaining
            val fullFrames = totalAvailable / frameBytes
            if (fullFrames == 0) {
                inputBuffer.get(pendingTail, pendingTailSize, remaining)
                pendingTailSize += remaining
                return
            }

            val outputBytes = fullFrames * frameBytes
            val inFadeWindow = processedFrames < totalFadeInFrames ||
                (totalFadeOutFrames > 0L && processedFrames + fullFrames.toLong() > fadeOutStartFrame)

            // Zero-loop pass-through fast path when outside both fade-in and fade-out windows.
            if (!inFadeWindow && pendingTailSize == 0) {
                val out = replaceOutputBuffer(outputBytes)
                val origLimit = inputBuffer.limit()
                val startPos = inputBuffer.position()
                inputBuffer.limit(startPos + outputBytes)
                out.put(inputBuffer)
                inputBuffer.limit(origLimit)
                val leftover = remaining - outputBytes
                if (leftover > 0) {
                    inputBuffer.get(pendingTail, 0, leftover)
                    pendingTailSize = leftover
                }
                processedFrames += fullFrames.toLong()
                out.flip()
                return
            }

            val out = replaceOutputBuffer(outputBytes)
            val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
            val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT

            // First, complete any partial frame carried over from the previous buffer.
            if (pendingTailSize > 0) {
                val needed = frameBytes - pendingTailSize
                inputBuffer.get(pendingTail, pendingTailSize, needed)
                pendingTailSize = 0
                val factor = computeFadeFactor(processedFrames)
                val singleFrame = ByteBuffer.wrap(pendingTail).order(inputBuffer.order())
                writeScaledFrame(singleFrame, 0, out, channels, isFloat, factor)
                processedFrames++
            }

            var offset = inputBuffer.position()
            val limit = inputBuffer.limit()
            while (offset + frameBytes <= limit) {
                val factor = computeFadeFactor(processedFrames)
                writeScaledFrame(inputBuffer, offset, out, channels, isFloat, factor)
                offset += frameBytes
                processedFrames++
            }
            inputBuffer.position(offset)

            // Preserve any non-frame-aligned trailing bytes for the next call.
            val leftover = limit - offset
            if (leftover > 0) {
                inputBuffer.get(pendingTail, 0, leftover)
                pendingTailSize = leftover
            }
            out.flip()
        }

        private fun computeFadeFactor(frameIndex: Long): Float {
            val inFactor = if (frameIndex < totalFadeInFrames && totalFadeInFrames > 0L) {
                frameIndex.toFloat() / totalFadeInFrames.toFloat()
            } else {
                1f
            }
            val outFactor = if (totalFadeOutFrames > 0L && frameIndex >= fadeOutStartFrame) {
                (totalFrames - frameIndex).coerceAtLeast(0L).toFloat() / totalFadeOutFrames.toFloat()
            } else {
                1f
            }
            return (inFactor * outFactor).coerceIn(0f, 1f)
        }

        private fun writeScaledFrame(
            src: ByteBuffer,
            offset: Int,
            out: ByteBuffer,
            channels: Int,
            isFloat: Boolean,
            factor: Float,
        ) {
            if (isFloat) {
                for (ch in 0 until channels) {
                    val sample = src.getFloat(offset + ch * 4)
                    out.putFloat((sample * factor).coerceIn(-1f, 1f))
                }
            } else {
                for (ch in 0 until channels) {
                    val sample = src.getShort(offset + ch * 2)
                    val scaled = (sample * factor).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                    out.putShort(scaled)
                }
            }
        }

        override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
            processedFrames = 0L
            pendingTailSize = 0
        }

        override fun onReset() {
            processedFrames = 0L
            pendingTailSize = 0
        }
    }
}
