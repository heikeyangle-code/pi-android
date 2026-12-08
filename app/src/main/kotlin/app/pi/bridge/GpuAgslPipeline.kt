package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation as Media3Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import app.pi.PiActivityTracker
import app.pi.bridge.media.CompositionProjectStore
import app.pi.bridge.media.StudioEffectsEngine
import app.pi.bridge.media.StudioWorkflowTools
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import app.pi.bridge.GpuRenderEngine.AgslUniform
import app.pi.bridge.GpuRenderEngine.AgslPassSpec
import app.pi.bridge.GpuRenderEngine.ShaderTextOverlaySpec
import app.pi.bridge.GpuRenderEngine.ConfiguredEncoder
import app.pi.bridge.GpuRenderEngine.EncodeResult
import app.pi.bridge.GpuRenderEngine.InputVideoProbe
import app.pi.bridge.GpuRenderEngine.ConfiguredAgslShader
import app.pi.bridge.GpuRenderEngine.CompiledAgslPipeline
import app.pi.bridge.GpuRenderEngine.WebFrameCaptureSpec
import app.pi.bridge.GpuRenderEngine.WebHostCallbacks
import app.pi.bridge.GpuRenderEngine.WebRenderTarget
import app.pi.bridge.GpuRenderEngine.WebMsgBridge
import app.pi.bridge.GpuRenderEngine.OffscreenWebHost

internal fun GpuRenderEngine.parseDprParam(context: Context, spec: JSONObject, defaultDpr: Double = 1.0): Double {
    if (!spec.has("dpr") || spec.isNull("dpr")) return defaultDpr
    val raw = spec.opt("dpr")
    if (raw is String) {
        val clean = raw.trim().lowercase()
        if (clean == "device" || clean == "auto" || clean == "native") {
            return AgslHelper.normalizeDpr(context.resources.displayMetrics.density.toDouble())
        }
        val parsed = clean.toDoubleOrNull()
        if (parsed != null) return AgslHelper.normalizeDpr(parsed)
        return defaultDpr
    }
    return AgslHelper.normalizeDpr(spec.optDouble("dpr", defaultDpr))
}

internal fun GpuRenderEngine.parseLongArrayParam(spec: JSONObject, vararg keys: String): List<Long> {
    for (k in keys) {
        val arr = spec.optJSONArray(k) ?: continue
        val list = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optLong(i, -1L)
            if (v >= 0L) list.add(v)
        }
        if (list.isNotEmpty()) return list.distinct().take(32)
    }
    return emptyList()
}

@RequiresApi(Build.VERSION_CODES.Q)
internal fun GpuRenderEngine.toAndroidBlendMode(mode: StudioEffectsEngine.BlendModeType): BlendMode = when (mode) {
    StudioEffectsEngine.BlendModeType.NORMAL -> BlendMode.SRC_OVER
    StudioEffectsEngine.BlendModeType.SCREEN -> BlendMode.SCREEN
    StudioEffectsEngine.BlendModeType.MULTIPLY -> BlendMode.MULTIPLY
    StudioEffectsEngine.BlendModeType.OVERLAY -> BlendMode.OVERLAY
    StudioEffectsEngine.BlendModeType.ADD -> BlendMode.PLUS
    StudioEffectsEngine.BlendModeType.SOFT_LIGHT -> BlendMode.SOFT_LIGHT
    StudioEffectsEngine.BlendModeType.LIGHTEN -> BlendMode.LIGHTEN
    StudioEffectsEngine.BlendModeType.DARKEN -> BlendMode.DARKEN
}

internal fun GpuRenderEngine.parsePresetFromShaderSpec(spec: JSONObject): StudioEffectsEngine.ShaderPresetConfig? {
    if (!spec.has("preset") || spec.isNull("preset")) return null
    val raw = spec.opt("preset")
    val mergedObj = when (raw) {
        is JSONObject -> JSONObject(raw.toString())
        is String -> {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.equals("none", true)) return null
            JSONObject().put("preset", clean)
        }
        else -> return null
    }
    val paramsObj = spec.optJSONObject("presetParams") ?: spec.optJSONObject("params")
    if (paramsObj != null && !mergedObj.has("params")) {
        mergedObj.put("params", paramsObj)
    }
    val topBlend = optStr(spec, "blendMode")
    if (topBlend.isNotEmpty() && !mergedObj.has("blendMode")) {
        mergedObj.put("blendMode", topBlend)
    }
    if (spec.has("opacity") && !spec.isNull("opacity") && !mergedObj.has("opacity")) {
        mergedObj.put("opacity", spec.optDouble("opacity", 1.0))
    }
    return StudioEffectsEngine.parsePresetConfig(mergedObj, "preset")
}

internal fun GpuRenderEngine.probeVideoBasics(context: Context, uri: Uri): InputVideoProbe {
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(context, uri)
        val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rot = ((mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0) % 360 + 360) % 360
        val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 3000L
        val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        val dw = if (rot == 90 || rot == 270) h else w
        val dh = if (rot == 90 || rot == 270) w else h
        InputVideoProbe(
            displayWidth = alignEven(dw.coerceIn(64, 4096)),
            displayHeight = alignEven(dh.coerceIn(64, 4096)),
            durationMs = dur.coerceAtLeast(100L),
            hasAudio = hasAudio,
        )
    } finally {
        runCatching { mmr.release() }
    }
}

/**
 * Zero-copy hardware Media3 `Transformer` pass for `shader_render({ inputVideo, preset | glsl, blendMode, opacity })`.
 * Runs on ALL API 28+ devices (no Android 13 AGSL requirement) and preserves original audio natively.
 */
