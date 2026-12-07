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

/**
 * Offscreen GPU & hardware-accelerated WebView rendering engine:
 *  1. **AGSL (`RuntimeShader` + `HardwareRenderer` + `RenderNode` + `RenderEffect`, Android 13+) &
 *     Zero-Copy Media3 Video Shader Pass (API 28+)**:
 *     Renders built-in cinema `preset`s (`grain`, `light_leak`, `vignette`, `bokeh`, `film_halation`,
 *     `bloom`, `chromatic_aberration`, `duotone`), custom AGSL/GLSL shaders over images or `inputVideo`
 *     with official `BlendMode` + `opacity`, multi-timestamp `previewTimesMs`, and GPU text `overlays[]`.
 *  2. **Hardware-accelerated `WebView` (`VirtualDisplay` + `Presentation` + `WebViewLocalMediaResponder` +
 *     `WebViewCompat.addWebMessageListener` + `EglSurfaceBlitter` + `PdfDocument`)**:
 *     Runs real GPU WebGL / Three.js / CSS 3D / SVG / Canvas / HTML5 `<video>` scenes and offline
 *     cinema `template`s at exact 1:1 CSS viewport (`dpr = 1.0` or `"device"`), lazy warm WebView
 *     host reuse (`frames[]` & `items[]`/`batch[]`), vector `pdf`, and CFR `video` with `sampleFrames`.
 */
@OptIn(UnstableApi::class)
object GpuRenderEngine {
    private val visualStateSeq = AtomicLong(1L)

