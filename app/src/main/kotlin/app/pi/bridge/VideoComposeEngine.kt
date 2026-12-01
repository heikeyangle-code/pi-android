package app.pi.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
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
import java.nio.ByteBuffer
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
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
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hardware video editing & GPU effects engine powered by Jetpack Media3 Transformer (1.11.1).
 *
 * Accepts a declarative JSON timeline:
 *  - `clips`: ordered video/image clips with trim, leading gap (`gapMs`), speed (`speed` +
 *    `maintainPitch`), still-image duration, rotation/scale/crop, built-in color effects
 *    (`contrast`, `hue`, `saturation`, `lightness`, `grayscale`, `invert`), and custom
 *    OpenGL ES fragment shaders (`glsl: { fragment, uniforms }`).
 *  - `audioTracks`: optional BGM / voiceover tracks with `gapMs`, trim, loop, and gain.
 *  - `overlays`: static or time-ranged (`startMs`/`endMs`) text or image overlays on GPU.
 *  - `output`: resolution/layout (`Presentation`), bitrate, codec MIME, transmux, HDR mode,
 *    and optional Gallery export.
 */
@OptIn(UnstableApi::class)
object VideoComposeEngine {

    private val mainHandler = Handler(Looper.getMainLooper())

    fun startCompose(context: Context, spec: JSONObject): JSONObject {
        val clipsJson = spec.optJSONArray("clips")
        if (clipsJson == null || clipsJson.length() == 0) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "video_compose 需要至少 1 个 clips 片段。"),
            )
        }
        val outputSpec = spec.optJSONObject("output") ?: JSONObject()
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            outputSpec.optString("path").takeIf { it.isNotBlank() },
            "compose_${System.currentTimeMillis()}.mp4",
        )
        if (outFile.exists()) outFile.delete()

        val composition = buildComposition(context, spec, clipsJson, outputSpec)
        val transformerBuilder = Transformer.Builder(context.applicationContext)
        val videoMime = normalizeVideoMime(outputSpec.optString("videoMime"))
        if (videoMime != null) transformerBuilder.setVideoMimeType(videoMime)
        val audioMime = normalizeAudioMime(outputSpec.optString("audioMime"))
        if (audioMime != null) transformerBuilder.setAudioMimeType(audioMime)

        val bitrate = outputSpec.optInt("bitrate", 0)
        if (bitrate > 0) {
            val videoSettings = VideoEncoderSettings.Builder()
                .setBitrate(bitrate.coerceIn(200_000, 80_000_000))
                .build()
            val encoderFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                .setRequestedVideoEncoderSettings(videoSettings)
                .build()
            transformerBuilder.setEncoderFactory(encoderFactory)
        }

        val saveToGallery = outputSpec.optBoolean("saveToGallery", false)
        val album = outputSpec.optString("album").takeIf { it.isNotBlank() }

        val job = MediaJobManager.create("video_compose")
        job.updateProgress(0, "preparing")

        mainHandler.post {
            if (job.isCancelled) return@post
            var progressRunnable: Runnable? = null
            val transformer = transformerBuilder
                .addListener(
                    object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            progressRunnable?.let { mainHandler.removeCallbacks(it) }
                            val result = JSONObject().apply {
                                put("path", MediaPathResolver.toGuestPath(context, outFile))
                                put("hostPath", outFile.absolutePath)
                                put("bytes", outFile.length())
                                put("durationMs", exportResult.durationMs)
                                put("width", exportResult.width)
                                put("height", exportResult.height)
                                put("videoFrameCount", exportResult.videoFrameCount)
                                exportResult.videoEncoderName?.let { put("videoEncoder", it) }
                                exportResult.audioEncoderName?.let { put("audioEncoder", it) }
                            }
                            if (saveToGallery) {
                                runCatching {
                                    val saved = MediaLibraryEngine.saveToGallery(
                                        context = context,
                                        sourcePath = outFile.absolutePath,
                                        displayName = outFile.name,
                                        album = album,
                                    )
                                    result.put("gallery", saved)
                                }.onFailure { err ->
                                    result.put("galleryError", err.message ?: "save failed")
                                }
                            }
                            job.complete(result)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            progressRunnable?.let { mainHandler.removeCallbacks(it) }
                            val detail = buildString {
                                append(exportException.errorCodeName)
                                exportException.message?.let { append(": ").append(it) }
                            }
                            job.fail(detail)
                        }
                    },
                )
                .build()

            job.setCancelHook {
                mainHandler.post {
                    progressRunnable?.let { mainHandler.removeCallbacks(it) }
                    runCatching { transformer.cancel() }
                }
            }

            try {
                job.updateProgress(1, "encoding")
                transformer.start(composition, outFile.absolutePath)
                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        if (job.isCancelled || job.finishedAtMs != null) return
                        val state = runCatching { transformer.getProgress(holder) }
                            .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            job.updateProgress(holder.progress, "encoding")
                        }
                        mainHandler.postDelayed(this, 250L)
                    }
                }
                progressRunnable = poll
                mainHandler.postDelayed(poll, 250L)
            } catch (error: Exception) {
                job.fail("Transformer 启动失败：${error.message}")
            }
        }

        return job.toJson()
    }

    private fun buildComposition(
        context: Context,
        spec: JSONObject,
        clipsJson: JSONArray,
        outputSpec: JSONObject,
    ): Composition {
        val primarySeqBuilder = EditedMediaItemSequence.Builder(emptyList())
        for (i in 0 until clipsJson.length()) {
            val clip = clipsJson.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i] 必须是对象。"))
            val gapMs = clip.optLong("gapMs", 0L)
            if (gapMs > 0L) primarySeqBuilder.addGap(gapMs * 1000L)
            primarySeqBuilder.addItem(buildClip(context, clip))
        }

        val sequences = ArrayList<EditedMediaItemSequence>()
        sequences.add(primarySeqBuilder.build())

        val audioTracks = spec.optJSONArray("audioTracks")
        if (audioTracks != null) {
            for (i in 0 until audioTracks.length()) {
                val track = audioTracks.optJSONObject(i) ?: continue
                val source = track.optString("source").trim()
                if (source.isEmpty()) continue
                val uri = MediaPathResolver.resolveInputUri(context, source)
                val itemBuilder = MediaItem.Builder().setUri(uri)
                val startMs = track.optLong("startMs", -1L)
                val endMs = track.optLong("endMs", -1L)
                if (startMs >= 0L || endMs > 0L) {
                    val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                        if (startMs >= 0L) setStartPositionMs(startMs)
                        if (endMs > 0L) setEndPositionMs(endMs)
                    }.build()
                    itemBuilder.setClippingConfiguration(clipCfg)
                }
                val audioProcessors = ArrayList<AudioProcessor>()
                if (track.has("gain")) {
                    val gain = track.optDouble("gain", 1.0).toFloat().coerceIn(0f, 4f)
                    val mixer = ChannelMixingAudioProcessor()
                    mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 2).scaleBy(gain))
                    mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(gain))
                    audioProcessors.add(mixer)
                }
                val trackFadeIn = track.optLong("fadeInMs", 0L)
                if (trackFadeIn > 0L) audioProcessors.add(FadeInAudioProcessor(trackFadeIn))
                val edited = EditedMediaItem.Builder(itemBuilder.build())
                    .setRemoveVideo(true)
                    .setEffects(Effects(audioProcessors, emptyList()))
                    .build()
                val seqBuilder = EditedMediaItemSequence.Builder(emptyList())
                val gapMs = track.optLong("gapMs", 0L)
                if (gapMs > 0L) seqBuilder.addGap(gapMs * 1000L)
                seqBuilder.addItem(edited)
                if (track.optBoolean("loop", false)) {
                    seqBuilder.setIsLooping(true)
                }
                sequences.add(seqBuilder.build())
            }
        }

        // Optional secondary video tracks for multi-track PiP / split-screen via VideoCompositorSettings.
        val trackOverlayMap = LinkedHashMap<Int, OverlaySettings>()
        val extraVideoTracks = spec.optJSONArray("videoTracks")
        if (extraVideoTracks != null) {
            for (i in 0 until extraVideoTracks.length()) {
                val track = extraVideoTracks.optJSONObject(i) ?: continue
                val trackClips = track.optJSONArray("clips")
                val trackSeqBuilder = EditedMediaItemSequence.Builder(emptyList())
                val trackGapMs = track.optLong("gapMs", 0L)
                if (trackGapMs > 0L) trackSeqBuilder.addGap(trackGapMs * 1000L)
                if (trackClips != null && trackClips.length() > 0) {
                    for (j in 0 until trackClips.length()) {
                        val c = trackClips.optJSONObject(j) ?: continue
                        val g = c.optLong("gapMs", 0L)
                        if (g > 0L) trackSeqBuilder.addGap(g * 1000L)
                        trackSeqBuilder.addItem(buildClip(context, c))
                    }
                } else if (track.optString("source").isNotBlank()) {
                    trackSeqBuilder.addItem(buildClip(context, track))
                } else {
                    continue
                }
                if (track.optBoolean("loop", false)) trackSeqBuilder.setIsLooping(true)
                val inputId = sequences.size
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
        buildPresentation(outputSpec)?.let { compositionVideoEffects.add(it) }
        val outputFps = outputSpec.optDouble("frameRate", 0.0).toFloat()
        if (outputFps > 0f) {
            compositionVideoEffects.add(FrameDropEffect.createDefaultFrameDropEffect(outputFps.coerceIn(1f, 120f)))
        }
        buildOverlayEffect(context, spec.optJSONArray("overlays"))?.let { compositionVideoEffects.add(it) }
        spec.optJSONObject("glsl")?.let { glsl ->
            compositionVideoEffects.add(parseGlslEffect(glsl))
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
        if (outputSpec.optBoolean("transmuxVideo", false)) compBuilder.setTransmuxVideo(true)
        if (outputSpec.optBoolean("transmuxAudio", false)) compBuilder.setTransmuxAudio(true)
        val hdrMode = when (outputSpec.optString("hdrMode").trim().lowercase()) {
            "tone_map_sdr", "sdr" -> Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            else -> Composition.HDR_MODE_KEEP_HDR
        }
        compBuilder.setHdrMode(hdrMode)
        return compBuilder.build()
    }

    private fun buildClip(context: Context, clip: JSONObject): EditedMediaItem {
        val source = clip.optString("source").trim()
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val itemBuilder = MediaItem.Builder().setUri(uri)

        val startMs = clip.optLong("startMs", -1L)
        val endMs = clip.optLong("endMs", -1L)
        if (startMs >= 0L || endMs > 0L) {
            val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                if (startMs >= 0L) setStartPositionMs(startMs)
                if (endMs > 0L) setEndPositionMs(endMs)
            }.build()
            itemBuilder.setClippingConfiguration(clipCfg)
        }

        val videoEffects = ArrayList<Effect>()
        val audioProcessors = ArrayList<AudioProcessor>()

        // Crop: [left, right, bottom, top] in normalized device coordinates (-1..1)
        clip.optJSONArray("crop")?.let { c ->
            if (c.length() == 4) {
                videoEffects.add(
                    Crop(
                        c.optDouble(0, -1.0).toFloat(),
                        c.optDouble(1, 1.0).toFloat(),
                        c.optDouble(2, -1.0).toFloat(),
                        c.optDouble(3, 1.0).toFloat(),
                    ),
                )
            }
        }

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

        if (clip.has("contrast")) {
            val contrast = clip.optDouble("contrast", 0.0).toFloat().coerceIn(-1f, 1f)
            if (contrast != 0f) videoEffects.add(Contrast(contrast))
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

        if (clip.has("gain")) {
            val gain = clip.optDouble("gain", 1.0).toFloat().coerceIn(0f, 4f)
            val mixer = ChannelMixingAudioProcessor()
            mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 2).scaleBy(gain))
            mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(gain))
            audioProcessors.add(mixer)
        }
        val clipFadeIn = clip.optLong("fadeInMs", 0L)
        if (clipFadeIn > 0L) audioProcessors.add(FadeInAudioProcessor(clipFadeIn))

        val editedBuilder = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveAudio(clip.optBoolean("removeAudio", false))
            .setRemoveVideo(clip.optBoolean("removeVideo", false))
            .setFlattenForSlowMotion(clip.optBoolean("flattenForSlowMotion", false))
            .setEffects(Effects(audioProcessors, videoEffects))

        val speed = clip.optDouble("speed", 1.0).toFloat()
        if (speed > 0f && speed != 1f) {
            val clampedSpeed = speed.coerceIn(0.1f, 16f)
            val maintainPitch = clip.optBoolean("maintainPitch", true)
            val provider = object : SpeedProvider {
                override fun getSpeed(timeUs: Long): Float = clampedSpeed
                override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
            }
            editedBuilder.setSpeed(SpeedParameters(provider, maintainPitch))
        }

        val durationMs = clip.optLong("durationMs", -1L)
        if (durationMs > 0L) {
            editedBuilder.setDurationUs(durationMs * 1000L)
        }
        val frameRate = clip.optInt("frameRate", -1)
        if (frameRate > 0) {
            editedBuilder.setFrameRate(frameRate.coerceIn(1, 120))
        }
        return editedBuilder.build()
    }

    private fun buildPresentation(outputSpec: JSONObject): Presentation? {
        val width = outputSpec.optInt("width", 0)
        val height = outputSpec.optInt("height", 0)
        if (width <= 0 && height <= 0) return null
        val layout = when (outputSpec.optString("layout").trim().lowercase()) {
            "crop", "scale_to_fit_with_crop" -> Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
            "stretch", "stretch_to_fit" -> Presentation.LAYOUT_STRETCH_TO_FIT
            else -> Presentation.LAYOUT_SCALE_TO_FIT
        }
        return if (width > 0 && height > 0) {
            Presentation.createForWidthAndHeight(width, height, layout)
        } else {
            Presentation.createForHeight(height.coerceAtLeast(16))
        }
    }

    private fun buildOverlayEffect(context: Context, overlaysJson: JSONArray?): OverlayEffect? {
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

            val startUs = if (spec.has("startMs")) spec.optLong("startMs", 0L).coerceAtLeast(0L) * 1000L else -1L
            val endUs = if (spec.has("endMs")) spec.optLong("endMs", -1L) * 1000L else -1L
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
        private val uniforms: Map<String, FloatArray>,
    ) : BaseGlShaderProgram(useHdr, 1) {

        private val glProgram: GlProgram
        private var frameWidth = 0
        private var frameHeight = 0

        init {
            try {
                glProgram = GlProgram(VERTEX_SHADER, fragmentShader)
                glProgram.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    4,
                )
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException("GLSL 编译失败：${error.message}", error)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            frameWidth = inputWidth
            frameHeight = inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setFloatsUniformIfPresent("uTime", floatArrayOf(presentationTimeUs / 1_000_000f))
                glProgram.setFloatsUniformIfPresent("uResolution", floatArrayOf(frameWidth.toFloat(), frameHeight.toFloat()))
                for ((name, values) in uniforms) {
                    glProgram.setFloatsUniformIfPresent(name, values)
                }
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
            private const val VERTEX_SHADER = """
                #version 100
                attribute vec4 aFramePosition;
                varying vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
                }
            """
        }
    }

    /** Linear PCM-16 fade-in processor for smooth clip and BGM entry. */
    private class FadeInAudioProcessor(private val fadeInMs: Long) : BaseAudioProcessor() {
        private var totalFadeFrames: Long = 0L
        private var processedFrames: Long = 0L

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || fadeInMs <= 0L) {
                return AudioProcessor.AudioFormat.NOT_SET
            }
            totalFadeFrames = (inputAudioFormat.sampleRate.toLong() * fadeInMs) / 1000L
            processedFrames = 0L
            return inputAudioFormat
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
                val factor = if (processedFrames < totalFadeFrames && totalFadeFrames > 0L) {
                    processedFrames.toFloat() / totalFadeFrames.toFloat()
                } else {
                    1f
                }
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
}