internal fun GpuRenderEngine.runInputVideoMedia3ShaderJob(
    context: Context,
    spec: JSONObject,
    inputVideo: String,
    presetCfg: StudioEffectsEngine.ShaderPresetConfig?,
    glsl: String,
    extraWarnings: List<String> = emptyList(),
): JSONObject {
    val inputUri = MediaPathResolver.resolveInputUri(context, inputVideo)
    val probe = probeVideoBasics(context, inputUri)
    val explicitW = if (spec.has("width") && !spec.isNull("width")) alignEven(spec.optInt("width", probe.displayWidth).coerceIn(64, 4096)) else null
    val explicitH = if (spec.has("height") && !spec.isNull("height")) alignEven(spec.optInt("height", probe.displayHeight).coerceIn(64, 4096)) else null
    val outW = explicitW ?: probe.displayWidth
    val outH = explicitH ?: probe.displayHeight
    val startOffsetMs = if (spec.has("timeSec") && !spec.isNull("timeSec")) {
        (spec.optDouble("timeSec", 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
    } else {
        0L
    }
    val explicitDurMs = if (spec.has("durationMs") && !spec.isNull("durationMs")) {
        spec.optLong("durationMs", 0L).takeIf { it > 0L }
    } else {
        null
    }
    val effectiveDurMs = when {
        explicitDurMs != null && probe.durationMs > startOffsetMs ->
            minOf(explicitDurMs, probe.durationMs - startOffsetMs).coerceAtLeast(100L)
        explicitDurMs != null -> explicitDurMs
        probe.durationMs > startOffsetMs -> (probe.durationMs - startOffsetMs).coerceAtLeast(100L)
        else -> probe.durationMs
    }
    val bitrate = spec.optInt("bitrate", VideoComposeEngine.computeDefaultVideoBitrate(outW, outH, 30f)).coerceIn(500_000, 80_000_000)
    val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(1, 60)
    val videoMime = resolveCodecMime(optStr(spec, "codec"))
    val muteAudio = spec.optBoolean("muteAudio", false)
    val saveToGallery = spec.optBoolean("saveToGallery", false)
    val album = optStr(spec, "album").takeIf { it.isNotEmpty() }
    val sampleTimes = parseLongArrayParam(spec, "sampleFrames", "previewTimesMs")
    val inlineImage = spec.optBoolean("inlineImage", false)
    val audioSpec = (spec.opt("audio")?.takeIf { it !== JSONObject.NULL }
        ?: spec.opt("audioTrack")?.takeIf { it !== JSONObject.NULL })?.also {
        VideoComposeEngine.validateAudioMuxSpec(context, it)
    }

    val floatUniforms = LinkedHashMap<String, FloatArray>()
    val intUniforms = LinkedHashMap<String, IntArray>()
    val parseWarnings = ArrayList<String>(extraWarnings)
    for ((k, u) in parseUniforms(spec.optJSONObject("uniforms"), parseWarnings)) {
        when (u) {
            is AgslUniform.FloatValues -> floatUniforms[k] = u.values
            is AgslUniform.IntValues -> intUniforms[k] = u.values
            is AgslUniform.ColorValue -> floatUniforms[k] = floatArrayOf(
                Color.red(u.argb) / 255f,
                Color.green(u.argb) / 255f,
                Color.blue(u.argb) / 255f,
                Color.alpha(u.argb) / 255f,
            )
        }
    }

    val outFile = MediaPathResolver.resolveOutputFile(
        context,
        optStr(spec, "outputPath").takeIf { it.isNotEmpty() },
        "shader_vid_${System.currentTimeMillis()}.mp4",
    )
    val capturedCwd = MediaPathResolver.currentRequestCwd()
    val job = MediaJobManager.create("shader_render")
    job.updateProgress(0, "media3_gl_pass")

    videoPool.execute {
        if (job.isCancelled) return@execute
        val rawVideoFile = if (audioSpec != null) File(outFile.parentFile, ".tmp_shader_m3_${outFile.name}") else outFile
        videoEncodeSemaphore.acquire()
        try {
            if (job.isCancelled) return@execute
            MediaPathResolver.withRequestCwd(context, capturedCwd) {
                val videoEffects = ArrayList<Effect>()
                if (explicitW != null || explicitH != null) {
                    videoEffects.add(
                        Media3Presentation.createForWidthAndHeight(
                            outW,
                            outH,
                            Media3Presentation.LAYOUT_SCALE_TO_FIT,
                        ),
                    )
                }
                if (presetCfg != null) {
                    videoEffects.add(StudioEffectsEngine.BlendPresetGlEffect(presetCfg))
                }
                if (glsl.isNotEmpty()) {
                    videoEffects.add(VideoComposeEngine.CustomGlslEffect(glsl, floatUniforms, intUniforms))
                }

                val mediaItemBuilder = MediaItem.Builder().setUri(inputUri)
                if (startOffsetMs > 0L || explicitDurMs != null) {
                    val clipBuilder = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startOffsetMs)
                    if (explicitDurMs != null) {
                        clipBuilder.setEndPositionMs(startOffsetMs + effectiveDurMs)
                    }
                    mediaItemBuilder.setClippingConfiguration(clipBuilder.build())
                }
                val item = EditedMediaItem.Builder(mediaItemBuilder.build())
                    .setRemoveAudio(muteAudio || audioSpec != null)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
                val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(item).build()))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()

                val encFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                    .setEnableFallback(true)
                    .setEnableCodecDbLite(false)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(bitrate)
                            .setiFrameIntervalSeconds(iFrameIntervalSec.toFloat())
                            .build(),
                    )
                    .build()

                val latch = CountDownLatch(1)
                val errRef = AtomicReference<Throwable?>(null)
                val resRef = AtomicReference<ExportResult?>(null)
                val transformerRef = AtomicReference<Transformer?>(null)

                job.setCancelHook {
                    shaderTransformerHandler.post {
                        transformerRef.getAndSet(null)?.let { runCatching { it.cancel() } }
                        latch.countDown()
                    }
                }

                shaderTransformerHandler.post {
                    try {
                        val tb = Transformer.Builder(context.applicationContext)
                            .setLooper(shaderTransformerThread.looper)
                            .setVideoMimeType(videoMime)
                            .setEncoderFactory(encFactory)
                            .setMaxDelayBetweenMuxerSamplesMs(30_000L)
                        if (outH > outW) tb.setPortraitEncodingEnabled(true)
                        val transformer = tb.addListener(
                            object : Transformer.Listener {
                                override fun onCompleted(c: Composition, r: ExportResult) {
                                    resRef.set(r)
                                    latch.countDown()
                                }
                                override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                                    errRef.set(e)
                                    latch.countDown()
                                }
                            },
                        ).build()
                        transformerRef.set(transformer)
                        transformer.start(comp, rawVideoFile.absolutePath)
                    } catch (err: Throwable) {
                        errRef.set(err)
                        latch.countDown()
                    }
                }

                if (!latch.await(600L, TimeUnit.SECONDS)) {
                    shaderTransformerHandler.post {
                        transformerRef.getAndSet(null)?.let { runCatching { it.cancel() } }
                    }
                    throw RuntimeException("视频着色器渲染超时（600s）")
                }
                errRef.get()?.let { throw it }
                if (job.isCancelled) return@withRequestCwd

                if (audioSpec != null) {
                    job.updateProgress(92, "muxing_audio")
                    VideoComposeEngine.muxAudioIntoRenderedVideo(
                        context = context,
                        rawVideoFile = rawVideoFile,
                        audioSpecRaw = audioSpec,
                        videoDurationMs = effectiveDurMs,
                        outFile = outFile,
                        job = job,
                    )
                }
                val exportResult = resRef.get()
                val resultDurMs = exportResult?.durationMs?.takeIf { it > 0L } ?: effectiveDurMs
                val result = JSONObject().apply {
                    put("mode", "video")
                    put("backend", "media3_gl_pass")
                    if (presetCfg != null) {
                        put("preset", presetCfg.preset.wire)
                        put("blendMode", presetCfg.blendMode.wire)
                        put("opacity", presetCfg.opacity.toDouble())
                    }
                    put("codec", exportResult?.videoMimeType ?: videoMime)
                    put("path", MediaPathResolver.toGuestPath(context, outFile))
                    put("hostPath", outFile.absolutePath)
                    put("width", exportResult?.width?.takeIf { it > 0 } ?: outW)
                    put("height", exportResult?.height?.takeIf { it > 0 } ?: outH)
                    put("durationMs", resultDurMs)
                    put("hasAudio", !muteAudio && (probe.hasAudio || audioSpec != null))
                    put("bytes", outFile.length())
                    if (parseWarnings.isNotEmpty()) put("warnings", JSONArray(parseWarnings))
                }
                if (sampleTimes.isNotEmpty() || inlineImage) {
                    val times = if (sampleTimes.isNotEmpty()) sampleTimes else listOf((resultDurMs / 2L).coerceAtLeast(0L))
                    val sampled = StudioWorkflowTools.extractSampleAndVerifyFrames(
                        context = context,
                        videoFile = outFile,
                        timestampsMs = times,
                        buildStrip = times.size >= 3,
                        maxWidth = 720,
                    )
                    result.put("sampleFrames", sampled)
                    sampled.optJSONArray("frames")?.optJSONObject(0)?.optString("path")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { result.put("previewImagePath", it) }
                }
                if (saveToGallery) {
                    runCatching {
                        result.put("gallery", MediaLibraryEngine.saveToGallery(context, outFile.absolutePath, outFile.name, album))
                    }.onFailure { result.put("galleryError", it.message ?: "save failed") }
                }
                if (!job.isCancelled) job.complete(result)
            }
        } catch (error: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            val diag = CompositionProjectStore.classifyThrowable(error)
            job.fail("视频着色器渲染失败：${diag.message}", diag.toJson())
        } finally {
            videoEncodeSemaphore.release()
            if (rawVideoFile !== outFile) runCatching { if (rawVideoFile.exists()) rawVideoFile.delete() }
        }
    }
    return job.toJson()
}