    private const val EOS_DRAIN_TIMEOUT_SECONDS = 10L
    private const val WEB_LOAD_TIMEOUT_MS = 20_000L
    private const val WARM_HOST_IDLE_MS = 45_000L
    private const val LOCAL_ASSET_DOMAIN = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
    private const val LOCAL_ASSET_PREFIX = WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX
    private const val WEB_MSG_BRIDGE_NAME = "__piRenderMsg"
    private const val WEB_STEP_HELPER_FN = "__piStepFrame"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lightPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "pi-gpu-light").apply { isDaemon = true }
    }
    private val videoPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "pi-gpu-video").apply { isDaemon = true }
    }
    private val videoEncodeSemaphore = Semaphore(1)

    // Lazy 1-slot warm WebView host pool (0ms cold-start cost; created on first web_render and
    // evicted on idle timeout, Activity change, memory pressure, or bridge shutdown).
    private val warmHostLock = Any()
    private var warmHost: OffscreenWebHost? = null
    private var warmHostEvictRunnable: Runnable? = null

    /** Memory-pressure hook wired into [app.pi.ui.PiMemoryTrimmer] and [DeviceBridgeController.stop]. */
    fun trimMemory(aggressive: Boolean) {
        val toDestroy = synchronized(warmHostLock) {
            val h = warmHost ?: return
            if (!aggressive && (System.currentTimeMillis() - h.lastUsedMs) < 10_000L) {
                return
            }
            warmHost = null
            warmHostEvictRunnable?.let { mainHandler.removeCallbacks(it) }
            warmHostEvictRunnable = null
            h
        }
        destroyWebHost(toDestroy)
    }

    private fun optStr(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        return obj.optString(key, "").trim()
    }

    // ------------------------------------------------------------------ AGSL ----

    private sealed class AgslUniform {
        class FloatValues(val values: FloatArray) : AgslUniform()
        class IntValues(val values: IntArray) : AgslUniform()
        class ColorValue(val argb: Int) : AgslUniform()
    }

    private data class AgslPassSpec(
        val agsl: String?,
        val uniforms: Map<String, AgslUniform>,
        val inputImagePaths: Map<String, String>,
        val inputBufferPaths: Map<String, String>,
        val hasShorthandInputImage: Boolean,
        val blurRadius: Float,
        val inputShaderName: String,
    )

    private data class ShaderTextOverlaySpec(
        val text: String,
        val x: Float,
        val y: Float,
        val anchor: String,
        val sizePx: Float,
        val fgColor: Int,
        val strokeColor: Int?,
        val strokeWidth: Float,
        val bgColor: Int?,
        val cornerRadius: Float,
        val paddingPx: Int,
        val maxWidthPx: Int,
        val bold: Boolean,
        val italic: Boolean,
        val letterSpacing: Float,
        val lineSpacingMult: Float,
        val shadowRadius: Float,
        val shadowDx: Float,
        val shadowDy: Float,
        val shadowColor: Int,
        val align: Layout.Alignment,
        val typeface: Typeface?,
        val opacity: Float,
        val startMs: Long,
        val endMs: Long,
        val fadeInMs: Long,
        val fadeOutMs: Long,
    )

    private data class ConfiguredEncoder(
        val codec: MediaCodec,
        val mime: String,
        val width: Int,
        val height: Int,
    )

    private data class EncodeResult(
        val mime: String,
        val width: Int,
        val height: Int,
        val writtenFrames: Int,
    )

    private val shaderTransformerThread: HandlerThread by lazy {
        HandlerThread("pi-shader-media3").apply { start() }
    }
    private val shaderTransformerHandler: Handler by lazy {
        Handler(shaderTransformerThread.looper)
    }

    private fun parseDprParam(context: Context, spec: JSONObject, defaultDpr: Double = 1.0): Double {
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

    private fun parseLongArrayParam(spec: JSONObject, vararg keys: String): List<Long> {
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
    private fun toAndroidBlendMode(mode: StudioEffectsEngine.BlendModeType): BlendMode = when (mode) {
        StudioEffectsEngine.BlendModeType.NORMAL -> BlendMode.SRC_OVER
        StudioEffectsEngine.BlendModeType.SCREEN -> BlendMode.SCREEN
        StudioEffectsEngine.BlendModeType.MULTIPLY -> BlendMode.MULTIPLY
        StudioEffectsEngine.BlendModeType.OVERLAY -> BlendMode.OVERLAY
        StudioEffectsEngine.BlendModeType.ADD -> BlendMode.PLUS
        StudioEffectsEngine.BlendModeType.SOFT_LIGHT -> BlendMode.SOFT_LIGHT
        StudioEffectsEngine.BlendModeType.LIGHTEN -> BlendMode.LIGHTEN
        StudioEffectsEngine.BlendModeType.DARKEN -> BlendMode.DARKEN
    }

    private fun parsePresetFromShaderSpec(spec: JSONObject): StudioEffectsEngine.ShaderPresetConfig? {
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

    private data class InputVideoProbe(
        val displayWidth: Int,
        val displayHeight: Int,
        val durationMs: Long,
        val hasAudio: Boolean,
    )

    private fun probeVideoBasics(context: Context, uri: Uri): InputVideoProbe {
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
    private fun runInputVideoMedia3ShaderJob(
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

    fun startShaderRender(context: Context, spec: JSONObject): JSONObject {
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
    private data class ConfiguredAgslShader(
        val shader: RuntimeShader,
        val hasUResolution: Boolean,
        val hasUTime: Boolean,
        val boundInputShaders: List<Pair<String, Bitmap>>,
        val boundInputBuffers: List<Pair<String, Bitmap>>,
        val declarations: AgslHelper.AgslDeclarations,
    )

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun configureAgslShader(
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

    private fun buildFittedBitmapShader(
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
    private fun bindAgslUniform(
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
    private fun setFloatUniformValues(shader: RuntimeShader, name: String, values: FloatArray): Result<Unit> =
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
    private class CompiledAgslPipeline(
        val baseShader: ConfiguredAgslShader?,
        val baseInputBitmap: Bitmap?,
        val baseBlurRadius: Float,
        val tileMode: Shader.TileMode,
        val fitMode: String,
        val blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
        val blendOpacity: Float = 1.0f,
        val blendOverBase: Boolean = false,
        val postPasses: List<CompiledPostPass>,
        val textOverlays: List<ShaderTextOverlaySpec>,
    ) {
        private var lastFittedW: Int = -1
        private var lastFittedH: Int = -1
        private var bgNode: RenderNode? = null
        @Volatile private var dynamicBaseBitmap: Bitmap? = null

        class CompiledPostPass(
            val shader: ConfiguredAgslShader?,
            val inputShaderName: String,
            val blurRadius: Float,
        )

        fun setDynamicInputFrame(bmp: Bitmap, width: Int, height: Int) {
            dynamicBaseBitmap = bmp
            val bs = baseShader ?: return
            val targetName = when {
                "uInput" in bs.declarations.shaderUniforms -> "uInput"
                bs.declarations.shaderUniforms.isNotEmpty() -> bs.declarations.shaderUniforms.first()
                else -> null
            } ?: return
            val fitted = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
            runCatching { bs.shader.setInputShader(targetName, fitted) }
            val sizeName = "${targetName}Size"
            if (sizeName in bs.declarations.allUniforms) {
                runCatching { bs.shader.setFloatUniform(sizeName, bmp.width.toFloat(), bmp.height.toFloat()) }
            }
        }

        fun updateTimeAndResolution(timeSec: Float, width: Int, height: Int) {
            val sizeChanged = fitMode != "raw" && (width != lastFittedW || height != lastFittedH)
            if (sizeChanged) {
                lastFittedW = width
                lastFittedH = height
            }
            fun syncShader(cfg: ConfiguredAgslShader) {
                if (cfg.hasUResolution) {
                    runCatching { cfg.shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
                }
                if (cfg.hasUTime) {
                    runCatching { cfg.shader.setFloatUniform("uTime", timeSec) }
                }
                if (sizeChanged) {
                    for ((uName, bmp) in cfg.boundInputShaders) {
                        val s = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
                        runCatching { cfg.shader.setInputShader(uName, s) }
                    }
                    for ((uName, bmp) in cfg.boundInputBuffers) {
                        val s = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
                        runCatching { cfg.shader.setInputBuffer(uName, s) }
                    }
                }
            }
            baseShader?.let { syncShader(it) }
            for (p in postPasses) {
                p.shader?.let { syncShader(it) }
            }
        }

        fun buildRenderEffect(): RenderEffect? {
            var effect: RenderEffect? = null
            if (baseBlurRadius > 0f) {
                effect = RenderEffect.createBlurEffect(baseBlurRadius, baseBlurRadius, tileMode)
            }
            for (p in postPasses) {
                var stepEffect: RenderEffect? = null
                val pShader = p.shader
                if (pShader != null) {
                    val inputName = if (p.inputShaderName in pShader.declarations.shaderUniforms) {
                        p.inputShaderName
                    } else {
                        pShader.declarations.shaderUniforms.firstOrNull() ?: p.inputShaderName
                    }
                    stepEffect = RenderEffect.createRuntimeShaderEffect(pShader.shader, inputName)
                }
                if (p.blurRadius > 0f) {
                    val blur = RenderEffect.createBlurEffect(p.blurRadius, p.blurRadius, tileMode)
                    stepEffect = if (stepEffect != null) RenderEffect.createChainEffect(blur, stepEffect) else blur
                }
                if (stepEffect != null) {
                    effect = if (effect != null) RenderEffect.createChainEffect(stepEffect, effect) else stepEffect
                }
            }
            return effect
        }

        fun recordToNode(node: RenderNode, width: Int, height: Int, opaque: Boolean, timeMs: Long = 0L) {
            val effect = buildRenderEffect()
            if (textOverlays.isEmpty()) {
                node.setPosition(0, 0, width, height)
                node.setRenderEffect(effect)
                val canvas = node.beginRecording()
                drawShaderBackground(canvas, width, height, opaque)
                node.endRecording()
                return
            }

            // Record shader + blur/post-passes into a child RenderNode so crisp GPU text overlays
            // render cleanly on top without being blurred by the background RenderEffect.
            val child = bgNode ?: RenderNode("pi-agsl-bg").also { bgNode = it }
            child.setPosition(0, 0, width, height)
            child.setRenderEffect(effect)
            val bgCanvas = child.beginRecording()
            drawShaderBackground(bgCanvas, width, height, opaque)
            child.endRecording()

            node.setPosition(0, 0, width, height)
            node.setRenderEffect(null)
            val canvas = node.beginRecording()
            if (!opaque) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }
            canvas.drawRenderNode(child)
            drawShaderTextOverlays(canvas, textOverlays, width, height, timeMs)
            node.endRecording()
        }

        private fun drawShaderBackground(canvas: Canvas, width: Int, height: Int, opaque: Boolean) {
            if (!opaque) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }
            val activeBase = dynamicBaseBitmap ?: baseInputBitmap
            when {
                baseShader != null -> {
                    if (blendOverBase && activeBase != null) {
                        val basePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                            shader = buildFittedBitmapShader(activeBase, width, height, tileMode, fitMode)
                        }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), basePaint)
                        val fxPaint = Paint().apply {
                            shader = baseShader.shader
                            alpha = (blendOpacity * 255f).roundToInt().coerceIn(0, 255)
                            blendMode = toAndroidBlendMode(this@CompiledAgslPipeline.blendMode)
                        }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fxPaint)
                    } else {
                        val paint = Paint().apply { shader = baseShader.shader }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                    }
                }
                activeBase != null -> {
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        shader = buildFittedBitmapShader(activeBase, width, height, tileMode, fitMode)
                    }
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                }
                else -> {
                    canvas.drawColor(if (opaque) Color.BLACK else Color.TRANSPARENT)
                }
            }
        }

        fun dispose() {
            runCatching { bgNode?.discardDisplayList() }
            bgNode = null
            dynamicBaseBitmap = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun compileAgslPipeline(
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
    private fun renderAgslImage(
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
    private fun renderAgslPreviewBatch(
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
    private fun renderAgslInputVideo(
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
    private fun renderAgslVideo(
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

    private fun parseShaderTextOverlays(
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

    private fun parseOverlayBackgroundColor(o: JSONObject): Int? {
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

    private fun drawShaderTextOverlays(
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

    // ----------------------------------------- Hardware-Accelerated WebView ----

    private data class WebFrameCaptureSpec(
        val timeMs: Long,
        val evalJs: String?,
        val waitMs: Long,
        val outputFile: File,
        val imageFormat: String,
        val quality: Int,
    )

    private class WebHostCallbacks(
        val loadLatch: CountDownLatch,
        val loadError: AtomicReference<String?>,
        val consoleErrors: ArrayList<String>,
        val mainHttpStatus: AtomicReference<Int?>,
        val localBaseDir: File?,
        val allowLocalMedia: Boolean,
        val requestCwd: String?,
        val ignoreAboutBlank: AtomicBoolean = AtomicBoolean(false),
        val startedRealLoad: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun recordError(message: String) {
            synchronized(consoleErrors) {
                if (consoleErrors.size < 100) consoleErrors.add(message)
            }
        }
    }

    internal data class WebRenderTarget(
        val loadUrl: String,
        val baseUrlOverride: String?,
        val htmlInline: String,
        val htmlPath: String,
    )

    internal fun resolveWebRenderTarget(
        rawUrl: String,
        rawHtmlInline: String,
        rawHtmlPath: String,
        fieldPrefix: String = "",
    ): WebRenderTarget {
        val url = rawUrl.trim()
        val htmlInline = rawHtmlInline.trim()
        val htmlPath = rawHtmlPath.trim()
        if (url.isEmpty() && htmlInline.isEmpty() && htmlPath.isEmpty()) {
            val subject = if (fieldPrefix.isEmpty()) "web_render 需要提供 url、html、htmlPath 或 items[] 之一。" else "${fieldPrefix.removeSuffix(".")} 需要提供 url、html 或 htmlPath 之一。"
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, subject))
        }
        val isAboutBlank = url.equals("about:blank", ignoreCase = true)
        val isHttpUrl = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        val isDataUrl = url.startsWith("data:", ignoreCase = true)
        if (url.isNotEmpty() && !isHttpUrl && !isDataUrl && !isAboutBlank) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "${fieldPrefix}url 必须以 http://、https://、data: 开头，或为 about:blank。",
                ),
            )
        }
        return when {
            htmlPath.isNotEmpty() -> WebRenderTarget(
                loadUrl = "",
                baseUrlOverride = url.takeIf { isHttpUrl },
                htmlInline = "",
                htmlPath = htmlPath,
            )
            htmlInline.isNotEmpty() -> WebRenderTarget(
                loadUrl = "",
                baseUrlOverride = url.takeIf { isHttpUrl },
                htmlInline = htmlInline,
                htmlPath = "",
            )
            else -> WebRenderTarget(
                loadUrl = url,
                baseUrlOverride = null,
                htmlInline = "",
                htmlPath = "",
            )
        }
    }

    fun startWebRender(context: Context, spec: JSONObject): JSONObject {
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val itemsArr = spec.optJSONArray("items") ?: spec.optJSONArray("batch")
        if (itemsArr != null && itemsArr.length() > 0) {
            return startWebRenderBatch(context, spec, itemsArr, capturedCwd)
        }

        val framesArr = spec.optJSONArray("frames")
        val hasMultiFrames = framesArr != null && framesArr.length() > 0
        val templateName = optStr(spec, "template")
        val rawUrl = optStr(spec, "url")
        val rawHtmlInline = if (spec.has("html") && !spec.isNull("html")) spec.optString("html", "") else ""
        val rawHtmlPath = optStr(spec, "htmlPath")

        val rawMode = optStr(spec, "mode").lowercase()
        val rawFormat = optStr(spec, "format").lowercase()
        val defaultMode = when {
            hasMultiFrames -> "image"
            templateName.isNotEmpty() -> "image"
            rawFormat == "mp4" -> "video"
            rawFormat == "pdf" -> "pdf"
            rawFormat in setOf("png", "jpg", "jpeg", "webp") -> "image"
            rawUrl.isNotEmpty() && rawHtmlInline.isEmpty() && rawHtmlPath.isEmpty() -> "extract"
            else -> "video"
        }
        val mode = rawMode.ifEmpty { defaultMode }
        if (mode !in setOf("extract", "image", "video", "pdf")) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "web_render 不支持的 mode：$mode（仅支持 extract、image、video、pdf）。"),
            )
        }

        val format = rawFormat.ifEmpty {
            when (mode) {
                "video" -> "mp4"
                "pdf" -> "pdf"
                else -> "png"
            }
        }
        val width = alignEven(spec.optInt("width", if (mode == "extract" || mode == "pdf") 1280 else 1080).coerceIn(64, 3840))
        val height = alignEven(spec.optInt("height", if (mode == "extract" || mode == "pdf") 800 else 1920).coerceIn(64, 3840))

        val effectiveHtmlInline = if (rawHtmlInline.isEmpty() && rawHtmlPath.isEmpty() && rawUrl.isEmpty() && templateName.isNotEmpty()) {
            val tplParams = spec.optJSONObject("templateParams") ?: spec
            StudioWorkflowTools.buildTemplateHtml(templateName, tplParams, width, height)
        } else {
            rawHtmlInline
        }

        val target = resolveWebRenderTarget(
            rawUrl = rawUrl,
            rawHtmlInline = effectiveHtmlInline,
            rawHtmlPath = rawHtmlPath,
        )
        val url = target.loadUrl
        val baseUrlOverride = target.baseUrlOverride
        val htmlInline = target.htmlInline
        val htmlPath = target.htmlPath

        val dpr = parseDprParam(context, spec, defaultDpr = 1.0)
        val hardware = spec.optBoolean("hardware", mode != "pdf")
        val requireHardware = spec.optBoolean("requireHardware", false)
        val initScript = optStr(spec, "initScript").takeIf { it.isNotEmpty() }
        val fps = spec.optInt("fps", 30).coerceIn(1, 120)
        val durationMs = spec.optLong("durationMs", 3000L).coerceIn(100L, 1_800_000L)
        val timeMs = spec.optLong("timeMs", 0L).coerceAtLeast(0L)
        val waitMs = spec.optLong("waitMs", if (url.isNotEmpty()) 500L else 120L).coerceIn(0L, 15_000L)
        val waitForSelector = optStr(spec, "waitForSelector").takeIf { it.isNotEmpty() }
        val evalJs = optStr(spec, "evalJs").takeIf { it.isNotEmpty() }
        val includeHtml = spec.optBoolean("includeHtml", false)
        val inlineImage = spec.optBoolean("inlineImage", false)
        val sampleTimes = parseLongArrayParam(spec, "sampleFrames", "previewTimesMs")
        val userAgent = optStr(spec, "userAgent").takeIf { it.isNotEmpty() }
        val headers = parseStringMap(spec.optJSONObject("headers"))
        val cookiesSpec = spec.optJSONObject("cookies")
        val pdfOptions = WebViewPdfExporter.parseOptions(spec)
        val bitrate = spec.optInt("bitrate", 10_000_000).coerceIn(500_000, 80_000_000)
        val bitrateMode = parseBitrateMode(optStr(spec, "bitrateMode"))
        val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(0, 60)
        val videoMime = resolveCodecMime(optStr(spec, "codec"))
        val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = optStr(spec, "album").takeIf { it.isNotEmpty() }

        val sourceFile = if (htmlPath.isNotEmpty()) MediaPathResolver.resolveExistingFile(context, htmlPath) else null
        val audioSpec = if (mode == "video") {
            (spec.opt("audio")?.takeIf { it !== JSONObject.NULL }
                ?: spec.opt("audioTrack")?.takeIf { it !== JSONObject.NULL })?.also {
                VideoComposeEngine.validateAudioMuxSpec(context, it)
            }
        } else {
            null
        }
        val defaultExt = resolveOutputExtension(mode, format)
        val outputPathRaw = optStr(spec, "outputPath").takeIf { it.isNotEmpty() }

        val frameSpecs = ArrayList<WebFrameCaptureSpec>()
        if (hasMultiFrames && framesArr != null) {
            val baseTs = System.currentTimeMillis()
            for (i in 0 until framesArr.length()) {
                val f = framesArr.optJSONObject(i) ?: continue
                val fFmt = optStr(f, "format").lowercase().ifEmpty { format }
                val fExt = resolveOutputExtension("image", fFmt)
                val fDefQ = if (fFmt == "jpg" || fFmt == "jpeg" || fFmt == "webp") 92 else 100
                val fFile = MediaPathResolver.resolveOutputFile(
                    context,
                    optStr(f, "outputPath").takeIf { it.isNotEmpty() },
                    "web_${baseTs}_f$i.$fExt",
                )
                frameSpecs.add(
                    WebFrameCaptureSpec(
                        timeMs = f.optLong("timeMs", 0L).coerceAtLeast(0L),
                        evalJs = optStr(f, "evalJs").takeIf { it.isNotEmpty() },
                        waitMs = f.optLong("waitMs", 0L).coerceIn(0L, 15_000L),
                        outputFile = fFile,
                        imageFormat = fFmt,
                        quality = f.optInt("quality", fDefQ).coerceIn(1, 100),
                    ),
                )
            }
        }

        val outFile = if (frameSpecs.isNotEmpty()) {
            null
        } else if (mode == "extract" && outputPathRaw == null && !inlineImage) {
            null
        } else {
            MediaPathResolver.resolveOutputFile(
                context,
                outputPathRaw,
                "web_${System.currentTimeMillis()}.$defaultExt",
            )
        }

        val job = MediaJobManager.create("web_render")
        job.updateProgress(0, "loading_webview")

        val pool = if (mode == "video") videoPool else lightPool
        pool.execute {
            if (job.isCancelled) return@execute
            try {
                MediaPathResolver.withRequestCwd(context, capturedCwd) {
                    val rawVideoFile = if (mode == "video" && audioSpec != null && outFile != null) {
                        File(outFile.parentFile, ".tmp_web_${outFile.name}")
                    } else {
                        outFile
                    }
                    // Read local HTML file on background worker thread (never block Main Looper).
                    val localHtmlText = sourceFile?.readText(Charsets.UTF_8)
                    val result = try {
                        val rawRes = runWebRenderPipeline(
                            context = context,
                            url = url,
                            baseUrlOverride = baseUrlOverride,
                            htmlInline = htmlInline,
                            sourceFile = sourceFile,
                            localHtmlText = localHtmlText,
                            mode = mode,
                            width = width,
                            height = height,
                            dpr = dpr,
                            preferHardware = hardware,
                            requireHardware = requireHardware,
                            initScript = initScript,
                            fps = fps,
                            durationMs = durationMs,
                            timeMs = timeMs,
                            waitMs = waitMs,
                            waitForSelector = waitForSelector,
                            evalJs = evalJs,
                            includeHtml = includeHtml,
                            userAgent = userAgent,
                            headers = headers,
                            cookiesSpec = cookiesSpec,
                            pdfOptions = pdfOptions,
                            bitrate = bitrate,
                            bitrateMode = bitrateMode,
                            iFrameIntervalSec = iFrameIntervalSec,
                            videoMime = videoMime,
                            imageFormat = format,
                            quality = quality,
                            outFile = rawVideoFile,
                            frameSpecs = frameSpecs,
                            requestCwd = capturedCwd,
                            job = job,
                        )
                        if (mode == "video" && audioSpec != null && outFile != null && rawVideoFile != null && !job.isCancelled) {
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
                        if (mode == "video" && outFile != null && outFile.isFile && !job.isCancelled && (sampleTimes.isNotEmpty() || inlineImage)) {
                            val times = if (sampleTimes.isNotEmpty()) sampleTimes else listOf((durationMs / 2L).coerceAtLeast(0L))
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
                        if (templateName.isNotEmpty()) rawRes.put("template", templateName)
                        rawRes
                    } finally {
                        if (rawVideoFile != null && rawVideoFile !== outFile) {
                            runCatching { if (rawVideoFile.exists()) rawVideoFile.delete() }
                        }
                    }
                    if (!job.isCancelled) {
                        if (saveToGallery && outFile != null && outFile.isFile && mode != "pdf") {
                            runCatching {
                                result.put(
                                    "gallery",
                                    MediaLibraryEngine.saveToGallery(context, outFile.absolutePath, outFile.name, album),
                                )
                            }.onFailure { result.put("galleryError", it.message ?: "save failed") }
                        }
                        job.complete(result)
                    } else if (outFile != null) {
                        runCatching { if (outFile.exists()) outFile.delete() }
                    }
                }
            } catch (error: Throwable) {
                if (outFile != null) {
                    runCatching { if (outFile.exists()) outFile.delete() }
                }
                job.fail("WebView 渲染失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
        return job.toJson()
    }

    /**
     * Batch renders multiple HTML cards / pages sequentially inside a single job, reusing the warm
     * offscreen WebView host across items so rendering 5–20 title cards avoids repeated cold starts.
     */
    private fun startWebRenderBatch(
        context: Context,
        rootSpec: JSONObject,
        itemsArr: JSONArray,
        capturedCwd: String?,
    ): JSONObject {
        val defaultWidth = alignEven(rootSpec.optInt("width", 1080).coerceIn(64, 3840))
        val defaultHeight = alignEven(rootSpec.optInt("height", 1920).coerceIn(64, 3840))
        val defaultDpr = parseDprParam(context, rootSpec, defaultDpr = 1.0)
        val defaultFormat = optStr(rootSpec, "format").lowercase().ifEmpty { "png" }
        val defaultHardware = rootSpec.optBoolean("hardware", true)
        val defaultRequireHw = rootSpec.optBoolean("requireHardware", false)
        val defaultWaitMs = rootSpec.optLong("waitMs", 120L).coerceIn(0L, 15_000L)
        val defaultUserAgent = optStr(rootSpec, "userAgent").takeIf { it.isNotEmpty() }
        val defaultQuality = rootSpec.optInt("quality", if (defaultFormat in setOf("jpg", "jpeg", "webp")) 92 else 100).coerceIn(1, 100)
        val rootTemplate = optStr(rootSpec, "template")

        data class BatchItem(
            val index: Int,
            val url: String,
            val baseUrlOverride: String?,
            val htmlInline: String,
            val sourceFile: File?,
            val width: Int,
            val height: Int,
            val dpr: Double,
            val waitMs: Long,
            val timeMs: Long,
            val waitForSelector: String?,
            val evalJs: String?,
            val format: String,
            val quality: Int,
            val outFile: File,
        )

        val resolvedItems = ArrayList<BatchItem>(itemsArr.length())
        val baseTs = System.currentTimeMillis()
        for (i in 0 until itemsArr.length()) {
            val item = itemsArr.optJSONObject(i) ?: continue
            val itemW = alignEven(item.optInt("width", defaultWidth).coerceIn(64, 3840))
            val itemH = alignEven(item.optInt("height", defaultHeight).coerceIn(64, 3840))
            val itemTemplate = optStr(item, "template").ifEmpty { rootTemplate }
            val rawItemUrl = optStr(item, "url")
            val rawItemHtml = if (item.has("html") && !item.isNull("html")) item.optString("html", "") else ""
            val rawItemHtmlPath = optStr(item, "htmlPath")
            val effectiveItemHtml = if (rawItemHtml.isEmpty() && rawItemHtmlPath.isEmpty() && rawItemUrl.isEmpty() && itemTemplate.isNotEmpty()) {
                val tplParams = item.optJSONObject("templateParams") ?: item
                StudioWorkflowTools.buildTemplateHtml(itemTemplate, tplParams, itemW, itemH)
            } else {
                rawItemHtml
            }
            val target = resolveWebRenderTarget(
                rawUrl = rawItemUrl,
                rawHtmlInline = effectiveItemHtml,
                rawHtmlPath = rawItemHtmlPath,
                fieldPrefix = "items[$i].",
            )
            val srcFile = if (target.htmlPath.isNotEmpty()) MediaPathResolver.resolveExistingFile(context, target.htmlPath) else null
            val fmt = optStr(item, "format").lowercase().ifEmpty { defaultFormat }
            val ext = resolveOutputExtension("image", fmt)
            val outFile = MediaPathResolver.resolveOutputFile(
                context,
                optStr(item, "outputPath").takeIf { it.isNotEmpty() },
                "web_batch_${baseTs}_$i.$ext",
            )
            resolvedItems.add(
                BatchItem(
                    index = i,
                    url = target.loadUrl,
                    baseUrlOverride = target.baseUrlOverride,
                    htmlInline = target.htmlInline,
                    sourceFile = srcFile,
                    width = itemW,
                    height = itemH,
                    dpr = parseDprParam(context, item, defaultDpr = defaultDpr),
                    waitMs = item.optLong("waitMs", defaultWaitMs).coerceIn(0L, 15_000L),
                    timeMs = item.optLong("timeMs", 0L).coerceAtLeast(0L),
                    waitForSelector = optStr(item, "waitForSelector").takeIf { it.isNotEmpty() },
                    evalJs = optStr(item, "evalJs").takeIf { it.isNotEmpty() },
                    format = fmt,
                    quality = item.optInt("quality", defaultQuality).coerceIn(1, 100),
                    outFile = outFile,
                ),
            )
        }
        if (resolvedItems.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "items[] / batch[] 不能为空。"))
        }

        val job = MediaJobManager.create("web_render")
        job.updateProgress(0, "batch_rendering")
        lightPool.execute {
            if (job.isCancelled) return@execute
            try {
                MediaPathResolver.withRequestCwd(context, capturedCwd) {
                    val outputs = JSONArray()
                    val total = resolvedItems.size
                    for ((loopIdx, b) in resolvedItems.withIndex()) {
                        if (job.isCancelled) return@withRequestCwd
                        val localHtmlText = b.sourceFile?.readText(Charsets.UTF_8)
                        val isLastItem = loopIdx == resolvedItems.lastIndex
                        val res = runWebRenderPipeline(
                            context = context,
                            url = b.url,
                            baseUrlOverride = b.baseUrlOverride,
                            htmlInline = b.htmlInline,
                            sourceFile = b.sourceFile,
                            localHtmlText = localHtmlText,
                            mode = "image",
                            width = b.width,
                            height = b.height,
                            dpr = b.dpr,
                            preferHardware = defaultHardware,
                            requireHardware = defaultRequireHw,
                            initScript = null,
                            fps = 30,
                            durationMs = 1000L,
                            timeMs = b.timeMs,
                            waitMs = b.waitMs,
                            waitForSelector = b.waitForSelector,
                            evalJs = b.evalJs,
                            includeHtml = false,
                            userAgent = defaultUserAgent,
                            headers = emptyMap(),
                            cookiesSpec = null,
                            pdfOptions = WebViewPdfExporter.PdfOptions(),
                            bitrate = 10_000_000,
                            bitrateMode = null,
                            iFrameIntervalSec = 1,
                            videoMime = MediaFormat.MIMETYPE_VIDEO_AVC,
                            imageFormat = b.format,
                            quality = b.quality,
                            outFile = b.outFile,
                            frameSpecs = emptyList(),
                            requestCwd = capturedCwd,
                            job = job,
                            resetWarmToBlank = isLastItem,
                        )
                        res.put("index", b.index)
                        outputs.put(res)
                        job.updateProgress((((b.index + 1) * 95) / total).coerceIn(1, 95), "rendered_${b.index + 1}/$total")
                    }
                    if (!job.isCancelled) {
                        job.complete(
                            JSONObject()
                                .put("mode", "batch")
                                .put("count", outputs.length())
                                .put("items", outputs),
                        )
                    }
                }
            } catch (error: Throwable) {
                val diag = CompositionProjectStore.classifyThrowable(error)
                job.fail("WebView 批量渲染失败：${diag.message}", diag.toJson())
            }
        }
        return job.toJson()
    }

    /**
     * Scoped official `WebViewCompat.addWebMessageListener` channel handling BOTH
     * requestAnimationFrame frame handshakes AND Promise-aware async JavaScript evaluation.
     */
    private class WebMsgBridge(val secret: String) {
        private val seq = AtomicLong(0L)
        private val pending = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicReference<String>>>()

        fun register(): Triple<String, CountDownLatch, AtomicReference<String>> {
            val token = "${secret}_${seq.incrementAndGet()}"
            val latch = CountDownLatch(1)
            val value = AtomicReference("null")
            pending[token] = latch to value
            return Triple(token, latch, value)
        }

        fun remove(token: String) {
            pending.remove(token)
        }

        fun onMessage(raw: String?) {
            if (raw.isNullOrEmpty()) return
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
            if (obj.optString("secret") != secret) return
            val token = obj.optString("token")
            val entry = pending.remove(token) ?: return
            entry.second.set(obj.optString("payload", "null"))
            entry.first.countDown()
        }

        fun cancelAll() {
            val iter = pending.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                entry.value.first.countDown()
                iter.remove()
            }
        }
    }

    private class OffscreenWebHost(
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val readerThread: HandlerThread?,
        val readerLock: Any,
        val lastHardwareFrame: AtomicReference<Bitmap?>,
        val imageWaitLatch: AtomicReference<CountDownLatch?>,
        val frameSeq: AtomicLong,
        val fallbackReason: String?,
        val initScriptApplied: Boolean,
        val initScriptHandler: ScriptHandler?,
        val msgBridge: WebMsgBridge,
        val supportsWebMessageListener: Boolean,
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val activityIdentity: Int,
        val reusable: Boolean,
        val callbacksRef: AtomicReference<WebHostCallbacks?>,
    ) {
        private val deadFlag = AtomicBoolean(false)
        @Volatile var fatalError: String? = null
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()

        val isHardware: Boolean get() = virtualDisplay != null && presentation != null && imageReader != null
        val isDead: Boolean get() = deadFlag.get()

        fun markDead(reason: String? = null) {
            if (reason != null && fatalError == null) fatalError = reason
            deadFlag.set(true)
            cancelPending()
        }

        fun cancelPending() {
            msgBridge.cancelAll()
            imageWaitLatch.getAndSet(null)?.countDown()
            callbacksRef.get()?.loadLatch?.countDown()
        }
    }

    private fun checkoutWarmHost(
        width: Int,
        height: Int,
        densityDpi: Int,
        preferHardware: Boolean,
        activityIdentity: Int,
        canReuse: Boolean,
    ): OffscreenWebHost? {
        if (!canReuse) return null
        val candidate = synchronized(warmHostLock) {
            val h = warmHost ?: return null
            if (h.isDead ||
                !h.reusable ||
                h.width != width ||
                h.height != height ||
                h.densityDpi != densityDpi ||
                h.isHardware != (preferHardware && activityIdentity != 0) ||
                (preferHardware && activityIdentity != 0 && h.activityIdentity != activityIdentity)
            ) {
                return null
            }
            warmHost = null
            warmHostEvictRunnable?.let { mainHandler.removeCallbacks(it) }
            warmHostEvictRunnable = null
            h
        }
        return candidate
    }

    private fun returnOrDestroyWebHost(
        host: OffscreenWebHost?,
        allowReuse: Boolean,
        resetToBlank: Boolean = true,
    ) {
        if (host == null) return
        if (!allowReuse || host.isDead || !host.reusable) {
            destroyWebHost(host)
            return
        }
        host.callbacksRef.set(null)
        host.msgBridge.cancelAll()
        host.lastUsedMs = System.currentTimeMillis()
        mainHandler.post {
            if (host.isDead) {
                destroyWebHostOnMain(host)
                return@post
            }
            runCatching {
                host.webView.stopLoading()
                if (resetToBlank) {
                    host.webView.loadUrl("about:blank")
                }
                synchronized(host.readerLock) {
                    host.lastHardwareFrame.getAndSet(null)?.let {
                        runCatching { if (!it.isRecycled) it.recycle() }
                    }
                }
            }
            val replaced = synchronized(warmHostLock) {
                val prev = warmHost
                warmHost = host
                warmHostEvictRunnable?.let { mainHandler.removeCallbacks(it) }
                val evict = Runnable {
                    val expired = synchronized(warmHostLock) {
                        val cur = warmHost
                        if (cur != null && (System.currentTimeMillis() - cur.lastUsedMs) >= WARM_HOST_IDLE_MS - 1_000L) {
                            warmHost = null
                            warmHostEvictRunnable = null
                            cur
                        } else {
                            null
                        }
                    }
                    if (expired != null) destroyWebHostOnMain(expired)
                }
                warmHostEvictRunnable = evict
                mainHandler.postDelayed(evict, WARM_HOST_IDLE_MS)
                prev
            }
            if (replaced != null && replaced !== host) {
                destroyWebHostOnMain(replaced)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runWebRenderPipeline(
        context: Context,
        url: String,
        baseUrlOverride: String? = null,
        htmlInline: String,
        sourceFile: File?,
        localHtmlText: String?,
        mode: String,
        width: Int,
        height: Int,
        dpr: Double,
        preferHardware: Boolean,
        requireHardware: Boolean,
        initScript: String?,
        fps: Int,
        durationMs: Long,
        timeMs: Long,
        waitMs: Long,
        waitForSelector: String?,
        evalJs: String?,
        includeHtml: Boolean,
        userAgent: String?,
        headers: Map<String, String>,
        cookiesSpec: JSONObject?,
        pdfOptions: WebViewPdfExporter.PdfOptions,
        bitrate: Int,
        bitrateMode: Int?,
        iFrameIntervalSec: Int,
        videoMime: String,
        imageFormat: String,
        quality: Int,
        outFile: File?,
        frameSpecs: List<WebFrameCaptureSpec>,
        requestCwd: String?,
        job: MediaJobManager.JobHandle,
        resetWarmToBlank: Boolean = true,
    ): JSONObject {
        val hostRef = AtomicReference<OffscreenWebHost?>(null)
        val pipelineClosed = AtomicBoolean(false)
        val loadLatch = CountDownLatch(1)
        val loadError = AtomicReference<String?>(null)
        val consoleErrors = ArrayList<String>()
        val mainHttpStatus = AtomicReference<Int?>(null)
        val densityDpi = AgslHelper.computeWebRenderDensityDpi(dpr)
        val cssWidth = (width.toDouble() / dpr).roundToInt().coerceAtLeast(1)
        val cssHeight = (height.toDouble() / dpr).roundToInt().coerceAtLeast(1)

        job.setCancelHook {
            loadLatch.countDown()
            hostRef.get()?.cancelPending()
        }

        val isRemoteUrl = url.isNotEmpty()
        val allowLocalMedia = !isRemoteUrl
        val localBaseDir: File? = when {
            isRemoteUrl -> null
            sourceFile != null -> sourceFile.parentFile
            else -> requestCwd?.let { runCatching { MediaPathResolver.resolveExistingDirectory(context, it) }.getOrNull() }
                ?: DeviceWorkspace.shellPath()?.let { File(it) }?.takeIf { it.isDirectory }
        }

        val callbacks = WebHostCallbacks(
            loadLatch = loadLatch,
            loadError = loadError,
            consoleErrors = consoleErrors,
            mainHttpStatus = mainHttpStatus,
            localBaseDir = localBaseDir,
            allowLocalMedia = allowLocalMedia,
            requestCwd = requestCwd,
        )
        val canUseWarmPool = mode == "image" && initScript == null && userAgent == null && cookiesSpec == null
        var reusedWarmHost = false
        var keepHostWarm = false

        try {
            if (job.isCancelled) return JSONObject()

            if (cookiesSpec != null && cookiesSpec.optBoolean("clear", false)) {
                val clearLatch = CountDownLatch(1)
                mainHandler.post {
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.removeAllCookies { clearLatch.countDown() }
                    }.onFailure { clearLatch.countDown() }
                }
                clearLatch.await(3, TimeUnit.SECONDS)
            }

            if (job.isCancelled) return JSONObject()

            mainHandler.post {
                PiWebViewBootstrap.ensureWholeDocumentDraw()
                var vDisplay: VirtualDisplay? = null
                var presentation: Presentation? = null
                var reader: ImageReader? = null
                var readerThread: HandlerThread? = null
                val readerLock = Any()
                val lastHardwareFrame = AtomicReference<Bitmap?>(null)
                var wv: WebView? = null
                val imageWaitLatch = AtomicReference<CountDownLatch?>(null)
                val frameSeq = AtomicLong(0L)
                var fallbackReason: String? = null
                var initScriptApplied = false
                var initScriptHandler: ScriptHandler? = null
                val msgBridge = WebMsgBridge(UUID.randomUUID().toString().replace("-", ""))
                val supportsWebMsg = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                try {
                    if (pipelineClosed.get() || job.isCancelled) {
                        loadLatch.countDown()
                        return@post
                    }

                    val appContext = context.applicationContext
                    val activeActivity = PiActivityTracker.currentActivity()
                    val activeActivityId = if (activeActivity != null) System.identityHashCode(activeActivity) else 0

                    // Fast path: reuse warm WebView host if dimensions, DPR, hardware mode, and Activity match!
                    val warm = checkoutWarmHost(
                        width = width,
                        height = height,
                        densityDpi = densityDpi,
                        preferHardware = preferHardware,
                        activityIdentity = activeActivityId,
                        canReuse = canUseWarmPool,
                    )
                    if (warm != null) {
                        reusedWarmHost = true
                        callbacks.ignoreAboutBlank.set(true)
                        warm.callbacksRef.set(callbacks)
                        warm.webView.stopLoading()
                        warm.webView.setBackgroundColor(if (mode == "extract" || mode == "pdf") Color.WHITE else Color.TRANSPARENT)
                        warm.webView.settings.offscreenPreRaster = (mode == "extract" || mode == "pdf")
                        synchronized(warm.readerLock) {
                            warm.lastHardwareFrame.getAndSet(null)?.let {
                                runCatching { if (!it.isRecycled) it.recycle() }
                            }
                        }
                        hostRef.set(warm)
                        loadContentIntoWebView(warm.webView, url, baseUrlOverride, headers, sourceFile, localHtmlText, htmlInline, localBaseDir)
                        return@post
                    }

                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    if (cookiesSpec != null) {
                        val setList = cookiesSpec.optJSONArray("set")
                        if (setList != null) {
                            for (i in 0 until setList.length()) {
                                val item = setList.optJSONObject(i) ?: continue
                                val cUrl = optStr(item, "url").ifEmpty { url }
                                val cVal = optStr(item, "cookie")
                                if (cUrl.isNotEmpty() && cVal.isNotEmpty()) cookieManager.setCookie(cUrl, cVal)
                            }
                        }
                        cookieManager.flush()
                    }

                    var displayCtx: Context = createPinnedDensityContext(appContext, densityDpi)
                    if (preferHardware && activeActivity == null) {
                        fallbackReason = "activity_backgrounded"
                    }

                    if (preferHardware && activeActivity != null) {
                        runCatching {
                            val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                            val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                            val thread = HandlerThread("pi-webrender-img-${System.nanoTime()}").apply { start() }
                            val threadHandler = Handler(thread.looper)
                            imgReader.setOnImageAvailableListener({ r ->
                                synchronized(readerLock) {
                                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@synchronized
                                    try {
                                        val bmp = imageToBitmap(img, width, height)
                                        val old = lastHardwareFrame.getAndSet(bmp)
                                        if (old != null && old !== bmp && !old.isRecycled) {
                                            runCatching { old.recycle() }
                                        }
                                    } finally {
                                        img.close()
                                    }
                                }
                                frameSeq.incrementAndGet()
                                imageWaitLatch.getAndSet(null)?.countDown()
                            }, threadHandler)
                            val vd = dm.createVirtualDisplay(
                                "pi-webrender-${System.nanoTime()}",
                                width,
                                height,
                                densityDpi,
                                imgReader.surface,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                            )
                            if (vd != null) {
                                vDisplay = vd
                                reader = imgReader
                                readerThread = thread
                                displayCtx = createPinnedDensityContext(activeActivity.createDisplayContext(vd.display), densityDpi)
                            } else {
                                runCatching { imgReader.setOnImageAvailableListener(null, null) }
                                runCatching { imgReader.close() }
                                runCatching { thread.quitSafely() }
                            }
                        }.onFailure {
                            fallbackReason = "virtual_display_failed"
                            runCatching { reader?.setOnImageAvailableListener(null, null) }
                            runCatching { reader?.close() }
                            runCatching { readerThread?.quitSafely() }
                            runCatching { vDisplay?.release() }
                            reader = null
                            readerThread = null
                            vDisplay = null
                            displayCtx = createPinnedDensityContext(appContext, densityDpi)
                        }
                    }

                    val callbacksRef = AtomicReference<WebHostCallbacks?>(callbacks)

                    fun configureWebView(target: WebView, isSoftware: Boolean) {
                        cookieManager.setAcceptThirdPartyCookies(target, true)
                        if (supportsWebMsg) {
                            runCatching {
                                WebViewCompat.addWebMessageListener(
                                    target,
                                    WEB_MSG_BRIDGE_NAME,
                                    setOf("*"),
                                ) { _, message, _, _, _ ->
                                    msgBridge.onMessage(message.data)
                                }
                            }
                        }
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                            runCatching { WebViewCompat.setAudioMuted(target, true) }
                        }
                        if (initScript != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            runCatching {
                                initScriptHandler = WebViewCompat.addDocumentStartJavaScript(target, initScript, setOf("*"))
                                initScriptApplied = true
                            }
                        }
                        if (isSoftware) {
                            target.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        }
                        target.setBackgroundColor(if (mode == "extract" || mode == "pdf") Color.WHITE else Color.TRANSPARENT)
                        target.isVerticalScrollBarEnabled = false
                        target.isHorizontalScrollBarEnabled = false
                        target.overScrollMode = View.OVER_SCROLL_NEVER
                        target.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            // Avoid fractional offscreen rasterization tile seams on dark SVG/CSS cards;
                            // enable offscreenPreRaster only for full-page scroll extract/pdf modes.
                            offscreenPreRaster = (mode == "extract" || mode == "pdf")
                            databaseEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            allowContentAccess = false
                            allowFileAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                            cacheMode = WebSettings.LOAD_DEFAULT
                            // Lock 1:1 CSS viewport matching (width / dpr) x (height / dpr) with zero zoom/autosizing distortion.
                            // (Never call setInitialScale(100) per AGENTS.md §5!)
                            useWideViewPort = false
                            loadWithOverviewMode = false
                            layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                            textZoom = 100
                            setSupportZoom(false)
                            builtInZoomControls = false
                            if (userAgent != null) userAgentString = userAgent
                        }
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
                            runCatching {
                                WebViewCompat.setWebViewRenderProcessClient(
                                    target,
                                    object : WebViewRenderProcessClient() {
                                        override fun onRenderProcessUnresponsive(
                                            view: WebView,
                                            renderer: WebViewRenderProcess?,
                                        ) {
                                            val msg = "WebView 渲染进程无响应，已自动终止以防止死锁。"
                                            callbacksRef.get()?.loadError?.compareAndSet(null, msg)
                                            hostRef.get()?.markDead(msg)
                                            callbacksRef.get()?.loadLatch?.countDown()
                                            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
                                                runCatching { renderer?.terminate() }
                                            }
                                        }

                                        override fun onRenderProcessResponsive(
                                            view: WebView,
                                            renderer: WebViewRenderProcess?,
                                        ) = Unit
                                    },
                                )
                            }
                        }
                        target.webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                                if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                    callbacksRef.get()?.recordError(msg.message())
                                }
                                return true
                            }
                        }
                        target.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean = HeadlessBrowserEngine.shouldBlockNavigationUrl(
                                rawUrl = request.url?.toString(),
                                allowLocalSchemes = false,
                            )

                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest,
                            ): WebResourceResponse? {
                                val cb = callbacksRef.get() ?: return super.shouldInterceptRequest(view, request)
                                WebViewLocalMediaResponder.intercept(
                                    context = appContext,
                                    request = request,
                                    baseDir = cb.localBaseDir,
                                    allowLocalMedia = cb.allowLocalMedia,
                                    requestCwd = cb.requestCwd,
                                )?.let { return it }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageStarted(view: WebView, startedUrl: String?, favicon: Bitmap?) {
                                val cb = callbacksRef.get() ?: return
                                if (startedUrl != null && startedUrl != "about:blank") {
                                    cb.startedRealLoad.set(true)
                                }
                            }

                            override fun onPageFinished(view: WebView, finishedUrl: String?) {
                                val cb = callbacksRef.get() ?: return
                                if (cb.ignoreAboutBlank.get() && !cb.startedRealLoad.get() && finishedUrl == "about:blank") return
                                cb.loadLatch.countDown()
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError,
                            ) {
                                val cb = callbacksRef.get() ?: return
                                val errText = "页面加载失败（${error.errorCode}）：${error.description}"
                                if (request.isForMainFrame) {
                                    cb.loadError.compareAndSet(null, errText)
                                    cb.loadLatch.countDown()
                                } else {
                                    cb.recordError("Subresource error (${request.url}): ${error.errorCode} ${error.description}")
                                }
                            }

                            override fun onReceivedHttpError(
                                view: WebView,
                                request: WebResourceRequest,
                                errorResponse: WebResourceResponse,
                            ) {
                                val cb = callbacksRef.get() ?: return
                                val status = errorResponse.statusCode
                                if (status >= 400) {
                                    if (request.isForMainFrame) cb.mainHttpStatus.set(status)
                                    cb.recordError("HTTP $status ${errorResponse.reasonPhrase} (${request.url})")
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                val msg = "WebView 渲染进程异常终止（didCrash=${detail.didCrash()}）。"
                                callbacksRef.get()?.loadError?.compareAndSet(null, msg)
                                val currentHost = hostRef.getAndSet(null)
                                if (currentHost != null) {
                                    currentHost.markDead(msg)
                                    destroyWebHostOnMain(currentHost)
                                } else {
                                    runCatching { view.destroy() }
                                }
                                callbacksRef.get()?.loadLatch?.countDown()
                                return true
                            }
                        }
                    }

                    var webView = WebView(displayCtx)
                    wv = webView
                    configureWebView(webView, isSoftware = vDisplay == null)

                    if (vDisplay != null && activeActivity != null) {
                        val pres = object : Presentation(activeActivity, vDisplay!!.display) {}
                        // True transparent Presentation window (removes Material Dialog #303030 opaque
                        // backdrop & dim flag that caused dark-card edge seams and ruined transparent PNGs).
                        pres.window?.apply {
                            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                            setFormat(PixelFormat.TRANSLUCENT)
                            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                        }
                        val container = FrameLayout(displayCtx).apply {
                            setBackgroundColor(Color.TRANSPARENT)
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
                            synchronized(readerLock) {
                                runCatching { reader?.setOnImageAvailableListener(null, null) }
                                runCatching { reader?.close() }
                                lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                            }
                            runCatching { readerThread?.quitSafely() }
                            fallbackReason = "presentation_failed"
                            vDisplay = null
                            reader = null
                            readerThread = null
                            presentation = null

                            val swCtx = createPinnedDensityContext(appContext, densityDpi)
                            webView = WebView(swCtx)
                            wv = webView
                            configureWebView(webView, isSoftware = true)
                            layoutWebViewSoftware(webView, width, height)
                        }
                    } else {
                        layoutWebViewSoftware(webView, width, height)
                    }

                    val createdHost = OffscreenWebHost(
                        webView = webView,
                        virtualDisplay = vDisplay,
                        presentation = presentation,
                        imageReader = reader,
                        readerThread = readerThread,
                        readerLock = readerLock,
                        lastHardwareFrame = lastHardwareFrame,
                        imageWaitLatch = imageWaitLatch,
                        frameSeq = frameSeq,
                        fallbackReason = fallbackReason,
                        initScriptApplied = initScriptApplied,
                        initScriptHandler = initScriptHandler,
                        msgBridge = msgBridge,
                        supportsWebMessageListener = supportsWebMsg,
                        width = width,
                        height = height,
                        densityDpi = densityDpi,
                        activityIdentity = activeActivityId,
                        reusable = canUseWarmPool,
                        callbacksRef = callbacksRef,
                    )
                    hostRef.set(createdHost)

                    if (pipelineClosed.get() || job.isCancelled) {
                        hostRef.getAndSet(null)?.let { destroyWebHostOnMain(it) }
                        loadLatch.countDown()
                        return@post
                    }

                    loadContentIntoWebView(webView, url, baseUrlOverride, headers, sourceFile, localHtmlText, htmlInline, localBaseDir)
                } catch (error: Throwable) {
                    runCatching { presentation?.dismiss() }
                    runCatching { vDisplay?.release() }
                    synchronized(readerLock) {
                        runCatching { reader?.setOnImageAvailableListener(null, null) }
                        runCatching { reader?.close() }
                        lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                    }
                    runCatching { readerThread?.quitSafely() }
                    runCatching { wv?.destroy() }
                    loadError.compareAndSet(null, error.message ?: "WebView init failed")
                    loadLatch.countDown()
                }
            }

            val loadDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WEB_LOAD_TIMEOUT_MS)
            var pageLoaded = false
            while (!job.isCancelled) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(loadDeadlineNs - System.nanoTime())
                if (remainingMs <= 0L) break
                if (loadLatch.await(remainingMs.coerceAtMost(200L), TimeUnit.MILLISECONDS)) {
                    pageLoaded = true
                    break
                }
            }
            if (job.isCancelled) return JSONObject()
            if (!pageLoaded) throw IllegalStateException("WebView 加载页面超时（20s）。")
            loadError.get()?.let { throw IllegalStateException(it) }

            val host = hostRef.get() ?: throw IllegalStateException("WebView 初始化失败。")
            ensureWebHostAlive(host, loadError)

            if (waitMs > 0L) {
                if (!sleepCancellable(waitMs, job, host)) return JSONObject()
            }
            ensureWebHostAlive(host, loadError)

            if (waitForSelector != null) {
                waitForDomSelector(host, waitForSelector, timeoutMs = 10_000L, job = job)
            }
            if (job.isCancelled) return JSONObject()
            ensureWebHostAlive(host, loadError)

            if (mode == "extract") {
                job.updateProgress(60, "extracting_dom")
                val jsEvalOut = if (evalJs != null) evalJsAsyncAware(host, evalJs, timeoutMs = 10_000L) else null
                if (job.isCancelled) return JSONObject()
                ensureWebHostAlive(host, loadError)

                val extractScript = """
                    (() => {
                      const links = Array.from(document.querySelectorAll('a[href]')).slice(0, 200).map(a => ({
                        text: (a.innerText || '').trim().slice(0, 160),
                        href: a.href
                      })).filter(x => x.href);
                      return JSON.stringify({
                        title: document.title || '',
                        url: location.href,
                        text: (document.body ? document.body.innerText : '') || '',
                        links: links,
                        html: ${if (includeHtml) "document.documentElement.outerHTML" else "null"}
                      });
                    })()
                """.trimIndent()
                val rawJson = evalJsSync(host, extractScript)
                val parsed = parseEvaluatedJsonObject(rawJson)
                val finalUrl = parsed.optString("url").ifEmpty { url }

                val out = JSONObject().apply {
                    put("mode", "extract")
                    put("hardware", host.isHardware)
                    put("dpr", dpr)
                    put("cssWidth", cssWidth)
                    put("cssHeight", cssHeight)
                    put("url", finalUrl)
                    put("title", parsed.optString("title"))
                    put("text", parsed.optString("text"))
                    put("links", parsed.optJSONArray("links") ?: JSONArray())
                    if (includeHtml && !parsed.isNull("html")) put("html", parsed.optString("html"))
                    if (jsEvalOut != null) put("jsResult", jsEvalOut)
                    mainHttpStatus.get()?.let { put("httpStatus", it) }
                    val cookieQueryUrl = resolveCookieGetUrl(cookiesSpec, finalUrl)
                    if (cookieQueryUrl != null) {
                        val cm = CookieManager.getInstance()
                        cm.flush()
                        put("cookies", cm.getCookie(cookieQueryUrl) ?: "")
                    }
                    synchronized(consoleErrors) {
                        if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                    }
                }

                if (outFile != null) {
                    if (job.isCancelled) return JSONObject()
                    job.updateProgress(85, "capturing_screenshot")
                    awaitVisualStateCommit(host, job)
                    val seqAfterCommit = host.frameSeq.get()
                    val bmp = captureHostBitmap(host, width, height, reusable = null, minFrameSeq = seqAfterCommit, job = job)
                    try {
                        writeCompressedBitmap(bmp, outFile, imageFormat, quality)
                    } finally {
                        bmp.recycle()
                    }
                    out.put("screenshotPath", MediaPathResolver.toGuestPath(context, outFile))
                    out.put("screenshotBytes", outFile.length())
                }
                return out
            }

            if (frameSpecs.isNotEmpty()) {
                if (requireHardware && !host.isHardware) {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.UNSUPPORTED,
                            "web_render 要求硬件加速渲染，但当前无法创建硬件 VirtualDisplay（原因：${host.fallbackReason ?: "unknown"}）。请保持应用在前台后重试。",
                        ),
                    )
                }
                if (evalJs != null) evalJsAsyncAware(host, evalJs, timeoutMs = 10_000L)
                val outFrames = JSONArray()
                val total = frameSpecs.size
                for ((idx, fSpec) in frameSpecs.withIndex()) {
                    if (job.isCancelled) return JSONObject()
                    ensureWebHostAlive(host, loadError)
                    if (fSpec.evalJs != null) evalJsAsyncAware(host, fSpec.evalJs, timeoutMs = 10_000L)
                    if (fSpec.timeMs > 0L) {
                        stepWebClockAndWaitFrame(host, fSpec.timeMs, job, waitForRaf = true)
                    } else {
                        waitNextAnimationFrame(host, job)
                    }
                    if (fSpec.waitMs > 0L) {
                        if (!sleepCancellable(fSpec.waitMs, job, host)) return JSONObject()
                    }
                    awaitVisualStateCommit(host, job)
                    val seqAfterCommit = host.frameSeq.get()
                    val bmp = captureHostBitmap(host, width, height, reusable = null, minFrameSeq = seqAfterCommit, job = job)
                    try {
                        writeCompressedBitmap(bmp, fSpec.outputFile, fSpec.imageFormat, fSpec.quality)
                    } finally {
                        bmp.recycle()
                    }
                    outFrames.put(
                        JSONObject()
                            .put("index", idx)
                            .put("timeMs", fSpec.timeMs)
                            .put("format", normalizeImageFormat(fSpec.imageFormat))
                            .put("path", MediaPathResolver.toGuestPath(context, fSpec.outputFile))
                            .put("hostPath", fSpec.outputFile.absolutePath)
                            .put("width", width)
                            .put("height", height)
                            .put("bytes", fSpec.outputFile.length()),
                    )
                    job.updateProgress((((idx + 1) * 95) / total).coerceIn(1, 95), "frame_${idx + 1}/$total")
                }
                keepHostWarm = canUseWarmPool
                return JSONObject().apply {
                    put("mode", "frames")
                    put("hardware", host.isHardware)
                    put("reusedWarmWebView", reusedWarmHost)
                    put("dpr", dpr)
                    put("cssWidth", cssWidth)
                    put("cssHeight", cssHeight)
                    put("width", width)
                    put("height", height)
                    put("count", outFrames.length())
                    put("frames", outFrames)
                    synchronized(consoleErrors) {
                        if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                    }
                }
            }

            val targetFile = requireNotNull(outFile) { "缺少输出文件路径。" }
            if (mode == "pdf") {
                job.updateProgress(50, "rendering_pdf")
                if (evalJs != null) evalJsAsyncAware(host, evalJs, timeoutMs = 10_000L)
                waitNextAnimationFrame(host, job)
                if (job.isCancelled) return JSONObject()
                ensureWebHostAlive(host, loadError)

                val docMetrics = parseEvaluatedJsonObject(
                    evalJsSync(
                        host,
                        "JSON.stringify({ h: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0, window.innerHeight||$cssHeight), vh: window.innerHeight||$cssHeight })",
                    ),
                )
                val scrollH = docMetrics.optDouble("h", cssHeight.toDouble())
                val viewH = docMetrics.optDouble("vh", cssHeight.toDouble()).coerceAtLeast(1.0)
                val pxPerCss = height.toDouble() / viewH
                val docHeightPx = Math.round(scrollH * pxPerCss).toInt().coerceAtLeast(height)

                val pdfMeta = WebViewPdfExporter.export(
                    webView = host.webView,
                    viewportWidthPx = width,
                    documentHeightPx = docHeightPx,
                    outFile = targetFile,
                    options = pdfOptions,
                    viewportHeightPx = height,
                    scrollToY = { targetYPx ->
                        val targetCssY = Math.round(targetYPx / pxPerCss).toInt()
                        evalJsSync(host, "window.scrollTo({left:0,top:$targetCssY,behavior:'instant'})")
                        waitNextAnimationFrame(host, job)
                    },
                )
                return JSONObject().apply {
                    put("mode", "pdf")
                    put("format", "pdf")
                    put("dpr", dpr)
                    put("cssWidth", cssWidth)
                    put("cssHeight", cssHeight)
                    put("path", MediaPathResolver.toGuestPath(context, targetFile))
                    put("hostPath", targetFile.absolutePath)
                    put("pages", pdfMeta.optInt("pages", 1))
                    put("pageWidthPt", pdfMeta.optInt("pageWidthPt"))
                    put("pageHeightPt", pdfMeta.optInt("pageHeightPt"))
                    put("truncated", pdfMeta.optBoolean("truncated", false))
                    put("bytes", targetFile.length())
                    mainHttpStatus.get()?.let { put("httpStatus", it) }
                    synchronized(consoleErrors) {
                        if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                    }
                }
            }

            if (mode != "video") {
                if (requireHardware && !host.isHardware) {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.UNSUPPORTED,
                            "web_render 要求硬件加速渲染，但当前无法创建硬件 VirtualDisplay（原因：${host.fallbackReason ?: "unknown"}）。请保持应用在前台后重试。",
                        ),
                    )
                }
                job.updateProgress(40, "capturing_image")
                if (evalJs != null) evalJsAsyncAware(host, evalJs, timeoutMs = 10_000L)
                if (timeMs > 0L) {
                    stepWebClockAndWaitFrame(host, timeMs, job, waitForRaf = true)
                } else {
                    waitNextAnimationFrame(host, job)
                }
                if (job.isCancelled) return JSONObject()
                ensureWebHostAlive(host, loadError)
                awaitVisualStateCommit(host, job)
                val seqAfterCommit = host.frameSeq.get()

                val bmp = captureHostBitmap(host, width, height, reusable = null, minFrameSeq = seqAfterCommit, job = job)
                try {
                    writeCompressedBitmap(bmp, targetFile, imageFormat, quality)
                } finally {
                    bmp.recycle()
                }
                keepHostWarm = canUseWarmPool
                return JSONObject().apply {
                    put("mode", "image")
                    put("format", normalizeImageFormat(imageFormat))
                    put("hardware", host.isHardware)
                    put("reusedWarmWebView", reusedWarmHost)
                    put("dpr", dpr)
                    put("cssWidth", cssWidth)
                    put("cssHeight", cssHeight)
                    put("renderer", if (host.isHardware) "hardware" else if (preferHardware) "software_fallback" else "software")
                    if (host.fallbackReason != null) {
                        put("fallbackReason", host.fallbackReason)
                        put("warning", "硬件渲染不可用（${host.fallbackReason}），已降级为 CPU 软件渲染；WebGL / Three.js 场景可能黑屏。")
                    }
                    if (initScript != null) put("initScriptApplied", host.initScriptApplied)
                    put("path", MediaPathResolver.toGuestPath(context, targetFile))
                    put("hostPath", targetFile.absolutePath)
                    put("width", width)
                    put("height", height)
                    put("bytes", targetFile.length())
                    mainHttpStatus.get()?.let { put("httpStatus", it) }
                    synchronized(consoleErrors) {
                        if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                    }
                }
            }

            if (requireHardware && !host.isHardware) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.UNSUPPORTED,
                        "web_render 要求硬件加速渲染，但当前无法创建硬件 VirtualDisplay（原因：${host.fallbackReason ?: "unknown"}）。请保持应用在前台后重试。",
                    ),
                )
            }
            if (evalJs != null) evalJsAsyncAware(host, evalJs, timeoutMs = 10_000L)
            if (job.isCancelled) return JSONObject()
            ensureWebHostAlive(host, loadError)

            val stepHelperScript = if (host.supportsWebMessageListener) {
                buildWebStepHelperScript(WEB_MSG_BRIDGE_NAME, host.msgBridge.secret).also { helper ->
                    evalJsSync(host, "$helper;1;")
                }
            } else {
                null
            }
            if (job.isCancelled) return JSONObject()
            ensureWebHostAlive(host, loadError)

            val totalFrames = Math.round(durationMs * fps / 1000.0).toInt().coerceAtLeast(1)
            val swFrameBmp = if (host.isHardware) null else Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val swCanvas = swFrameBmp?.let { Canvas(it) }
            var webExtInput: EglSurfaceBlitter.ExternalSurfaceInput? = null
            val detachWebSurface = {
                if (webExtInput != null) {
                    runCatching { host.virtualDisplay?.setSurface(host.imageReader?.surface) }
                    webExtInput = null
                }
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
                    outFile = targetFile,
                    job = job,
                    onBeforeBlitterRelease = detachWebSurface,
                ) { blitter, frameIndex, presentationTimeUs, encWidth, encHeight ->
                    ensureWebHostAlive(host, loadError)
                    val tMs = presentationTimeUs / 1000L
                    if (host.isHardware) {
                        val ext = webExtInput ?: blitter.createExternalInputSurface(encWidth, encHeight).also { created ->
                            webExtInput = created
                            host.virtualDisplay?.setSurface(created.surface)
                            mainHandler.post { if (!host.isDead) runCatching { host.webView.invalidate() } }
                        }
                        val (prevSeq, firstLatch) = ext.armWaiter()
                        val unchanged = stepWebClockAndWaitFrame(
                            host = host,
                            timeMs = tMs,
                            job = job,
                            stepHelperScript = stepHelperScript,
                            waitForRaf = false,
                        )
                        if (job.isCancelled) {
                            ext.disarmWaiter(firstLatch)
                            return@encodeSurfaceFrames
                        }
                        ensureWebHostAlive(host, loadError)
                        if (unchanged && prevSeq > 0L) {
                            ext.disarmWaiter(firstLatch)
                        } else {
                            val schedule = webFrameWaitScheduleMs(hasReceivedAnyFrame = prevSeq > 0L)
                            var arrived = ext.awaitFrame(prevSeq, firstLatch, schedule[0])
                            var attempt = 1
                            while (!arrived && attempt < schedule.size && !job.isCancelled && !host.isDead) {
                                val retryLatch = ext.armRetryWaiter()
                                mainHandler.post { if (!host.isDead) runCatching { host.webView.invalidate() } }
                                arrived = ext.awaitFrame(prevSeq, retryLatch, schedule[attempt])
                                attempt++
                            }
                        }
                        blitter.drawExternalTexture(ext, presentationTimeUs)
                    } else {
                        val unchanged = stepWebClockAndWaitFrame(
                            host = host,
                            timeMs = tMs,
                            job = job,
                            stepHelperScript = stepHelperScript,
                            waitForRaf = false,
                        )
                        if (job.isCancelled) return@encodeSurfaceFrames
                        ensureWebHostAlive(host, loadError)
                        val bmp = requireNotNull(swFrameBmp)
                        if (!unchanged || frameIndex == 0) {
                            drawWebViewIntoCanvas(host, bmp, requireNotNull(swCanvas))
                        }
                        blitter.drawBitmap(bmp, presentationTimeUs)
                    }
                }
            } finally {
                detachWebSurface()
                swFrameBmp?.recycle()
            }

            return JSONObject().apply {
                put("mode", "video")
                put("hardware", host.isHardware)
                put("dpr", dpr)
                put("cssWidth", cssWidth)
                put("cssHeight", cssHeight)
                put("renderer", if (host.isHardware) "hardware_zero_copy" else if (preferHardware) "software_fallback" else "software")
                if (host.fallbackReason != null) {
                    put("fallbackReason", host.fallbackReason)
                    put("warning", "硬件渲染不可用（${host.fallbackReason}），已降级为 CPU 软件渲染；WebGL / Three.js 场景可能黑屏，请保持应用在前台。")
                }
                if (initScript != null) put("initScriptApplied", host.initScriptApplied)
                put("codec", encodeResult.mime)
                put("path", MediaPathResolver.toGuestPath(context, targetFile))
                put("hostPath", targetFile.absolutePath)
                put("width", encodeResult.width)
                put("height", encodeResult.height)
                put("fps", fps)
                put("durationMs", durationMs)
                put("frames", encodeResult.writtenFrames)
                put("bytes", targetFile.length())
                mainHttpStatus.get()?.let { put("httpStatus", it) }
                synchronized(consoleErrors) {
                    if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                }
            }
        } finally {
            pipelineClosed.set(true)
            runCatching { CookieManager.getInstance().flush() }
            returnOrDestroyWebHost(
                hostRef.getAndSet(null),
                allowReuse = keepHostWarm && !job.isCancelled,
                resetToBlank = resetWarmToBlank,
            )
        }
    }

    private fun createPinnedDensityContext(base: Context, densityDpi: Int): Context {
        val cfg = Configuration(base.resources.configuration).apply {
            this.densityDpi = densityDpi
            this.fontScale = 1.0f
        }
        return base.createConfigurationContext(cfg)
    }

    private fun loadContentIntoWebView(
        webView: WebView,
        url: String,
        baseUrlOverride: String?,
        headers: Map<String, String>,
        sourceFile: File?,
        localHtmlText: String?,
        htmlInline: String,
        localBaseDir: File?,
    ) {
        when {
            sourceFile != null -> {
                val baseUrl = baseUrlOverride ?: "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX"
                webView.loadDataWithBaseURL(baseUrl, localHtmlText.orEmpty(), "text/html", "UTF-8", baseUrl)
            }
            htmlInline.isNotEmpty() -> {
                val baseUrl = baseUrlOverride ?: if (localBaseDir != null) {
                    "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX"
                } else {
                    "https://$LOCAL_ASSET_DOMAIN/"
                }
                webView.loadDataWithBaseURL(baseUrl, htmlInline, "text/html", "UTF-8", baseUrl)
            }
            url.isNotEmpty() -> {
                if (headers.isNotEmpty()) webView.loadUrl(url, headers) else webView.loadUrl(url)
            }
            else -> {
                webView.loadUrl("about:blank")
            }
        }
    }

    /** Supports both `cookies: { get: true }` and `cookies: { get: "https://example.com" }`. */
    internal fun resolveCookieGetUrl(cookiesSpec: JSONObject?, fallbackUrl: String): String? {
        if (cookiesSpec == null || !cookiesSpec.has("get")) return null
        return resolveCookieGetValue(cookiesSpec.opt("get"), fallbackUrl)
    }

    internal fun resolveCookieGetValue(raw: Any?, fallbackUrl: String): String? = when (raw) {
        is Boolean -> if (raw && fallbackUrl.isNotEmpty()) fallbackUrl else null
        is String -> raw.trim().takeIf { it.isNotEmpty() } ?: fallbackUrl.takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun layoutWebViewSoftware(wv: WebView, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        wv.measure(wSpec, hSpec)
        wv.layout(0, 0, width, height)
    }

    private fun ensureWebHostAlive(host: OffscreenWebHost, loadError: AtomicReference<String?>) {
        if (host.isDead) {
            throw IllegalStateException(host.fatalError ?: loadError.get() ?: "WebView 渲染进程已终止。")
        }
    }

    private fun captureHostBitmap(
        host: OffscreenWebHost,
        width: Int,
        height: Int,
        reusable: Bitmap?,
        minFrameSeq: Long = -1L,
        job: MediaJobManager.JobHandle,
    ): Bitmap {
        if (host.isHardware && !host.isDead) {
            // Only wait if a new compositor frame hasn't already landed since minFrameSeq.
            if (minFrameSeq < 0L || host.frameSeq.get() <= minFrameSeq) {
                val imgLatch = CountDownLatch(1)
                host.imageWaitLatch.set(imgLatch)
                try {
                    if (minFrameSeq < 0L || host.frameSeq.get() <= minFrameSeq) {
                        mainHandler.post {
                            if (!host.isDead) runCatching { host.webView.invalidate() }
                        }
                        imgLatch.await(300L, TimeUnit.MILLISECONDS)
                    }
                } finally {
                    host.imageWaitLatch.compareAndSet(imgLatch, null)
                }
            }

            synchronized(host.readerLock) {
                val cached = host.lastHardwareFrame.get()
                if (cached != null && !cached.isRecycled) {
                    val out = if (reusable != null && !reusable.isRecycled && reusable.width == width && reusable.height == height) {
                        reusable
                    } else {
                        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    }
                    val canvas = Canvas(out)
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    canvas.drawBitmap(cached, Rect(0, 0, cached.width, cached.height), Rect(0, 0, width, height), null)
                    return out
                }
            }
        }

        val bmp = if (reusable != null && !reusable.isRecycled && reusable.width == width && reusable.height == height) {
            reusable
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        val canvas = Canvas(bmp)
        drawWebViewIntoCanvas(host, bmp, canvas)
        return bmp
    }

    /**
     * Builds the reusable per-render JavaScript frame-stepping helper (`window.__piStepFrame`).
     * Injected once after page load so V8 does not re-parse a closure on every frame, awaits
     * Promises returned by `window.__renderAt(timeMs)`, signals `'unchanged'` on strict `false`,
     * and posts immediately without an extra `requestAnimationFrame` VSync round-trip.
     */
    internal fun buildWebStepHelperScript(bridgeName: String, secret: String): String {
        val secretJson = JSONObject.quote(secret)
        return """
            window.$WEB_STEP_HELPER_FN = async function(tMs, token) {
              let unchanged = false;
              try {
                if (typeof window.__renderAt === 'function') {
                  const r = window.__renderAt(tMs);
                  const v = (r && typeof r.then === 'function') ? await r : r;
                  if (v === false) unchanged = true;
                }
              } catch (_) {}
              if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') {
                window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: token, payload: unchanged ? 'unchanged' : 'ok' }));
              }
            };
        """.trimIndent()
    }

    /**
     * Steps `window.__renderAt(timeMs)` (awaiting Promises if any) via the pre-injected helper and
     * returns `true` when the page explicitly returned `false` (indicating no visual change from the
     * previous frame). When [waitForRaf] is false (video loop), skips the extra `requestAnimationFrame`
     * hop so `SurfaceTexture.onFrameAvailable` serves as the single authoritative frame-commit signal.
     */
    private fun stepWebClockAndWaitFrame(
        host: OffscreenWebHost,
        timeMs: Long,
        job: MediaJobManager.JobHandle,
        stepHelperScript: String? = null,
        waitForRaf: Boolean = false,
    ): Boolean {
        if (job.isCancelled || host.isDead) return false
        if (!host.supportsWebMessageListener) {
            val unchanged = stepWebClock(host, timeMs)
            if (!unchanged) sleepCancellable(16L, job, host)
            return unchanged
        }
        val (token, latch, valueRef) = host.msgBridge.register()
        val tokenJson = JSONObject.quote(token)
        val helper = stepHelperScript ?: buildWebStepHelperScript(WEB_MSG_BRIDGE_NAME, host.msgBridge.secret)
        val invokeShort = "typeof window.$WEB_STEP_HELPER_FN==='function'?(window.$WEB_STEP_HELPER_FN($timeMs,$tokenJson),1):0"
        val reinjectAndInvoke = "$helper\nwindow.$WEB_STEP_HELPER_FN($timeMs,$tokenJson);"
        try {
            mainHandler.post {
                if (host.isDead || job.isCancelled) {
                    latch.countDown()
                    return@post
                }
                runCatching {
                    host.webView.evaluateJavascript(invokeShort) { res ->
                        if (res != "1" && !host.isDead && !job.isCancelled) {
                            // First invocation (image mode) or page navigated/reloaded mid-render: inject and run.
                            runCatching { host.webView.evaluateJavascript(reinjectAndInvoke, null) }
                                .onFailure { latch.countDown() }
                        }
                    }
                }.onFailure { latch.countDown() }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(4L)
            while (!job.isCancelled && !host.isDead) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) break
                if (latch.await(remainingMs.coerceAtMost(100L), TimeUnit.MILLISECONDS)) break
            }
        } finally {
            host.msgBridge.remove(token)
        }
        val unchanged = valueRef.get() == "unchanged"
        if (waitForRaf && !unchanged && !job.isCancelled && !host.isDead) {
            waitNextAnimationFrame(host, job)
        }
        return unchanged
    }

    /**
     * Synchronize with Chromium's compositor via official Android API 23+
     * [WebView.postVisualStateCallback] so pending image uploads and DOM paints are committed
     * before static screenshot capture (not used inside the 30fps video render loop).
     */
    private fun awaitVisualStateCommit(host: OffscreenWebHost, job: MediaJobManager.JobHandle, timeoutMs: Long = 1_500L) {
        if (host.isDead || job.isCancelled) return
        val latch = CountDownLatch(1)
        val reqId = visualStateSeq.getAndIncrement()
        mainHandler.post {
            if (host.isDead || job.isCancelled || !host.webView.isAttachedToWindow) {
                latch.countDown()
                return@post
            }
            runCatching {
                host.webView.postVisualStateCallback(
                    reqId,
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (requestId == reqId) latch.countDown()
                        }
                    },
                )
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun waitNextAnimationFrame(host: OffscreenWebHost, job: MediaJobManager.JobHandle) {
        if (job.isCancelled || host.isDead) return
        if (!host.supportsWebMessageListener) {
            sleepCancellable(18L, job, host)
            return
        }
        val (token, latch, _) = host.msgBridge.register()
        val secretJson = JSONObject.quote(host.msgBridge.secret)
        val tokenJson = JSONObject.quote(token)
        val script = """
            (() => {
              const done = () => {
                if (window.$WEB_MSG_BRIDGE_NAME && typeof window.$WEB_MSG_BRIDGE_NAME.postMessage === 'function') {
                  window.$WEB_MSG_BRIDGE_NAME.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload: 'ok' }));
                }
              };
              if (typeof requestAnimationFrame === 'function') {
                requestAnimationFrame(done);
              } else {
                setTimeout(done, 16);
              }
            })();
        """.trimIndent()
        try {
            mainHandler.post {
                if (host.isDead || job.isCancelled) {
                    latch.countDown()
                    return@post
                }
                runCatching { host.webView.evaluateJavascript(script, null) }.onFailure { latch.countDown() }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L)
            while (!job.isCancelled && !host.isDead) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) break
                if (latch.await(remainingMs.coerceAtMost(100L), TimeUnit.MILLISECONDS)) break
            }
        } finally {
            host.msgBridge.remove(token)
        }
    }

    /** Pure-Kotlin RFC 8259 + JS-safe string literal quoting (works identically on Android & JVM tests). */
    internal fun jsonStringLiteral(raw: String): String = buildString(raw.length + 2) {
        append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    /**
     * Builds an async-aware JavaScript wrapper that compiles [script] via `AsyncFunction` BEFORE
     * executing it:
     *  1. Tries single-expression evaluation (both raw and with trailing `;` stripped) so
     *     `({ a: 1 });`, `document.title;`, and `await fetch(...);` return their value directly.
     *  2. For multi-statement scripts without `return`/`await` (e.g. `const x = 1; ({ a: x });`),
     *     evaluates inside a block-scoped indirect `eval` so the last expression's completion value
     *     is returned without leaking `const`/`let` into the global scope.
     *  3. For scripts using `return` or `await`, executes via compiled `AsyncFunction`.
     *  4. Safely serializes non-JSON return values (e.g. BigInt / circular objects / DOM nodes).
     */
    internal fun buildAsyncEvalWrapper(
        bridgeName: String,
        secret: String,
        token: String,
        script: String,
    ): String {
        val secretJson = jsonStringLiteral(secret)
        val tokenJson = jsonStringLiteral(token)
        val scriptJson = jsonStringLiteral(script)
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
                  try {
                    __fn = new __AF('return (\n' + __trimmedExpr + '\n);');
                  } catch (_) {}
                }
                if (!__fn) {
                  try {
                    __fn = new __AF(__src);
                    if (!/\b(return|await)\b/.test(__src)) {
                      __useBlockEval = true;
                    }
                  } catch (__syntaxErr2) {
                    __send(JSON.stringify({ error: 'SyntaxError: ' + String(__syntaxErr2 && __syntaxErr2.message ? __syntaxErr2.message : __syntaxErr2) }));
                    return;
                  }
                }
              }
              try {
                let __v;
                if (__useBlockEval) {
                  try {
                    __v = await (0, eval)('{\n' + __src + '\n}');
                  } catch (__evalErr) {
                    if (__evalErr instanceof SyntaxError) {
                      __v = await __fn();
                    } else {
                      throw __evalErr;
                    }
                  }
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

    /** Evaluates JavaScript with full Promise/async-await support via WebMessageListener when available. */
    private fun evalJsAsyncAware(host: OffscreenWebHost, script: String, timeoutMs: Long): String {
        if (host.isDead) return "null"
        if (!host.supportsWebMessageListener) {
            return evalJsSync(host, script)
        }
        val (token, latch, valueRef) = host.msgBridge.register()
        val wrapped = buildAsyncEvalWrapper(WEB_MSG_BRIDGE_NAME, host.msgBridge.secret, token, script)
        return try {
            mainHandler.post {
                if (host.isDead) {
                    latch.countDown()
                    return@post
                }
                runCatching { host.webView.evaluateJavascript(wrapped, null) }.onFailure { latch.countDown() }
            }
            val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                JSONObject().put("error", "JavaScript 执行超时（${timeoutMs}ms）。").toString()
            } else {
                valueRef.get()
            }
        } finally {
            host.msgBridge.remove(token)
        }
    }

    private fun waitForDomSelector(
        host: OffscreenWebHost,
        selector: String,
        timeoutMs: Long,
        job: MediaJobManager.JobHandle,
    ) {
        val escaped = JSONObject.quote(selector)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !job.isCancelled && !host.isDead) {
            val found = evalJsSync(host, "Boolean(document.querySelector($escaped))")
            if (found == "true") return
            if (!sleepCancellable(150L, job, host)) return
        }
    }

    private fun evalJsSync(host: OffscreenWebHost, script: String): String {
        if (host.isDead) return "null"
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference("null")
        mainHandler.post {
            if (host.isDead) {
                latch.countDown()
                return@post
            }
            runCatching {
                host.webView.evaluateJavascript(script) { value ->
                    resultRef.set(value ?: "null")
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(5, TimeUnit.SECONDS)
        return resultRef.get()
    }

    private fun parseEvaluatedJsonObject(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return JSONObject()
        return runCatching {
            val unwrapped = if (trimmed.startsWith("\"")) {
                JSONObject("{\"v\":$trimmed}").getString("v")
            } else {
                trimmed
            }
            JSONObject(unwrapped)
        }.getOrDefault(JSONObject())
    }

    private fun stepWebClock(host: OffscreenWebHost, timeMs: Long): Boolean {
        if (host.isDead) return false
        val latch = CountDownLatch(1)
        val unchanged = AtomicBoolean(false)
        val script = "typeof window.__renderAt === 'function' ? (window.__renderAt($timeMs) === false) : false;"
        mainHandler.post {
            if (host.isDead) {
                latch.countDown()
                return@post
            }
            runCatching {
                host.webView.evaluateJavascript(script) { value ->
                    if (value == "true") unchanged.set(true)
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(2, TimeUnit.SECONDS)
        return unchanged.get()
    }

    private fun drawWebViewIntoCanvas(host: OffscreenWebHost, bmp: Bitmap, canvas: Canvas) {
        if (host.isDead) return
        val latch = CountDownLatch(1)
        mainHandler.post {
            if (!host.isDead) {
                runCatching {
                    bmp.eraseColor(Color.TRANSPARENT)
                    host.webView.draw(canvas)
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun destroyWebHost(host: OffscreenWebHost?) {
        if (host == null) return
        host.markDead()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyWebHostOnMain(host)
        } else {
            mainHandler.post { destroyWebHostOnMain(host) }
        }
    }

    private fun destroyWebHostOnMain(host: OffscreenWebHost) {
        host.markDead()
        runCatching { host.webView.stopLoading() }
        runCatching { host.initScriptHandler?.remove() }
        if (host.supportsWebMessageListener) {
            runCatching { WebViewCompat.removeWebMessageListener(host.webView, WEB_MSG_BRIDGE_NAME) }
        }
        runCatching { (host.webView.parent as? ViewGroup)?.removeView(host.webView) }
        runCatching { host.presentation?.dismiss() }
        runCatching { host.virtualDisplay?.release() }
        synchronized(host.readerLock) {
            runCatching { host.imageReader?.setOnImageAvailableListener(null, null) }
            runCatching { host.imageReader?.close() }
            host.lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
        }
        runCatching { host.readerThread?.quitSafely() }
        runCatching { host.webView.destroy() }
    }

    private fun sleepCancellable(
        durationMs: Long,
        job: MediaJobManager.JobHandle,
        host: OffscreenWebHost? = null,
    ): Boolean {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs)
        while (!job.isCancelled && (host == null || !host.isDead)) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs <= 0L) return true
            Thread.sleep(remainingMs.coerceAtMost(50L))
        }
        return false
    }

    // --------------------------------------------------- MediaCodec + Muxer + EGL ----

    private fun configureVideoEncoder(
        preferredMime: String,
        requestedWidth: Int,
        requestedHeight: Int,
        fps: Int,
        bitrate: Int,
        bitrateMode: Int?,
        iFrameIntervalSec: Int,
    ): ConfiguredEncoder {
        val candidates = if (preferredMime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        var lastError: Throwable? = null
        for (mime in candidates) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(mime)
                val (encW, encH) = resolveEncoderDimensions(codec, mime, requestedWidth, requestedHeight)
                val encoderCaps = runCatching { codec.codecInfo.getCapabilitiesForType(mime)?.encoderCapabilities }.getOrNull()
                val format = MediaFormat.createVideoFormat(mime, encW, encH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    if (bitrateMode != null && (encoderCaps == null || encoderCaps.isBitrateModeSupported(bitrateMode))) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                        if (bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ) {
                            val qRange = encoderCaps?.qualityRange
                            val targetQ = if (qRange != null) {
                                (qRange.lower + ((qRange.upper - qRange.lower) * 0.80).toInt()).coerceIn(qRange.lower, qRange.upper)
                            } else {
                                80
                            }
                            setInteger(MediaFormat.KEY_QUALITY, targetQ)
                        }
                    }
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return ConfiguredEncoder(codec = codec, mime = mime, width = encW, height = encH)
            } catch (error: Throwable) {
                runCatching { codec?.release() }
                lastError = error
            }
        }
        throw IllegalStateException("无法创建或配置视频编码器：${lastError?.message ?: "unknown"}", lastError)
    }

    private fun resolveEncoderDimensions(
        codec: MediaCodec,
        mime: String,
        requestedWidth: Int,
        requestedHeight: Int,
    ): Pair<Int, Int> {
        val videoCaps = runCatching { codec.codecInfo.getCapabilitiesForType(mime)?.videoCapabilities }.getOrNull()
        if (videoCaps == null) {
            return alignDown(requestedWidth, 16, 64) to alignDown(requestedHeight, 16, 64)
        }
        val wAlign = videoCaps.widthAlignment.coerceAtLeast(2)
        val hAlign = videoCaps.heightAlignment.coerceAtLeast(2)
        val minW = videoCaps.supportedWidths.lower.coerceAtLeast(wAlign)
        val maxW = videoCaps.supportedWidths.upper.coerceAtLeast(minW)
        val minH = videoCaps.supportedHeights.lower.coerceAtLeast(hAlign)
        val maxH = videoCaps.supportedHeights.upper.coerceAtLeast(minH)

        var w = alignDown(requestedWidth.coerceIn(minW, maxW), wAlign, minW)
        var h = alignDown(requestedHeight.coerceIn(minH, maxH), hAlign, minH)
        if (videoCaps.isSizeSupported(w, h)) return w to h

        val fallbackCaps = listOf(1920 to 1080, 1280 to 720, 960 to 540)
        for ((capLong, capShort) in fallbackCaps) {
            val targetMaxW = if (w >= h) capLong else capShort
            val targetMaxH = if (w >= h) capShort else capLong
            val scale = minOf(targetMaxW.toDouble() / w.toDouble(), targetMaxH.toDouble() / h.toDouble(), 1.0)
            val candW = alignDown((w * scale).toInt().coerceIn(minW, maxW), wAlign, minW)
            val candH = alignDown((h * scale).toInt().coerceIn(minH, maxH), hAlign, minH)
            if (videoCaps.isSizeSupported(candW, candH)) return candW to candH
        }
        w = alignDown(w, 16, minW)
        h = alignDown(h, 16, minH)
        return w to h
    }

    private fun alignDown(value: Int, alignment: Int, minValue: Int): Int {
        val step = alignment.coerceAtLeast(2)
        val aligned = (value / step) * step
        if (aligned >= minValue) return aligned
        return ((minValue + step - 1) / step) * step
    }

    private fun acquireVideoEncodeSlot(job: MediaJobManager.JobHandle): Boolean {
        while (!job.isCancelled) {
            if (videoEncodeSemaphore.tryAcquire(200L, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    /**
     * Wait schedule (ms per attempt) for zero-copy WebView VirtualDisplay commits.
     * - First frame (`hasReceivedAnyFrame == false`): generous 1000ms budget for WebGL/Three.js
     *   shader compilation before any buffer is latched into SurfaceTexture.
     * - Steady state (`hasReceivedAnyFrame == true`): 65ms + 55ms (120ms total). Because
     *   `stepWebClockAndWaitFrame` no longer waits for a redundant `requestAnimationFrame` hop,
     *   the first 65ms covers up to one 16.7ms VSync phase plus ~48ms of paint/GPU rasterization
     *   without penalizing legacy templates that do not return `false` on unchanged frames.
     */
    internal fun webFrameWaitScheduleMs(hasReceivedAnyFrame: Boolean): LongArray =
        if (hasReceivedAnyFrame) longArrayOf(65L, 55L) else longArrayOf(250L, 350L, 400L)

    private fun encodeSurfaceFrames(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        bitrateMode: Int?,
        iFrameIntervalSec: Int,
        videoMime: String,
        totalFrames: Int,
        outFile: File,
        job: MediaJobManager.JobHandle,
        onBeforeBlitterRelease: (() -> Unit)? = null,
        renderFrame: (blitter: EglSurfaceBlitter, frameIndex: Int, presentationTimeUs: Long, encWidth: Int, encHeight: Int) -> Unit,
    ): EncodeResult {
        if (!acquireVideoEncodeSlot(job)) {
            return EncodeResult(mime = videoMime, width = width, height = height, writtenFrames = 0)
        }
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: Surface? = null
        var blitter: EglSurfaceBlitter? = null
        var codecStarted = false
        var muxerStarted = false
        var trackIndex = -1
        var writtenFrames = 0L
        var completed = false
        var actualMime = videoMime
        var actualWidth = width
        var actualHeight = height
        val bufferInfo = MediaCodec.BufferInfo()
        var lastWrittenPtsUs = -1L

        try {
            if (outFile.exists()) outFile.delete()
            val configured = configureVideoEncoder(
                preferredMime = videoMime,
                requestedWidth = width,
                requestedHeight = height,
                fps = fps,
                bitrate = bitrate,
                bitrateMode = bitrateMode,
                iFrameIntervalSec = iFrameIntervalSec,
            )
            codec = configured.codec
            actualMime = configured.mime
            actualWidth = configured.width
            actualHeight = configured.height

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            inputSurface = codec.createInputSurface()
            blitter = EglSurfaceBlitter(inputSurface, actualWidth, actualHeight)
            codec.start()
            codecStarted = true

            fun drainEncoder(endOfStream: Boolean) {
                val activeCodec = codec ?: return
                val activeMuxer = muxer ?: return
                if (endOfStream) activeCodec.signalEndOfInputStream()
                val timeoutUs = if (endOfStream) 10_000L else 0L
                val eosDeadlineNs = if (endOfStream) {
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(EOS_DRAIN_TIMEOUT_SECONDS)
                } else {
                    0L
                }
                while (true) {
                    if (job.isCancelled) break
                    val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            if (job.isCancelled || System.nanoTime() >= eosDeadlineNs) break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = activeMuxer.addTrack(activeCodec.outputFormat)
                                activeMuxer.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val encoded: ByteBuffer? = activeCodec.getOutputBuffer(outIndex)
                            if (encoded != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                                if (muxerStarted) {
                                    val fallbackPts = (writtenFrames * 1_000_000L) / fps.toLong()
                                    val rawPts = bufferInfo.presentationTimeUs
                                    val safePts = when {
                                        writtenFrames == 0L -> rawPts.coerceAtLeast(0L)
                                        rawPts > lastWrittenPtsUs -> rawPts
                                        else -> maxOf(fallbackPts, lastWrittenPtsUs + 1L)
                                    }
                                    bufferInfo.presentationTimeUs = safePts
                                    lastWrittenPtsUs = safePts
                                    writtenFrames++
                                    encoded.position(bufferInfo.offset)
                                    encoded.limit(bufferInfo.offset + bufferInfo.size)
                                    activeMuxer.writeSampleData(trackIndex, encoded, bufferInfo)
                                }
                            }
                            activeCodec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
            }

            for (i in 0 until totalFrames) {
                if (job.isCancelled) {
                    return EncodeResult(actualMime, actualWidth, actualHeight, writtenFrames.toInt())
                }
                val ptsUs = (i.toLong() * 1_000_000L) / fps.toLong()
                renderFrame(requireNotNull(blitter), i, ptsUs, actualWidth, actualHeight)
                if (job.isCancelled) {
                    return EncodeResult(actualMime, actualWidth, actualHeight, writtenFrames.toInt())
                }
                drainEncoder(endOfStream = false)
                val pct = (((i + 1) * 95) / totalFrames).coerceIn(1, 95)
                job.updateProgress(pct, "rendering_frame_${i + 1}/$totalFrames")
            }
            if (!job.isCancelled) {
                drainEncoder(endOfStream = true)
            }
            if (!job.isCancelled && writtenFrames == 0L) {
                throw IllegalStateException("视频编码未产出有效帧。")
            }
            if (!job.isCancelled) {
                completed = true
            }
            return EncodeResult(actualMime, actualWidth, actualHeight, writtenFrames.toInt())
        } finally {
            // Detach external GPU producers (HardwareRenderer / VirtualDisplay) BEFORE releasing
            // SurfaceTexture/Surface inside blitter.release() to prevent abandoned BufferQueue warnings.
            runCatching { onBeforeBlitterRelease?.invoke() }
            runCatching { blitter?.release() }
            if (codecStarted) runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            if (muxerStarted && writtenFrames > 0L) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            if (!completed || job.isCancelled || writtenFrames == 0L) {
                runCatching { if (outFile.exists()) outFile.delete() }
            }
            videoEncodeSemaphore.release()
        }
    }

    private fun parsePathMap(
        spec: JSONObject,
        singleKey: String?,
        singleUniform: String,
        mapKey: String,
    ): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (singleKey != null) {
            optStr(spec, singleKey).trim().takeIf { it.isNotEmpty() }?.let { out[singleUniform] = it }
        }
        spec.optJSONObject(mapKey)?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = optStr(obj, k).trim()
                if (v.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun resolveCodecMime(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "hevc", "h265", "video/hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        else -> MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private fun parseBitrateMode(raw: String?): Int? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "vbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        "cbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        "cq" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 bitrateMode：$raw（仅支持 vbr、cbr、cq）。"),
        )
    }

    private fun parseTileMode(raw: String?): Shader.TileMode = when (raw?.trim()?.lowercase()) {
        null, "", "clamp" -> Shader.TileMode.CLAMP
        "repeat" -> Shader.TileMode.REPEAT
        "mirror" -> Shader.TileMode.MIRROR
        "decal" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Shader.TileMode.DECAL else Shader.TileMode.CLAMP
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 tileMode：$raw（仅支持 clamp、repeat、mirror、decal）。"),
        )
    }

    private fun parseFitMode(raw: String?): String = when (val v = raw?.trim()?.lowercase().orEmpty()) {
        "", "raw" -> "raw"
        "stretch", "cover", "contain" -> v
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 fitMode：$raw（仅支持 raw、stretch、cover、contain）。"),
        )
    }

    private fun resolveOutputExtension(mode: String, format: String): String = when {
        mode == "video" -> "mp4"
        mode == "pdf" -> "pdf"
        format == "jpg" || format == "jpeg" -> "jpg"
        format == "webp" -> "webp"
        else -> "png"
    }

    private fun normalizeImageFormat(format: String): String = when (format.trim().lowercase()) {
        "jpg", "jpeg" -> "jpg"
        "webp" -> "webp"
        else -> "png"
    }

    private fun resolveImageCompressFormat(format: String, quality: Int): Bitmap.CompressFormat =
        when (format.trim().lowercase()) {
            "jpg", "jpeg" -> Bitmap.CompressFormat.JPEG
            "webp" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (quality >= 100) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
            }
            else -> Bitmap.CompressFormat.PNG
        }

    private fun writeCompressedBitmap(bmp: Bitmap, outFile: File, format: String, quality: Int) {
        val clampedQuality = quality.coerceIn(1, 100)
        val compressFormat = resolveImageCompressFormat(format, clampedQuality)
        val ok = FileOutputStream(outFile).use { stream ->
            bmp.compress(compressFormat, clampedQuality, stream)
        }
        if (!ok) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw IllegalStateException("Bitmap 压缩编码失败（format=${normalizeImageFormat(format)}）。")
        }
    }

    private fun imageToBitmap(
        image: android.media.Image,
        width: Int,
        height: Int,
        reusable: Bitmap? = null,
    ): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        val canReuse = reusable != null && !reusable.isRecycled && reusable.width == width && reusable.height == height
        if (paddedWidth == width) {
            val target = if (canReuse) requireNotNull(reusable) else Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            target.copyPixelsFromBuffer(buffer)
            return target
        }
        val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        try {
            raw.copyPixelsFromBuffer(buffer)
            if (canReuse) {
                val target = requireNotNull(reusable)
                target.eraseColor(Color.TRANSPARENT)
                val canvas = Canvas(target)
                val srcPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
                canvas.drawBitmap(raw, Rect(0, 0, width, height), Rect(0, 0, width, height), srcPaint)
                return target
            }
            return Bitmap.createBitmap(raw, 0, 0, width, height)
        } finally {
            raw.recycle()
        }
    }

    private fun parseUniforms(obj: JSONObject?, warnings: MutableList<String>): Map<String, AgslUniform> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, AgslUniform>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = obj.opt(k)) {
                is Boolean -> out[k] = AgslUniform.IntValues(intArrayOf(if (v) 1 else 0))
                is Int -> out[k] = AgslUniform.IntValues(intArrayOf(v))
                is Long -> out[k] = AgslUniform.IntValues(intArrayOf(v.toInt()))
                is Number -> out[k] = AgslUniform.FloatValues(floatArrayOf(v.toFloat()))
                is String -> {
                    val trimmed = v.trim()
                    if (trimmed.startsWith("#")) {
                        runCatching { Color.parseColor(trimmed) }
                            .onSuccess { argb -> out[k] = AgslUniform.ColorValue(argb) }
                            .onFailure { warnings.add("uniform '$k' 颜色格式无效：$trimmed") }
                    } else {
                        warnings.add("uniform '$k' 不支持的字符串值：$trimmed")
                    }
                }
                is JSONArray -> {
                    if (v.length() == 0) {
                        warnings.add("uniform '$k' 数组为空，已跳过。")
                    } else {
                        var allInts = true
                        for (idx in 0 until v.length()) {
                            val elem = v.opt(idx)
                            if (elem !is Int && elem !is Long) {
                                allInts = false
                                break
                            }
                        }
                        if (allInts) {
                            out[k] = AgslUniform.IntValues(IntArray(v.length()) { idx -> v.optInt(idx, 0) })
                        } else {
                            out[k] = AgslUniform.FloatValues(FloatArray(v.length()) { idx -> v.optDouble(idx, 0.0).toFloat() })
                        }
                    }
                }
                else -> warnings.add("uniform '$k' 类型不受支持，已跳过。")
            }
        }
        return out
    }

    private fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = optStr(obj, k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