internal fun GpuRenderEngine.startShaderRenderImpl(context: Context, spec: JSONObject): JSONObject {
    val inputVideo = optStr(spec, "inputVideo")
    val glsl = optStr(spec, "glsl")
    val rawAgsl = optStr(spec, "agsl")
    val presetCfg = parsePresetFromShaderSpec(spec)
    val rawMode = optStr(spec, "mode").lowercase()
    val hasOverlays = (spec.optJSONArray("overlays")?.length() ?: 0) > 0 || (spec.optJSONArray("texts")?.length() ?: 0) > 0
    val hasPasses = (spec.optJSONArray("passes")?.length() ?: 0) > 0
    val hasBlur = spec.optDouble("blurRadius", 0.0) > 0.0
    val needsAgslPipeline = hasOverlays || hasPasses || hasBlur

    // Fast zero-copy hardware Media3 GL pass for `inputVideo` + `preset` / `glsl` (works on ALL API 28+ devices!)
    // When overlays/passes/blurRadius are requested with preset (no custom GLSL) on API 33+, fall through to AGSL so nothing is silently dropped.
    if (inputVideo.isNotEmpty() && rawAgsl.isEmpty() && (presetCfg != null || glsl.isNotEmpty()) && rawMode != "image") {
        if (!needsAgslPipeline || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || glsl.isNotEmpty()) {
            val extraWarnings = if (needsAgslPipeline) {
                listOf("inputVideo 的 Media3 GLES 直通模式不支持 overlays/passes/blurRadius；请改用 Android 13+ AGSL 路径或 video_compose 叠加层。")
            } else {
                emptyList()
            }
            return runInputVideoMedia3ShaderJob(context, spec, inputVideo, presetCfg, glsl, extraWarnings)
        }
    }

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        throw DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.UNSUPPORTED,
                reason = "AGSL RuntimeShader 需要 Android 13（API 33）及以上版本，当前为 API ${Build.VERSION.SDK_INT}。",
                hint = "在 Android 12 及以下请改用 inputVideo + preset/glsl（硬件 Media3 直通）或 video_compose / web_render。",
            ),
        )
    }

    val passesJson = spec.optJSONArray("passes")
    val hasShorthandInputImage = optStr(spec, "inputImage").isNotEmpty() || inputVideo.isNotEmpty()
    val inputImagePaths = parsePathMap(spec, singleKey = "inputImage", singleUniform = "uInput", mapKey = "inputImages")
    val inputBufferPaths = parsePathMap(spec, singleKey = null, singleUniform = "", mapKey = "inputBuffers")
    val agslFromPreset = rawAgsl.isEmpty() && presetCfg != null
    val agsl = if (agslFromPreset && presetCfg != null) {
        StudioEffectsEngine.buildStandaloneAgslForPreset(
            cfg = presetCfg,
            hasInputImage = inputImagePaths.isNotEmpty() || inputVideo.isNotEmpty(),
        )
    } else {
        rawAgsl
    }

    val explicitW = spec.has("width") && !spec.isNull("width")
    val explicitH = spec.has("height") && !spec.isNull("height")
    val explicitDur = spec.has("durationMs") && !spec.isNull("durationMs")
    val videoProbe = if (inputVideo.isNotEmpty()) {
        probeVideoBasics(context, MediaPathResolver.resolveInputUri(context, inputVideo))
    } else {
        null
    }
    val imageProbe: Pair<Int, Int>? = if (videoProbe == null) {
        val firstImgPath = inputImagePaths["uInput"] ?: inputImagePaths.values.firstOrNull()
        if (!firstImgPath.isNullOrBlank()) {
            runCatching {
                val uri = MediaPathResolver.resolveInputUri(context, firstImgPath)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val stream = if (uri.scheme == "file") {
                    File(requireNotNull(uri.path)).inputStream()
                } else {
                    context.contentResolver.openInputStream(uri)
                }
                stream?.use { BitmapFactory.decodeStream(it, null, opts) }
                if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
            }.getOrNull()
        } else {
            null
        }
    } else {
        null
    }
    val srcW = videoProbe?.displayWidth ?: imageProbe?.first
    val srcH = videoProbe?.displayHeight ?: imageProbe?.second
    val (resolvedW, resolvedH) = when {
        explicitW && explicitH -> spec.optInt("width", 1080) to spec.optInt("height", 1920)
        explicitW && srcW != null && srcH != null && srcW > 0 -> {
            val w = spec.optInt("width", srcW).coerceIn(64, 4096)
            w to ((w.toDouble() * srcH.toDouble()) / srcW.toDouble()).roundToInt().coerceIn(64, 4096)
        }
        explicitH && srcW != null && srcH != null && srcH > 0 -> {
            val h = spec.optInt("height", srcH).coerceIn(64, 4096)
            ((h.toDouble() * srcW.toDouble()) / srcH.toDouble()).roundToInt().coerceIn(64, 4096) to h
        }
        explicitW -> spec.optInt("width", 1080) to 1920
        explicitH -> 1080 to spec.optInt("height", 1920)
        srcW != null && srcH != null -> srcW to srcH
        else -> 1080 to 1920
    }
    val width = alignEven(resolvedW).coerceIn(64, 4096)
    val height = alignEven(resolvedH).coerceIn(64, 4096)
    val textOverlays = parseShaderTextOverlays(context, spec, width)

    if (agsl.isEmpty() && (passesJson == null || passesJson.length() == 0) && inputImagePaths.isEmpty() && inputVideo.isEmpty() && textOverlays.isEmpty()) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "shader_render 需要提供 preset、agsl、glsl、passes、inputImage/inputImages、inputVideo 或 overlays 之一。"),
        )
    }

    val rawFormat = optStr(spec, "format").lowercase()
    val previewTimesMs = parseLongArrayParam(spec, "previewTimesMs", "sampleFrames")
    val inlineImage = spec.optBoolean("inlineImage", false)
    val mode = if (rawMode.isEmpty()) {
        when {
            inputVideo.isNotEmpty() && previewTimesMs.isEmpty() && rawFormat !in setOf("png", "jpg", "jpeg", "webp") -> "video"
            rawFormat == "mp4" -> "video"
            else -> "image"
        }
    } else {
        rawMode
    }
    if (mode != "image" && mode != "video") {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "shader_render 不支持的 mode：$mode（仅支持 image、video）。"),
        )
    }

    val format = rawFormat.ifEmpty { if (mode == "video") "mp4" else "png" }
    val fps = spec.optInt("fps", 30).coerceIn(1, 120)
    val durationMs = (if (explicitDur) spec.optLong("durationMs", 3000L) else (videoProbe?.durationMs ?: 3000L))
        .coerceIn(100L, 1_800_000L)
    val timeSec = spec.optDouble("timeSec", 0.0).toFloat().let { if (it.isNaN() || it.isInfinite()) 0f else it }
    val bitrate = spec.optInt("bitrate", VideoComposeEngine.computeDefaultVideoBitrate(width, height, fps.toFloat())).coerceIn(500_000, 80_000_000)
    val bitrateMode = parseBitrateMode(optStr(spec, "bitrateMode"))
    val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(0, 60)
    val videoMime = resolveCodecMime(optStr(spec, "codec"))
    val tileMode = parseTileMode(optStr(spec, "tileMode").ifEmpty { "clamp" })
    val fitMode = parseFitMode(optStr(spec, "fitMode").ifEmpty { if (agslFromPreset || inputVideo.isNotEmpty()) "cover" else "raw" })
    val opaque = spec.optBoolean("opaque", mode == "video" || format == "jpg" || format == "jpeg")
    val blurRadius = spec.optDouble("blurRadius", 0.0).toFloat().coerceIn(0f, 120f)
    val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
    val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
    val muteAudio = spec.optBoolean("muteAudio", false)

    // Blend custom AGSL over inputImage / inputVideo via official Android Skia BlendMode when requested.
    val explicitBlendMode = optStr(spec, "blendMode").takeIf { it.isNotEmpty() }
        ?.let { StudioEffectsEngine.parseBlendMode(it) }
        ?: StudioEffectsEngine.BlendModeType.NORMAL
    val explicitOpacity = spec.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f)
    val blendOverBase = !agslFromPreset && (explicitBlendMode != StudioEffectsEngine.BlendModeType.NORMAL || explicitOpacity < 0.999f)

    val parseWarnings = ArrayList<String>()
    val uniforms = parseUniforms(spec.optJSONObject("uniforms"), parseWarnings)

    val extraPasses = ArrayList<AgslPassSpec>()
    if (passesJson != null) {
        for (i in 0 until passesJson.length()) {
            val p = passesJson.optJSONObject(i) ?: continue
            extraPasses.add(
                AgslPassSpec(
                    agsl = optStr(p, "agsl").takeIf { it.isNotEmpty() },
                    uniforms = parseUniforms(p.optJSONObject("uniforms"), parseWarnings),
                    inputImagePaths = parsePathMap(p, singleKey = "inputImage", singleUniform = "uInput", mapKey = "inputImages"),
                    inputBufferPaths = parsePathMap(p, singleKey = null, singleUniform = "", mapKey = "inputBuffers"),
                    hasShorthandInputImage = optStr(p, "inputImage").isNotEmpty(),
                    blurRadius = p.optDouble("blurRadius", 0.0).toFloat().coerceIn(0f, 120f),
                    inputShaderName = optStr(p, "inputShaderName").ifEmpty { "uPrev" },
                ),
            )
        }
    }

    val saveToGallery = spec.optBoolean("saveToGallery", false)
    val album = optStr(spec, "album").takeIf { it.isNotEmpty() }

    val audioSpec = if (mode == "video") {
        val explicitAudio = spec.opt("audio")?.takeIf { it !== JSONObject.NULL }
            ?: spec.opt("audioTrack")?.takeIf { it !== JSONObject.NULL }
        if (explicitAudio != null) {
            VideoComposeEngine.validateAudioMuxSpec(context, explicitAudio)
            explicitAudio
        } else if (inputVideo.isNotEmpty() && !muteAudio && videoProbe?.hasAudio == true) {
            JSONObject().put("source", inputVideo).put("loop", false)
        } else {
            null
        }
    } else {
        null
    }

    val defaultExt = resolveOutputExtension(mode, format)
    val outFile = MediaPathResolver.resolveOutputFile(
        context,
        optStr(spec, "outputPath").takeIf { it.isNotEmpty() },
        "shader_${System.currentTimeMillis()}.$defaultExt",
    )
    val capturedCwd = MediaPathResolver.currentRequestCwd()

    val job = MediaJobManager.create("shader_render")
    job.updateProgress(0, "compiling_agsl")

    val pool = if (mode == "video") videoPool else lightPool
    pool.execute {
        if (job.isCancelled) return@execute
        val decodedBitmaps = ArrayList<Bitmap>()
        val inputBitmaps = LinkedHashMap<String, Bitmap>()
        val inputBufferBitmaps = LinkedHashMap<String, Bitmap>()
        val passInputBitmaps = ArrayList<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>()
        try {
            MediaPathResolver.withRequestCwd(context, capturedCwd) {
                val decodeMaxSide = maxOf(width, height).coerceAtLeast(2048)
                fun decodeTracked(path: String): Bitmap {
                    val bmp = MediaPathResolver.decodeBitmap(context, path, maxSide = decodeMaxSide)
                    decodedBitmaps.add(bmp)
                    return bmp
                }
                for ((uName, path) in inputImagePaths) {
                    if (job.isCancelled) return@withRequestCwd
                    inputBitmaps[uName] = decodeTracked(path)
                }
                if (inputVideo.isNotEmpty() && mode == "image" && !inputBitmaps.containsKey("uInput")) {
                    val vUri = MediaPathResolver.resolveInputUri(context, inputVideo)
                    FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(vUri))
                        .setSeekParameters(SeekParameters.EXACT)
                        .build().use { extractor ->
                            val frame = extractor.getFrame((timeSec * 1000f).toLong().coerceAtLeast(0L))
                                .get(15L, TimeUnit.SECONDS)
                            val copy = frame.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            decodedBitmaps.add(copy)
                            inputBitmaps["uInput"] = copy
                        }
                }
                for ((uName, path) in inputBufferPaths) {
                    if (job.isCancelled) return@withRequestCwd
                    inputBufferBitmaps[uName] = decodeTracked(path)
                }
                for (p in extraPasses) {
                    val pImgs = LinkedHashMap<String, Bitmap>()
                    val pBufs = LinkedHashMap<String, Bitmap>()
                    // Inherit top-level uInput into passes[] when not overridden so passes[].agsl behaves consistently with top-level agsl.
                    inputBitmaps["uInput"]?.let { pImgs["uInput"] = it }
                    for ((uName, path) in p.inputImagePaths) {
                        if (job.isCancelled) return@withRequestCwd
                        pImgs[uName] = decodeTracked(path)
                    }
                    for ((uName, path) in p.inputBufferPaths) {
                        if (job.isCancelled) return@withRequestCwd
                        pBufs[uName] = decodeTracked(path)
                    }
                    passInputBitmaps.add(pImgs to pBufs)
                }
                if (job.isCancelled) return@withRequestCwd

                val rawVideoFile = if (mode == "video" && audioSpec != null) {
                    File(outFile.parentFile, ".tmp_shader_${outFile.name}")
                } else {
                    outFile
                }
                val warnings = ArrayList<String>(parseWarnings)
                val result = if (mode == "video") {
                    try {
                        val rawRes = if (inputVideo.isNotEmpty()) {
                            renderAgslInputVideo(
                                context = context,
                                inputVideoUri = MediaPathResolver.resolveInputUri(context, inputVideo),
                                baseAgsl = agsl.ifEmpty { null },
                                width = width,
                                height = height,
                                durationMs = durationMs,
                                startTimeSec = timeSec,
                                fps = fps,
                                bitrate = bitrate,
                                bitrateMode = bitrateMode,
                                iFrameIntervalSec = iFrameIntervalSec,
                                videoMime = videoMime,
                                tileMode = tileMode,
                                fitMode = fitMode,
                                blurRadius = blurRadius,
                                blendMode = explicitBlendMode,
                                blendOpacity = explicitOpacity,
                                blendOverBase = blendOverBase,
                                uniforms = uniforms,
                                inputBitmaps = inputBitmaps,
                                inputBufferBitmaps = inputBufferBitmaps,
                                extraPasses = extraPasses,
                                passInputBitmaps = passInputBitmaps,
                                textOverlays = textOverlays,
                                warnings = warnings,
                                outFile = rawVideoFile,
                                job = job,
                            )
                        } else {
                            renderAgslVideo(
                                context = context,
                                baseAgsl = agsl.ifEmpty { null },
                                hasShorthandInputImage = hasShorthandInputImage,
                                width = width,
                                height = height,
                                durationMs = durationMs,
                                startTimeSec = timeSec,
                                fps = fps,
                                bitrate = bitrate,
                                bitrateMode = bitrateMode,
                                iFrameIntervalSec = iFrameIntervalSec,
                                videoMime = videoMime,
                                tileMode = tileMode,
                                fitMode = fitMode,
                                blurRadius = blurRadius,
                                blendMode = explicitBlendMode,
                                blendOpacity = explicitOpacity,
                                blendOverBase = blendOverBase,
                                uniforms = uniforms,
                                inputBitmaps = inputBitmaps,
                                inputBufferBitmaps = inputBufferBitmaps,
                                extraPasses = extraPasses,
                                passInputBitmaps = passInputBitmaps,
                                textOverlays = textOverlays,
                                warnings = warnings,
                                outFile = rawVideoFile,
                                job = job,
                            )
                        }
                        if (audioSpec != null && !job.isCancelled) {
                            job.updateProgress(96, "muxing_audio")
                            VideoComposeEngine.muxAudioIntoRenderedVideo(
                                context = context,
                                rawVideoFile = rawVideoFile,
                                audioSpecRaw = audioSpec,
                                videoDurationMs = durationMs,
                                outFile = outFile,
                                job = job,
                            )
                            rawRes.put("path", MediaPathResolver.toGuestPath(context, outFile))
                            rawRes.put("hostPath", outFile.absolutePath)
                            rawRes.put("bytes", outFile.length())
                            rawRes.put("hasAudio", true)
                        }
                        if (!job.isCancelled && (previewTimesMs.isNotEmpty() || inlineImage) && outFile.isFile) {
                            val times = if (previewTimesMs.isNotEmpty()) previewTimesMs else listOf((durationMs / 2L).coerceAtLeast(0L))
                            val sampled = StudioWorkflowTools.extractSampleAndVerifyFrames(
                                context = context,
                                videoFile = outFile,
                                timestampsMs = times,
                                buildStrip = times.size >= 3,
                                maxWidth = 720,
                            )
                            rawRes.put("sampleFrames", sampled)
                            sampled.optJSONArray("frames")?.optJSONObject(0)?.optString("path")
                                ?.takeIf { it.isNotBlank() }
                                ?.let { rawRes.put("previewImagePath", it) }
                        }
                        rawRes
                    } finally {
                        if (rawVideoFile !== outFile) runCatching { if (rawVideoFile.exists()) rawVideoFile.delete() }
                    }
                } else if (previewTimesMs.isNotEmpty()) {
                    renderAgslPreviewBatch(
                        context = context,
                        baseAgsl = agsl.ifEmpty { null },
                        hasShorthandInputImage = hasShorthandInputImage,
                        width = width,
                        height = height,
                        previewTimesMs = previewTimesMs,
                        tileMode = tileMode,
                        fitMode = fitMode,
                        opaque = opaque,
                        blurRadius = blurRadius,
                        blendMode = explicitBlendMode,
                        blendOpacity = explicitOpacity,
                        blendOverBase = blendOverBase,
                        uniforms = uniforms,
                        inputBitmaps = inputBitmaps,
                        inputBufferBitmaps = inputBufferBitmaps,
                        extraPasses = extraPasses,
                        passInputBitmaps = passInputBitmaps,
                        textOverlays = textOverlays,
                        warnings = warnings,
                        outFile = outFile,
                        imageFormat = format,
                        quality = quality,
                        job = job,
                    )
                } else {
                    renderAgslImage(
                        context = context,
                        baseAgsl = agsl.ifEmpty { null },
                        hasShorthandInputImage = hasShorthandInputImage,
                        width = width,
                        height = height,
                        timeSec = timeSec,
                        tileMode = tileMode,
                        fitMode = fitMode,
                        opaque = opaque,
                        blurRadius = blurRadius,
                        blendMode = explicitBlendMode,
                        blendOpacity = explicitOpacity,
                        blendOverBase = blendOverBase,
                        uniforms = uniforms,
                        inputBitmaps = inputBitmaps,
                        inputBufferBitmaps = inputBufferBitmaps,
                        extraPasses = extraPasses,
                        passInputBitmaps = passInputBitmaps,
                        textOverlays = textOverlays,
                        warnings = warnings,
                        outFile = outFile,
                        imageFormat = format,
                        quality = quality,
                        job = job,
                    )
                }
                if (!job.isCancelled) {
                    if (presetCfg != null) {
                        result.put("preset", presetCfg.preset.wire)
                        result.put("blendMode", presetCfg.blendMode.wire)
                    }
                    if (warnings.isNotEmpty()) {
                        result.put("warnings", JSONArray(warnings.distinct()))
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
                } else {
                    runCatching { if (outFile.exists()) outFile.delete() }
                }
            }
        } catch (error: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            val cleanErr = AgslHelper.sanitizeRuntimeError(error.message ?: error.javaClass.simpleName, agsl.ifEmpty { null })
            job.fail("AGSL 渲染失败：$cleanErr")
        } finally {
            decodedBitmaps.forEach { bmp -> runCatching { if (!bmp.isRecycled) bmp.recycle() } }
        }
    }
    return job.toJson()
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.configureAgslShader(
    agsl: String,
    hasShorthandInputImage: Boolean,
    width: Int,
    height: Int,
    timeSec: Float,
    tileMode: Shader.TileMode,
    fitMode: String,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    warnings: MutableList<String>,
): ConfiguredAgslShader {
    val prepared = AgslHelper.prepareSource(
        rawAgsl = agsl,
        suppliedInputShaders = inputBitmaps.keys,
        hasShorthandInputImage = hasShorthandInputImage,
    )
    val decl = prepared.declarations
    val shader = try {
        RuntimeShader(prepared.source)
    } catch (err: Throwable) {
        throw IllegalArgumentException(
            AgslHelper.sanitizeRuntimeError(err.message ?: err.javaClass.simpleName, agsl),
            err,
        )
    }

    if (decl.hasUResolution) {
        runCatching { shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
    }
    if (decl.hasUTime) {
        runCatching { shader.setFloatUniform("uTime", timeSec) }
    }

    // Remap shorthand `inputImage` ("uInput") cleanly if the shader declared a single custom uniform shader name.
    val effectiveInputBitmaps = LinkedHashMap<String, Bitmap>()
    for ((name, bmp) in inputBitmaps) {
        val targetName = if (name == "uInput" && prepared.remappedSingleInputName != null) {
            prepared.remappedSingleInputName
        } else {
            name
        }
        effectiveInputBitmaps[targetName] = bmp
    }

    val boundShaders = ArrayList<Pair<String, Bitmap>>()
    for ((name, bmp) in effectiveInputBitmaps) {
        // Check declared uniforms BEFORE calling AOSP JNI setInputShader to avoid Android 13–15
        // hwui/jni/Shader.cpp `%s` heap-garbage corruption ("unable to find shader named Р\u0013B|").
        if (name !in decl.shaderUniforms) {
            val declaredHint = if (decl.shaderUniforms.isEmpty()) {
                "当前着色器未声明任何 `uniform shader`（请在 AGSL 顶部添加 `uniform shader $name;` 并用 `$name.eval(coord)` 采样）"
            } else {
                "当前着色器声明的 `uniform shader` 为：${decl.shaderUniforms.joinToString(", ")}"
            }
            warnings.add("inputShader '$name' 未在 AGSL 中声明，已跳过绑定（$declaredHint）。")
            continue
        }
        val bmpShader = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
        runCatching { shader.setInputShader(name, bmpShader) }.onSuccess {
            boundShaders.add(name to bmp)
        }.onFailure { err ->
            warnings.add("inputShader '$name' 绑定失败：${AgslHelper.sanitizeRuntimeError(err.message, agsl, name)}")
        }
        val sizeName = "${name}Size"
        if (sizeName in decl.allUniforms) {
            runCatching { shader.setFloatUniform(sizeName, bmp.width.toFloat(), bmp.height.toFloat()) }
        }
    }

    val boundBuffers = ArrayList<Pair<String, Bitmap>>()
    for ((name, bmp) in inputBufferBitmaps) {
        if (name !in decl.shaderUniforms) {
            warnings.add("inputBuffer '$name' 未在 AGSL 中声明 `uniform shader $name;`，已跳过绑定。")
            continue
        }
        val bmpShader = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
        runCatching { shader.setInputBuffer(name, bmpShader) }.onSuccess {
            boundBuffers.add(name to bmp)
        }.onFailure { err ->
            warnings.add("inputBuffer '$name' 绑定失败：${AgslHelper.sanitizeRuntimeError(err.message, agsl, name)}")
        }
        val sizeName = "${name}Size"
        if (sizeName in decl.allUniforms) {
            runCatching { shader.setFloatUniform(sizeName, bmp.width.toFloat(), bmp.height.toFloat()) }
        }
    }

    for ((name, uniform) in uniforms) {
        if (name !in decl.allUniforms) {
            warnings.add("uniform '$name' 未在 AGSL 中声明，已跳过绑定。")
            continue
        }
        bindAgslUniform(shader, name, uniform, decl, agsl, warnings)
    }
    return ConfiguredAgslShader(
        shader = shader,
        hasUResolution = decl.hasUResolution,
        hasUTime = decl.hasUTime,
        boundInputShaders = boundShaders,
        boundInputBuffers = boundBuffers,
        declarations = decl,
    )
}

internal fun GpuRenderEngine.buildFittedBitmapShader(
    bmp: Bitmap,
    dstW: Int,
    dstH: Int,
    tileMode: Shader.TileMode,
    fitMode: String,
): BitmapShader {
    val shader = BitmapShader(bmp, tileMode, tileMode)
    if (fitMode == "raw" || bmp.width <= 0 || bmp.height <= 0) return shader
    val sx = dstW.toFloat() / bmp.width.toFloat()
    val sy = dstH.toFloat() / bmp.height.toFloat()
    val m = Matrix()
    when (fitMode) {
        "stretch" -> m.setScale(sx, sy)
        "cover" -> {
            val s = maxOf(sx, sy)
            val dx = (dstW - bmp.width * s) * 0.5f
            val dy = (dstH - bmp.height * s) * 0.5f
            m.setScale(s, s)
            m.postTranslate(dx, dy)
        }
        "contain" -> {
            val s = minOf(sx, sy)
            val dx = (dstW - bmp.width * s) * 0.5f
            val dy = (dstH - bmp.height * s) * 0.5f
            m.setScale(s, s)
            m.postTranslate(dx, dy)
        }
    }
    shader.setLocalMatrix(m)
    return shader
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.bindAgslUniform(
    shader: RuntimeShader,
    name: String,
    uniform: AgslUniform,
    decl: AgslHelper.AgslDeclarations,
    agsl: String,
    warnings: MutableList<String>,
) {
    when (uniform) {
        is AgslUniform.ColorValue -> {
            val r = Color.red(uniform.argb) / 255f
            val g = Color.green(uniform.argb) / 255f
            val b = Color.blue(uniform.argb) / 255f
            val a = Color.alpha(uniform.argb) / 255f
            if (name in decl.colorUniforms) {
                val colorRes = runCatching { shader.setColorUniform(name, uniform.argb) }
                if (colorRes.isFailure) {
                    val f4 = runCatching { shader.setFloatUniform(name, r, g, b, a) }
                    if (f4.isFailure) {
                        val f3 = runCatching { shader.setFloatUniform(name, r, g, b) }
                        if (f3.isFailure) {
                            val err = colorRes.exceptionOrNull() ?: f4.exceptionOrNull() ?: f3.exceptionOrNull()
                            warnings.add("uniform '$name' 颜色绑定失败：${AgslHelper.sanitizeRuntimeError(err?.message, agsl, name)}")
                        }
                    }
                }
            } else {
                // Plain `uniform float4/half4/float3/half3` without `layout(color)`:
                // try float APIs FIRST so Android RuntimeShader never logs/throws on setColorUniform,
                // then fall back to setColorUniform in case the shader used a non-standard qualifier layout.
                val f4 = runCatching { shader.setFloatUniform(name, r, g, b, a) }
                if (f4.isFailure) {
                    val f3 = runCatching { shader.setFloatUniform(name, r, g, b) }
                    if (f3.isFailure) {
                        val colorRes = runCatching { shader.setColorUniform(name, uniform.argb) }
                        if (colorRes.isFailure) {
                            warnings.add(
                                "uniform '$name' 颜色绑定失败：请使用 `layout(color) uniform half4 $name;` 或 `uniform float4 $name;`。",
                            )
                        }
                    }
                }
            }
        }
        is AgslUniform.IntValues -> {
            val vals = uniform.values
            val intResult = runCatching {
                when (vals.size) {
                    1 -> shader.setIntUniform(name, vals[0])
                    2 -> shader.setIntUniform(name, vals[0], vals[1])
                    3 -> shader.setIntUniform(name, vals[0], vals[1], vals[2])
                    4 -> shader.setIntUniform(name, vals[0], vals[1], vals[2], vals[3])
                    else -> shader.setIntUniform(name, vals)
                }
            }
            if (intResult.isFailure) {
                val floatVals = FloatArray(vals.size) { idx -> vals[idx].toFloat() }
                val isColorVec = vals.size == 3 || vals.size == 4
                val colorFirst = if (name in decl.colorUniforms && isColorVec) {
                    runCatching {
                        val alpha = if (vals.size >= 4) floatVals[3] else 1f
                        shader.setColorUniform(name, Color.valueOf(floatVals[0], floatVals[1], floatVals[2], alpha))
                    }
                } else {
                    null
                }
                if (colorFirst == null || colorFirst.isFailure) {
                    val floatResult = setFloatUniformValues(shader, name, floatVals)
                    if (floatResult.isFailure) {
                        val colorFallback = if (isColorVec && colorFirst == null) {
                            runCatching {
                                val alpha = if (vals.size >= 4) floatVals[3] else 1f
                                shader.setColorUniform(name, Color.valueOf(floatVals[0], floatVals[1], floatVals[2], alpha))
                            }
                        } else {
                            null
                        }
                        if (colorFallback == null || colorFallback.isFailure) {
                            val err = intResult.exceptionOrNull() ?: floatResult.exceptionOrNull()
                            warnings.add("uniform '$name' 绑定失败：${AgslHelper.sanitizeRuntimeError(err?.message, agsl, name)}")
                        }
                    }
                }
            }
        }
        is AgslUniform.FloatValues -> {
            val vals = uniform.values
            val isColorVec = vals.size == 3 || vals.size == 4
            if (name in decl.colorUniforms && isColorVec) {
                val colorRes = runCatching {
                    val alpha = if (vals.size >= 4) vals[3] else 1f
                    shader.setColorUniform(name, Color.valueOf(vals[0], vals[1], vals[2], alpha))
                }
                if (colorRes.isFailure) {
                    val floatResult = setFloatUniformValues(shader, name, vals)
                    if (floatResult.isFailure) {
                        val err = colorRes.exceptionOrNull() ?: floatResult.exceptionOrNull()
                        warnings.add("uniform '$name' 绑定失败：${AgslHelper.sanitizeRuntimeError(err?.message, agsl, name)}")
                    }
                }
            } else {
                val floatResult = setFloatUniformValues(shader, name, vals)
                if (floatResult.isFailure) {
                    val colorFallback = if (isColorVec) {
                        runCatching {
                            val alpha = if (vals.size >= 4) vals[3] else 1f
                            shader.setColorUniform(name, Color.valueOf(vals[0], vals[1], vals[2], alpha))
                        }
                    } else {
                        null
                    }
                    if (colorFallback == null || colorFallback.isFailure) {
                        val err = floatResult.exceptionOrNull() ?: colorFallback?.exceptionOrNull()
                        warnings.add("uniform '$name' 绑定失败：${AgslHelper.sanitizeRuntimeError(err?.message, agsl, name)}")
                    }
                }
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.setFloatUniformValues(shader: RuntimeShader, name: String, values: FloatArray): Result<Unit> =
    runCatching {
        when (values.size) {
            1 -> shader.setFloatUniform(name, values[0])
            2 -> shader.setFloatUniform(name, values[0], values[1])
            3 -> shader.setFloatUniform(name, values[0], values[1], values[2])
            4 -> shader.setFloatUniform(name, values[0], values[1], values[2], values[3])
            else -> shader.setFloatUniform(name, values)
        }
    }

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.compileAgslPipeline(
    baseAgsl: String?,
    hasShorthandInputImage: Boolean,
    width: Int,
    height: Int,
    timeSec: Float,
    tileMode: Shader.TileMode,
    fitMode: String,
    blurRadius: Float,
    blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
    blendOpacity: Float = 1.0f,
    blendOverBase: Boolean = false,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    extraPasses: List<AgslPassSpec>,
    passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
    textOverlays: List<ShaderTextOverlaySpec>,
    warnings: MutableList<String>,
): CompiledAgslPipeline {
    val baseShader = baseAgsl?.let {
        configureAgslShader(
            agsl = it,
            hasShorthandInputImage = hasShorthandInputImage,
            width = width,
            height = height,
            timeSec = timeSec,
            tileMode = tileMode,
            fitMode = fitMode,
            uniforms = uniforms,
            inputBitmaps = inputBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            warnings = warnings,
        )
    }
    val postPasses = ArrayList<CompiledAgslPipeline.CompiledPostPass>(extraPasses.size)
    for (i in extraPasses.indices) {
        val p = extraPasses[i]
        val (pImgs, pBufs) = passInputBitmaps[i]
        val pShader = p.agsl?.let {
            configureAgslShader(
                agsl = it,
                hasShorthandInputImage = p.hasShorthandInputImage,
                width = width,
                height = height,
                timeSec = timeSec,
                tileMode = tileMode,
                fitMode = fitMode,
                uniforms = p.uniforms,
                inputBitmaps = pImgs,
                inputBufferBitmaps = pBufs,
                warnings = warnings,
            )
        }
        postPasses.add(
            CompiledAgslPipeline.CompiledPostPass(
                shader = pShader,
                inputShaderName = p.inputShaderName,
                blurRadius = p.blurRadius,
            ),
        )
    }
    return CompiledAgslPipeline(
        baseShader = baseShader,
        baseInputBitmap = inputBitmaps["uInput"] ?: inputBitmaps.values.firstOrNull(),
        baseBlurRadius = blurRadius,
        tileMode = tileMode,
        fitMode = fitMode,
        blendMode = blendMode,
        blendOpacity = blendOpacity,
        blendOverBase = blendOverBase,
        postPasses = postPasses,
        textOverlays = textOverlays,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.renderAgslImage(
    context: Context,
    baseAgsl: String?,
    hasShorthandInputImage: Boolean,
    width: Int,
    height: Int,
    timeSec: Float,
    tileMode: Shader.TileMode,
    fitMode: String,
    opaque: Boolean,
    blurRadius: Float,
    blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
    blendOpacity: Float = 1.0f,
    blendOverBase: Boolean = false,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    extraPasses: List<AgslPassSpec>,
    passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
    textOverlays: List<ShaderTextOverlaySpec>,
    warnings: MutableList<String>,
    outFile: File,
    imageFormat: String,
    quality: Int,
    job: MediaJobManager.JobHandle,
): JSONObject {
    job.updateProgress(25, "gpu_draw")
    val pipeline = compileAgslPipeline(
        baseAgsl = baseAgsl,
        hasShorthandInputImage = hasShorthandInputImage,
        width = width,
        height = height,
        timeSec = timeSec,
        tileMode = tileMode,
        fitMode = fitMode,
        blurRadius = blurRadius,
        blendMode = blendMode,
        blendOpacity = blendOpacity,
        blendOverBase = blendOverBase,
        uniforms = uniforms,
        inputBitmaps = inputBitmaps,
        inputBufferBitmaps = inputBufferBitmaps,
        extraPasses = extraPasses,
        passInputBitmaps = passInputBitmaps,
        textOverlays = textOverlays,
        warnings = warnings,
    )
    val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    val renderer = HardwareRenderer()
    val node = RenderNode("pi-agsl-frame")
    try {
        renderer.setOpaque(opaque)
        pipeline.recordToNode(node, width, height, opaque, timeMs = (timeSec * 1000f).toLong().coerceAtLeast(0L))
        renderer.setSurface(imageReader.surface)
        renderer.setContentRoot(node)
        val syncResult = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        if (syncResult != HardwareRenderer.SYNC_OK && syncResult != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
            throw IllegalStateException("HardwareRenderer syncAndDraw 失败，状态码：$syncResult")
        }

        if (job.isCancelled) return JSONObject()

        val image = imageReader.acquireLatestImage()
            ?: throw IllegalStateException("HardwareRenderer 未产出帧。")
        val bmp = try {
            imageToBitmap(image, width, height)
        } finally {
            image.close()
        }
        try {
            job.updateProgress(80, "saving")
            writeCompressedBitmap(bmp, outFile, imageFormat, quality)
        } finally {
            bmp.recycle()
        }
    } finally {
        pipeline.dispose()
        runCatching { node.discardDisplayList() }
        runCatching { renderer.setSurface(null) }
        runCatching { renderer.destroy() }
        runCatching { imageReader.close() }
    }

    return JSONObject().apply {
        put("mode", "image")
        put("format", normalizeImageFormat(imageFormat))
        put("opaque", opaque)
        put("passes", 1 + extraPasses.size)
        if (textOverlays.isNotEmpty()) put("overlayCount", textOverlays.size)
        put("path", MediaPathResolver.toGuestPath(context, outFile))
        put("hostPath", outFile.absolutePath)
        put("width", width)
        put("height", height)
        put("bytes", outFile.length())
    }
}

/**
 * Multi-timestamp batch preview (`previewTimesMs: [0, 1000, 2000]`): compiles the AGSL pipeline
 * ONCE and captures every requested timestamp through the same `HardwareRenderer` + `ImageReader`.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.renderAgslPreviewBatch(
    context: Context,
    baseAgsl: String?,
    hasShorthandInputImage: Boolean,
    width: Int,
    height: Int,
    previewTimesMs: List<Long>,
    tileMode: Shader.TileMode,
    fitMode: String,
    opaque: Boolean,
    blurRadius: Float,
    blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
    blendOpacity: Float = 1.0f,
    blendOverBase: Boolean = false,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    extraPasses: List<AgslPassSpec>,
    passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
    textOverlays: List<ShaderTextOverlaySpec>,
    warnings: MutableList<String>,
    outFile: File,
    imageFormat: String,
    quality: Int,
    job: MediaJobManager.JobHandle,
): JSONObject {
    val firstTimeSec = (previewTimesMs.firstOrNull() ?: 0L) / 1000f
    val pipeline = compileAgslPipeline(
        baseAgsl = baseAgsl,
        hasShorthandInputImage = hasShorthandInputImage,
        width = width,
        height = height,
        timeSec = firstTimeSec,
        tileMode = tileMode,
        fitMode = fitMode,
        blurRadius = blurRadius,
        blendMode = blendMode,
        blendOpacity = blendOpacity,
        blendOverBase = blendOverBase,
        uniforms = uniforms,
        inputBitmaps = inputBitmaps,
        inputBufferBitmaps = inputBufferBitmaps,
        extraPasses = extraPasses,
        passInputBitmaps = passInputBitmaps,
        textOverlays = textOverlays,
        warnings = warnings,
    )
    val outDir = outFile.parentFile ?: context.cacheDir
    val stem = outFile.nameWithoutExtension.ifBlank { "shader_preview" }
    val ext = resolveOutputExtension("image", imageFormat)
    val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    val renderer = HardwareRenderer()
    val node = RenderNode("pi-agsl-preview-batch")
    val framesJson = JSONArray()
    try {
        renderer.setOpaque(opaque)
        renderer.setSurface(imageReader.surface)
        renderer.setContentRoot(node)
        val total = previewTimesMs.size.coerceAtLeast(1)
        for ((idx, tMs) in previewTimesMs.withIndex()) {
            if (job.isCancelled) break
            val tSec = tMs / 1000f
            pipeline.updateTimeAndResolution(tSec, width, height)
            pipeline.recordToNode(node, width, height, opaque, timeMs = tMs)
            val syncResult = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            if (syncResult != HardwareRenderer.SYNC_OK && syncResult != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
                throw IllegalStateException("HardwareRenderer syncAndDraw 失败，状态码：$syncResult")
            }
            val image = imageReader.acquireLatestImage()
                ?: throw IllegalStateException("HardwareRenderer 未产出预览帧（${tMs}ms）。")
            val bmp = try {
                imageToBitmap(image, width, height)
            } finally {
                image.close()
            }
            val frameFile = File(outDir, "${stem}_t${tMs}ms.$ext")
            try {
                writeCompressedBitmap(bmp, frameFile, imageFormat, quality)
            } finally {
                bmp.recycle()
            }
            framesJson.put(
                JSONObject().apply {
                    put("timeMs", tMs)
                    put("timeSec", tSec.toDouble())
                    put("width", width)
                    put("height", height)
                    put("path", MediaPathResolver.toGuestPath(context, frameFile))
                    put("hostPath", frameFile.absolutePath)
                    put("bytes", frameFile.length())
                },
            )
            job.updateProgress((((idx + 1) * 95) / total).coerceIn(5, 95), "preview_${idx + 1}/$total")
        }
    } finally {
        pipeline.dispose()
        runCatching { node.discardDisplayList() }
        runCatching { renderer.setSurface(null) }
        runCatching { renderer.destroy() }
        runCatching { imageReader.close() }
    }
    val firstPath = framesJson.optJSONObject(0)?.optString("path").orEmpty()
    return JSONObject().apply {
        put("mode", "preview_batch")
        put("format", normalizeImageFormat(imageFormat))
        put("count", framesJson.length())
        put("frames", framesJson)
        if (firstPath.isNotEmpty()) {
            put("path", firstPath)
            put("previewImagePath", firstPath)
        }
        put("width", width)
        put("height", height)
    }
}

/**
 * Per-frame AGSL video shader pass over `inputVideo` (Android 13+):
 * decodes source frames via official Media3 `FrameExtractor(SeekParameters.EXACT)`, binds each
 * frame to `uInput` (and optional official Skia `BlendMode` + `opacity`), and encodes via `EglSurfaceBlitter`.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.renderAgslInputVideo(
    context: Context,
    inputVideoUri: Uri,
    baseAgsl: String?,
    width: Int,
    height: Int,
    durationMs: Long,
    startTimeSec: Float,
    fps: Int,
    bitrate: Int,
    bitrateMode: Int?,
    iFrameIntervalSec: Int,
    videoMime: String,
    tileMode: Shader.TileMode,
    fitMode: String,
    blurRadius: Float,
    blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
    blendOpacity: Float = 1.0f,
    blendOverBase: Boolean = false,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    extraPasses: List<AgslPassSpec>,
    passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
    textOverlays: List<ShaderTextOverlaySpec>,
    warnings: MutableList<String>,
    outFile: File,
    job: MediaJobManager.JobHandle,
): JSONObject {
    val totalFrames = Math.round(durationMs * fps / 1000.0).toInt().coerceAtLeast(1)
    val extractor = FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(inputVideoUri))
        .setSeekParameters(SeekParameters.EXACT)
        .build()
    val seedBitmaps = LinkedHashMap<String, Bitmap>(inputBitmaps)
    val seedFrameBmp = try {
        extractor.getFrame((startTimeSec * 1000f).toLong().coerceAtLeast(0L)).get(15L, TimeUnit.SECONDS).bitmap
    } catch (err: Throwable) {
        runCatching { extractor.close() }
        throw err
    }
    if (!seedBitmaps.containsKey("uInput")) {
        seedBitmaps["uInput"] = seedFrameBmp
    }
    val pipeline = try {
        compileAgslPipeline(
            baseAgsl = baseAgsl,
            hasShorthandInputImage = true,
            width = width,
            height = height,
            timeSec = startTimeSec,
            tileMode = tileMode,
            fitMode = fitMode,
            blurRadius = blurRadius,
            blendMode = blendMode,
            blendOpacity = blendOpacity,
            blendOverBase = blendOverBase,
            uniforms = uniforms,
            inputBitmaps = seedBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            extraPasses = extraPasses,
            passInputBitmaps = passInputBitmaps,
            textOverlays = textOverlays,
            warnings = warnings,
        )
    } catch (err: Throwable) {
        runCatching { if (!seedFrameBmp.isRecycled) seedFrameBmp.recycle() }
        runCatching { extractor.close() }
        throw err
    }

    var extInput: EglSurfaceBlitter.ExternalSurfaceInput? = null
    var renderer: HardwareRenderer? = null
    var node: RenderNode? = null
    var curW = -1
    var curH = -1
    var lastDynamicBmp: Bitmap? = null

    val detachRenderer = {
        pipeline.dispose()
        runCatching { node?.discardDisplayList() }
        runCatching { renderer?.setSurface(null) }
        runCatching { renderer?.destroy() }
        node = null
        renderer = null
        extInput = null
        lastDynamicBmp?.let { prev ->
            if (prev !== seedFrameBmp && !prev.isRecycled) runCatching { prev.recycle() }
        }
        lastDynamicBmp = null
        if (!seedFrameBmp.isRecycled) runCatching { seedFrameBmp.recycle() }
    }

    val encodeResult = try {
        encodeSurfaceFrames(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            bitrateMode = bitrateMode,
            iFrameIntervalSec = iFrameIntervalSec,
            videoMime = videoMime,
            totalFrames = totalFrames,
            outFile = outFile,
            job = job,
            onBeforeBlitterRelease = detachRenderer,
        ) { blitter, _, presentationTimeUs, encWidth, encHeight ->
            if (encWidth != curW || encHeight != curH) {
                runCatching { node?.discardDisplayList() }
                runCatching { renderer?.setSurface(null) }
                runCatching { renderer?.destroy() }
                runCatching { extInput?.release() }

                curW = encWidth
                curH = encHeight
                val newInput = blitter.createExternalInputSurface(encWidth, encHeight)
                extInput = newInput
                renderer = HardwareRenderer().apply {
                    setOpaque(true)
                    setSurface(newInput.surface)
                }
                node = RenderNode("pi-agsl-input-video-frame")
                renderer!!.setContentRoot(node!!)
            }

            val activeInput = requireNotNull(extInput)
            val timeSec = startTimeSec + presentationTimeUs / 1_000_000f
            val timeMs = (startTimeSec * 1000f).toLong().coerceAtLeast(0L) + presentationTimeUs / 1000L
            val srcFrame = extractor.getFrame(timeMs).get(15L, TimeUnit.SECONDS)
            val nextBmp = srcFrame.bitmap
            val prevBmp = lastDynamicBmp
            pipeline.setDynamicInputFrame(nextBmp, encWidth, encHeight)
            if (prevBmp != null && prevBmp !== nextBmp && prevBmp !== seedFrameBmp && !prevBmp.isRecycled) {
                runCatching { prevBmp.recycle() }
            }
            lastDynamicBmp = nextBmp
            pipeline.updateTimeAndResolution(timeSec, encWidth, encHeight)
            pipeline.recordToNode(requireNotNull(node), encWidth, encHeight, opaque = true, timeMs = timeMs)
            val (prevSeq, frameLatch) = activeInput.armWaiter()
            val syncResult = requireNotNull(renderer).createRenderRequest().setWaitForPresent(true).syncAndDraw()
            if (syncResult != HardwareRenderer.SYNC_OK && syncResult != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
                throw IllegalStateException("HardwareRenderer frame sync 失败：$syncResult")
            }
            if (!activeInput.awaitFrame(prevSeq, frameLatch, 800L)) {
                throw IllegalStateException("GPU 渲染帧超时未就绪（pts=${timeMs}ms）。")
            }
            blitter.drawExternalTexture(activeInput, presentationTimeUs)
        }
    } finally {
        detachRenderer()
        runCatching { extractor.close() }
    }

    return JSONObject().apply {
        put("mode", "video")
        put("backend", "agsl_input_video")
        put("codec", encodeResult.mime)
        put("passes", 1 + extraPasses.size)
        if (blendOverBase) {
            put("blendMode", blendMode.wire)
            put("opacity", blendOpacity.toDouble())
        }
        if (textOverlays.isNotEmpty()) put("overlayCount", textOverlays.size)
        put("path", MediaPathResolver.toGuestPath(context, outFile))
        put("hostPath", outFile.absolutePath)
        put("width", encodeResult.width)
        put("height", encodeResult.height)
        put("fps", fps)
        put("durationMs", durationMs)
        put("frames", encodeResult.writtenFrames)
        put("bytes", outFile.length())
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun GpuRenderEngine.renderAgslVideo(
    context: Context,
    baseAgsl: String?,
    hasShorthandInputImage: Boolean,
    width: Int,
    height: Int,
    durationMs: Long,
    startTimeSec: Float,
    fps: Int,
    bitrate: Int,
    bitrateMode: Int?,
    iFrameIntervalSec: Int,
    videoMime: String,
    tileMode: Shader.TileMode,
    fitMode: String,
    blurRadius: Float,
    blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
    blendOpacity: Float = 1.0f,
    blendOverBase: Boolean = false,
    uniforms: Map<String, AgslUniform>,
    inputBitmaps: Map<String, Bitmap>,
    inputBufferBitmaps: Map<String, Bitmap>,
    extraPasses: List<AgslPassSpec>,
    passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
    textOverlays: List<ShaderTextOverlaySpec>,
    warnings: MutableList<String>,
    outFile: File,
    job: MediaJobManager.JobHandle,
): JSONObject {
    val totalFrames = Math.round(durationMs * fps / 1000.0).toInt().coerceAtLeast(1)
    val pipeline = compileAgslPipeline(
        baseAgsl = baseAgsl,
        hasShorthandInputImage = hasShorthandInputImage,
        width = width,
        height = height,
        timeSec = startTimeSec,
        tileMode = tileMode,
        fitMode = fitMode,
        blurRadius = blurRadius,
        blendMode = blendMode,
        blendOpacity = blendOpacity,
        blendOverBase = blendOverBase,
        uniforms = uniforms,
        inputBitmaps = inputBitmaps,
        inputBufferBitmaps = inputBufferBitmaps,
        extraPasses = extraPasses,
        passInputBitmaps = passInputBitmaps,
        textOverlays = textOverlays,
        warnings = warnings,
    )

    var extInput: EglSurfaceBlitter.ExternalSurfaceInput? = null
    var renderer: HardwareRenderer? = null
    var node: RenderNode? = null
    var curW = -1
    var curH = -1

    val detachRenderer = {
        pipeline.dispose()
        runCatching { node?.discardDisplayList() }
        runCatching { renderer?.setSurface(null) }
        runCatching { renderer?.destroy() }
        node = null
        renderer = null
        extInput = null
    }

    val encodeResult = try {
        encodeSurfaceFrames(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            bitrateMode = bitrateMode,
            iFrameIntervalSec = iFrameIntervalSec,
            videoMime = videoMime,
            totalFrames = totalFrames,
            outFile = outFile,
            job = job,
            onBeforeBlitterRelease = detachRenderer,
        ) { blitter, _, presentationTimeUs, encWidth, encHeight ->
            if (encWidth != curW || encHeight != curH) {
                runCatching { node?.discardDisplayList() }
                runCatching { renderer?.setSurface(null) }
                runCatching { renderer?.destroy() }
                runCatching { extInput?.release() }

                curW = encWidth
                curH = encHeight
                val newInput = blitter.createExternalInputSurface(encWidth, encHeight)
                extInput = newInput
                renderer = HardwareRenderer().apply {
                    setOpaque(true)
                    setSurface(newInput.surface)
                }
                node = RenderNode("pi-agsl-video-frame")
                renderer!!.setContentRoot(node!!)
            }

            val activeInput = requireNotNull(extInput)
            val timeSec = startTimeSec + presentationTimeUs / 1_000_000f
            val timeMs = presentationTimeUs / 1000L
            pipeline.updateTimeAndResolution(timeSec, encWidth, encHeight)
            pipeline.recordToNode(requireNotNull(node), encWidth, encHeight, opaque = true, timeMs = timeMs)
            val (prevSeq, frameLatch) = activeInput.armWaiter()
            val syncResult = requireNotNull(renderer).createRenderRequest().setWaitForPresent(true).syncAndDraw()
            if (syncResult != HardwareRenderer.SYNC_OK && syncResult != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
                throw IllegalStateException("HardwareRenderer frame sync 失败：$syncResult")
            }
            if (!activeInput.awaitFrame(prevSeq, frameLatch, 800L)) {
                throw IllegalStateException("GPU 渲染帧超时未就绪（pts=${timeMs}ms）。")
            }
            blitter.drawExternalTexture(activeInput, presentationTimeUs)
        }
    } finally {
        detachRenderer()
    }

    return JSONObject().apply {
        put("mode", "video")
        put("codec", encodeResult.mime)
        put("passes", 1 + extraPasses.size)
        if (textOverlays.isNotEmpty()) put("overlayCount", textOverlays.size)
        put("path", MediaPathResolver.toGuestPath(context, outFile))
        put("hostPath", outFile.absolutePath)
        put("width", encodeResult.width)
        put("height", encodeResult.height)
        put("fps", fps)
        put("durationMs", durationMs)
        put("frames", encodeResult.writtenFrames)
        put("bytes", outFile.length())
    }
}

internal fun GpuRenderEngine.parseShaderTextOverlays(
    context: Context,
    spec: JSONObject,
    canvasWidth: Int,
): List<ShaderTextOverlaySpec> {
    val arr = spec.optJSONArray("overlays") ?: spec.optJSONArray("texts") ?: return emptyList()
    val list = ArrayList<ShaderTextOverlaySpec>(arr.length())
    val defaultMaxW = (canvasWidth * 0.86f).roundToInt().coerceIn(120, 3800)
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val text = optStr(o, "text")
        if (text.isEmpty()) continue
        val typeface = VideoComposeEngine.loadOptionalTypeface(context, o, "overlays[$i]")
        val sizePx = when {
            o.has("fontSize") && !o.isNull("fontSize") -> o.optDouble("fontSize", 56.0).toFloat()
            o.has("sizePx") && !o.isNull("sizePx") -> o.optDouble("sizePx", 56.0).toFloat()
            else -> 56f
        }.coerceIn(10f, 360f)
        val fgColor = VideoComposeEngine.parseColorOrDefault(optStr(o, "color"), Color.WHITE)
        val strokeColorStr = optStr(o, "strokeColor")
        val strokeColor = strokeColorStr.takeIf { it.isNotEmpty() }?.let { VideoComposeEngine.parseColorOrDefault(it, Color.BLACK) }
        val strokeWidth = o.optDouble("strokeWidth", if (strokeColor != null) 4.0 else 0.0).toFloat().coerceIn(0f, 32f)
        val bgColor = parseOverlayBackgroundColor(o)
        val cornerRadius = o.optDouble("cornerRadius", 16.0).toFloat().coerceIn(0f, 120f)
        val paddingPx = o.optInt("paddingPx", if (bgColor != null) 20 else 0).coerceIn(0, 120)
        val maxWidthPx = o.optInt("maxWidthPx", defaultMaxW).coerceIn(80, 4096)
        val bold = if (o.has("bold") && !o.isNull("bold")) o.optBoolean("bold", false) else (typeface == null)
        val italic = o.optBoolean("italic", false)
        val letterSpacing = o.optDouble("letterSpacing", 0.0).toFloat().coerceIn(-0.2f, 1.5f)
        val lineSpacingMult = o.optDouble("lineSpacingMult", 1.15).toFloat().coerceIn(0.6f, 3.0f)

        var shadowRadius = 0f
        var shadowDx = 0f
        var shadowDy = 0f
        var shadowColor = Color.argb(180, 0, 0, 0)
        val rawShadow = o.opt("shadow")
        when (rawShadow) {
            is Boolean -> if (rawShadow) {
                shadowRadius = (sizePx * 0.14f).coerceIn(4f, 24f)
                shadowDy = (sizePx * 0.05f).coerceIn(2f, 10f)
            }
            is JSONObject -> {
                shadowRadius = rawShadow.optDouble("radius", 8.0).toFloat().coerceIn(0f, 48f)
                shadowDx = rawShadow.optDouble("dx", 0.0).toFloat().coerceIn(-40f, 40f)
                shadowDy = rawShadow.optDouble("dy", 3.0).toFloat().coerceIn(-40f, 40f)
                val sc = optStr(rawShadow, "color")
                if (sc.isNotEmpty()) shadowColor = VideoComposeEngine.parseColorOrDefault(sc, shadowColor)
            }
        }

        val align = when (optStr(o, "align").lowercase()) {
            "left", "start" -> Layout.Alignment.ALIGN_NORMAL
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val x = o.optDouble("x", 0.5).toFloat()
        val y = o.optDouble("y", 0.5).toFloat()
        val anchor = optStr(o, "anchor").lowercase().ifEmpty { "center" }
        val opacity = (if (o.has("alpha") && !o.isNull("alpha")) {
            o.optDouble("alpha", 1.0)
        } else {
            o.optDouble("opacity", 1.0)
        }).toFloat().coerceIn(0f, 1f)
        val startMs = if (o.has("startMs") && !o.isNull("startMs")) o.optLong("startMs", -1L) else -1L
        val endMs = if (o.has("endMs") && !o.isNull("endMs")) o.optLong("endMs", -1L) else -1L
        val fadeInMs = o.optLong("fadeInMs", 0L).coerceAtLeast(0L)
        val fadeOutMs = o.optLong("fadeOutMs", 0L).coerceAtLeast(0L)

        list.add(
            ShaderTextOverlaySpec(
                text = text,
                x = x,
                y = y,
                anchor = anchor,
                sizePx = sizePx,
                fgColor = fgColor,
                strokeColor = strokeColor,
                strokeWidth = strokeWidth,
                bgColor = bgColor,
                cornerRadius = cornerRadius,
                paddingPx = paddingPx,
                maxWidthPx = maxWidthPx,
                bold = bold,
                italic = italic,
                letterSpacing = letterSpacing,
                lineSpacingMult = lineSpacingMult,
                shadowRadius = shadowRadius,
                shadowDx = shadowDx,
                shadowDy = shadowDy,
                shadowColor = shadowColor,
                align = align,
                typeface = typeface,
                opacity = opacity,
                startMs = startMs,
                endMs = endMs,
                fadeInMs = fadeInMs,
                fadeOutMs = fadeOutMs,
            ),
        )
    }
    return list
}

internal fun GpuRenderEngine.parseOverlayBackgroundColor(o: JSONObject): Int? {
    val raw = optStr(o, "background")
    if (raw.isEmpty() || raw.equals("none", ignoreCase = true) || raw.equals("transparent", ignoreCase = true)) {
        return null
    }
    val base = VideoComposeEngine.parseColorOrDefault(raw, Color.argb(170, 0, 0, 0))
    if (o.has("backgroundAlpha") && !o.isNull("backgroundAlpha")) {
        val a = (o.optDouble("backgroundAlpha", 0.65).coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(base), Color.green(base), Color.blue(base))
    }
    return base
}

internal fun GpuRenderEngine.drawShaderTextOverlays(
    canvas: Canvas,
    overlays: List<ShaderTextOverlaySpec>,
    canvasW: Int,
    canvasH: Int,
    timeMs: Long,
) {
    for (o in overlays) {
        if (o.startMs >= 0L && timeMs < o.startMs) continue
        if (o.endMs >= 0L && timeMs > o.endMs) continue
        var alpha = o.opacity
        if (o.fadeInMs > 0L && o.startMs >= 0L) {
            val elapsed = (timeMs - o.startMs).coerceAtLeast(0L)
            if (elapsed < o.fadeInMs) alpha *= elapsed.toFloat() / o.fadeInMs.toFloat()
        }
        if (o.fadeOutMs > 0L && o.endMs >= 0L) {
            val remaining = (o.endMs - timeMs).coerceAtLeast(0L)
            if (remaining < o.fadeOutMs) alpha *= remaining.toFloat() / o.fadeOutMs.toFloat()
        }
        alpha = alpha.coerceIn(0f, 1f)
        if (alpha <= 0.005f) continue

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = o.sizePx
            color = o.fgColor
            letterSpacing = o.letterSpacing
            typeface = o.typeface ?: Typeface.create(
                Typeface.SANS_SERIF,
                when {
                    o.bold && o.italic -> Typeface.BOLD_ITALIC
                    o.bold -> Typeface.BOLD
                    o.italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                },
            )
            if (o.typeface != null) {
                if (o.bold) isFakeBoldText = true
                if (o.italic) textSkewX = -0.22f
            }
            if (o.shadowRadius > 0f) {
                setShadowLayer(o.shadowRadius, o.shadowDx, o.shadowDy, o.shadowColor)
            }
        }

        val initialW = o.maxWidthPx.coerceAtMost(canvasW)
        var layout = StaticLayout.Builder.obtain(o.text, 0, o.text.length, textPaint, initialW)
            .setAlignment(o.align)
            .setLineSpacing(0f, o.lineSpacingMult)
            .setIncludePad(true)
            .build()
        var maxLineW = 0f
        for (line in 0 until layout.lineCount) {
            maxLineW = maxOf(maxLineW, layout.getLineWidth(line))
        }
        val tightW = ceil(maxLineW).toInt().coerceIn(16, initialW)
        if (tightW < initialW - 2) {
            layout = StaticLayout.Builder.obtain(o.text, 0, o.text.length, textPaint, tightW)
                .setAlignment(o.align)
                .setLineSpacing(0f, o.lineSpacingMult)
                .setIncludePad(true)
                .build()
        }

        val inset = if (o.strokeColor != null && o.strokeWidth > 0f) o.strokeWidth + 2f else 0f
        val boxW = layout.width + o.paddingPx * 2f + inset * 2f
        val boxH = layout.height + o.paddingPx * 2f + inset * 2f
        val anchorX = if (o.x in 0f..1f) o.x * canvasW else o.x
        val anchorY = if (o.y in 0f..1f) o.y * canvasH else o.y
        val left = when {
            o.anchor.contains("left") || o.anchor.contains("start") -> anchorX
            o.anchor.contains("right") || o.anchor.contains("end") -> anchorX - boxW
            else -> anchorX - boxW * 0.5f
        }
        val top = when {
            o.anchor.contains("top") -> anchorY
            o.anchor.contains("bottom") -> anchorY - boxH
            else -> anchorY - boxH * 0.5f
        }

        val rect = RectF(left, top, left + boxW, top + boxH)
        val savedLayer = if (alpha < 0.995f) {
            canvas.saveLayerAlpha(
                RectF(rect.left - 48f, rect.top - 48f, rect.right + 48f, rect.bottom + 48f),
                (alpha * 255f).roundToInt().coerceIn(0, 255),
            )
        } else {
            canvas.save()
        }

        if (o.bgColor != null) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = o.bgColor }
            canvas.drawRoundRect(rect, o.cornerRadius, o.cornerRadius, bgPaint)
        }
        canvas.save()
        canvas.translate(left + o.paddingPx + inset, top + o.paddingPx + inset)
        if (o.strokeColor != null && o.strokeWidth > 0f) {
            val strokePaint = TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                strokeWidth = o.strokeWidth * 2f
                strokeJoin = Paint.Join.ROUND
                color = o.strokeColor
                clearShadowLayer()
            }
            StaticLayout.Builder.obtain(o.text, 0, o.text.length, strokePaint, layout.width)
                .setAlignment(o.align)
                .setLineSpacing(0f, o.lineSpacingMult)
                .setIncludePad(true)
                .build()
                .draw(canvas)
        }
        layout.draw(canvas)
        canvas.restore()
        canvas.restoreToCount(savedLayer)
    }
}

