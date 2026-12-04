package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuffXfermode
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
import androidx.annotation.RequiresApi
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import app.pi.PiActivityTracker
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

/**
 * Offscreen GPU & hardware-accelerated WebView rendering engine:
 *  1. **AGSL (`RuntimeShader` + `HardwareRenderer` + `RenderNode` + `RenderEffect`, Android 13+)**:
 *     Renders single-pass or multi-pass (`passes[]` + `blurRadius`) GPU shaders with `fitMode`
 *     (`raw`/`stretch`/`cover`/`contain`) and `DECAL` tile mode into PNG/JPG/WebP (transparent-safe
 *     via `setOpaque(false)`) or hardware MP4 (H.264 / HEVC) via `EglSurfaceBlitter` with exact
 *     `EGLExt.eglPresentationTimeANDROID` timestamps.
 *  2. **Hardware-accelerated `WebView` (`VirtualDisplay` + `Presentation` + `WebViewLocalMediaResponder` +
 *     `WebViewCompat.addWebMessageListener` + `EglSurfaceBlitter` + `PdfDocument`)**:
 *     Runs real GPU WebGL / Three.js / CSS 3D / SVG / Canvas / HTML5 `<video>` scenes hosted on the
 *     active Activity's window token (with clean `WebView(appContext)` software fallback when
 *     backgrounded), serves local HTML & workspace/phone/MediaStore media over a secure HTTPS origin
 *     with RFC 9110 HTTP `206 Partial Content` byte-range seeking (no `allowFileAccessFromFileURLs`),
 *     supports Promise-aware `evalJs`, `extract`, `image`, vector `pdf`, and frame-exact CFR `video`.
 */
object GpuRenderEngine {
    private val visualStateSeq = AtomicLong(1L)

    private const val EOS_DRAIN_TIMEOUT_SECONDS = 10L
    private const val WEB_LOAD_TIMEOUT_MS = 20_000L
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
        val blurRadius: Float,
        val inputShaderName: String,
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

    fun startShaderRender(context: Context, spec: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.UNSUPPORTED,
                    reason = "AGSL RuntimeShader 需要 Android 13（API 33）及以上版本，当前为 API ${Build.VERSION.SDK_INT}。",
                    hint = "在 Android 12 及以下请改用 video_compose 的 GLSL 滤镜或 web_render。",
                ),
            )
        }
        val agsl = spec.optString("agsl").trim()
        val passesJson = spec.optJSONArray("passes")
        if (agsl.isEmpty() && (passesJson == null || passesJson.length() == 0)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "shader_render 需要提供 agsl 着色器源码或 passes 数组。"),
            )
        }

        val rawMode = spec.optString("mode").trim().lowercase()
        val rawFormat = spec.optString("format").trim().lowercase()
        val mode = if (rawMode.isEmpty()) {
            if (rawFormat == "mp4") "video" else "image"
        } else {
            rawMode
        }
        if (mode != "image" && mode != "video") {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "shader_render 不支持的 mode：$mode（仅支持 image、video）。"),
            )
        }

        val format = rawFormat.ifEmpty { if (mode == "video") "mp4" else "png" }
        val width = alignEven(spec.optInt("width", 1080).coerceIn(64, 4096))
        val height = alignEven(spec.optInt("height", 1920).coerceIn(64, 4096))
        val fps = spec.optInt("fps", 30).coerceIn(1, 120)
        val durationMs = spec.optLong("durationMs", 3000L).coerceIn(100L, 1_800_000L)
        val timeSec = spec.optDouble("timeSec", 0.0).toFloat()
        val bitrate = spec.optInt("bitrate", 10_000_000).coerceIn(500_000, 80_000_000)
        val bitrateMode = parseBitrateMode(spec.optString("bitrateMode"))
        val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(0, 60)
        val videoMime = resolveCodecMime(spec.optString("codec"))
        val tileMode = parseTileMode(spec.optString("tileMode", "clamp"))
        val fitMode = parseFitMode(spec.optString("fitMode", "raw"))
        val opaque = spec.optBoolean("opaque", mode == "video" || format == "jpg" || format == "jpeg")
        val blurRadius = spec.optDouble("blurRadius", 0.0).toFloat().coerceIn(0f, 120f)
        val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)

        val parseWarnings = ArrayList<String>()
        val inputImagePaths = parsePathMap(spec, singleKey = "inputImage", singleUniform = "uInput", mapKey = "inputImages")
        val inputBufferPaths = parsePathMap(spec, singleKey = null, singleUniform = "", mapKey = "inputBuffers")
        val uniforms = parseUniforms(spec.optJSONObject("uniforms"), parseWarnings)

        val extraPasses = ArrayList<AgslPassSpec>()
        if (passesJson != null) {
            for (i in 0 until passesJson.length()) {
                val p = passesJson.optJSONObject(i) ?: continue
                extraPasses.add(
                    AgslPassSpec(
                        agsl = p.optString("agsl").trim().takeIf { it.isNotEmpty() },
                        uniforms = parseUniforms(p.optJSONObject("uniforms"), parseWarnings),
                        inputImagePaths = parsePathMap(p, singleKey = "inputImage", singleUniform = "uInput", mapKey = "inputImages"),
                        inputBufferPaths = parsePathMap(p, singleKey = null, singleUniform = "", mapKey = "inputBuffers"),
                        blurRadius = p.optDouble("blurRadius", 0.0).toFloat().coerceIn(0f, 120f),
                        inputShaderName = p.optString("inputShaderName", "uPrev").trim().ifEmpty { "uPrev" },
                    ),
                )
            }
        }

        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

        val audioSpec = if (mode == "video") {
            (spec.opt("audio")?.takeIf { it !== JSONObject.NULL }
                ?: spec.opt("audioTrack")?.takeIf { it !== JSONObject.NULL })?.also {
                VideoComposeEngine.validateAudioMuxSpec(context, it)
            }
        } else {
            null
        }

        val defaultExt = resolveOutputExtension(mode, format)
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "shader_${System.currentTimeMillis()}.$defaultExt",
        )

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
                val decodeMaxSide = maxOf(width, height).coerceAtLeast(2048)
                fun decodeTracked(path: String): Bitmap {
                    val bmp = MediaPathResolver.decodeBitmap(context, path, maxSide = decodeMaxSide)
                    decodedBitmaps.add(bmp)
                    return bmp
                }
                for ((uName, path) in inputImagePaths) {
                    if (job.isCancelled) return@execute
                    inputBitmaps[uName] = decodeTracked(path)
                }
                for ((uName, path) in inputBufferPaths) {
                    if (job.isCancelled) return@execute
                    inputBufferBitmaps[uName] = decodeTracked(path)
                }
                for (p in extraPasses) {
                    val pImgs = LinkedHashMap<String, Bitmap>()
                    val pBufs = LinkedHashMap<String, Bitmap>()
                    for ((uName, path) in p.inputImagePaths) {
                        if (job.isCancelled) return@execute
                        pImgs[uName] = decodeTracked(path)
                    }
                    for ((uName, path) in p.inputBufferPaths) {
                        if (job.isCancelled) return@execute
                        pBufs[uName] = decodeTracked(path)
                    }
                    passInputBitmaps.add(pImgs to pBufs)
                }
                if (job.isCancelled) return@execute

                val rawVideoFile = if (mode == "video" && audioSpec != null) {
                    File(outFile.parentFile, ".tmp_shader_${outFile.name}")
                } else {
                    outFile
                }
                val warnings = ArrayList<String>(parseWarnings)
                val result = if (mode == "video") {
                    try {
                        val rawRes = renderAgslVideo(
                            context = context,
                            baseAgsl = agsl.ifEmpty { null },
                            width = width,
                            height = height,
                            durationMs = durationMs,
                            fps = fps,
                            bitrate = bitrate,
                            bitrateMode = bitrateMode,
                            iFrameIntervalSec = iFrameIntervalSec,
                            videoMime = videoMime,
                            tileMode = tileMode,
                            fitMode = fitMode,
                            blurRadius = blurRadius,
                            uniforms = uniforms,
                            inputBitmaps = inputBitmaps,
                            inputBufferBitmaps = inputBufferBitmaps,
                            extraPasses = extraPasses,
                            passInputBitmaps = passInputBitmaps,
                            warnings = warnings,
                            outFile = rawVideoFile,
                            job = job,
                        )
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
                        rawRes
                    } finally {
                        if (rawVideoFile !== outFile) runCatching { if (rawVideoFile.exists()) rawVideoFile.delete() }
                    }
                } else {
                    renderAgslImage(
                        context = context,
                        baseAgsl = agsl.ifEmpty { null },
                        width = width,
                        height = height,
                        timeSec = timeSec,
                        tileMode = tileMode,
                        fitMode = fitMode,
                        opaque = opaque,
                        blurRadius = blurRadius,
                        uniforms = uniforms,
                        inputBitmaps = inputBitmaps,
                        inputBufferBitmaps = inputBufferBitmaps,
                        extraPasses = extraPasses,
                        passInputBitmaps = passInputBitmaps,
                        warnings = warnings,
                        outFile = outFile,
                        imageFormat = format,
                        quality = quality,
                        job = job,
                    )
                }
                if (!job.isCancelled) {
                    if (warnings.isNotEmpty()) {
                        result.put("warnings", JSONArray(warnings))
                    }
                    if (saveToGallery) {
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
            } catch (error: Throwable) {
                runCatching { if (outFile.exists()) outFile.delete() }
                job.fail("AGSL 渲染失败：${error.message ?: error.javaClass.simpleName}")
            } finally {
                decodedBitmaps.forEach { bmp -> runCatching { if (!bmp.isRecycled) bmp.recycle() } }
            }
        }
        return job.toJson()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun configureAgslShader(
        agsl: String,
        width: Int,
        height: Int,
        timeSec: Float,
        tileMode: Shader.TileMode,
        fitMode: String,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        warnings: MutableList<String>,
    ): RuntimeShader {
        val shader = RuntimeShader(agsl)
        runCatching { shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
        runCatching { shader.setFloatUniform("uTime", timeSec) }
        for ((name, bmp) in inputBitmaps) {
            val bmpShader = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
            runCatching { shader.setInputShader(name, bmpShader) }.onFailure { err ->
                warnings.add("inputShader '$name' 绑定失败：${err.message ?: err.javaClass.simpleName}")
            }
            runCatching { shader.setFloatUniform("${name}Size", bmp.width.toFloat(), bmp.height.toFloat()) }
        }
        for ((name, bmp) in inputBufferBitmaps) {
            val bmpShader = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
            runCatching { shader.setInputBuffer(name, bmpShader) }.onFailure { err ->
                warnings.add("inputBuffer '$name' 绑定失败：${err.message ?: err.javaClass.simpleName}")
            }
            runCatching { shader.setFloatUniform("${name}Size", bmp.width.toFloat(), bmp.height.toFloat()) }
        }
        for ((name, uniform) in uniforms) {
            bindAgslUniform(shader, name, uniform, warnings)
        }
        return shader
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
        warnings: MutableList<String>,
    ) {
        when (uniform) {
            is AgslUniform.ColorValue -> {
                runCatching { shader.setColorUniform(name, uniform.argb) }.onFailure { err ->
                    warnings.add("uniform '$name' 颜色绑定失败：${err.message ?: err.javaClass.simpleName}")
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
                    val floatResult = setFloatUniformValues(shader, name, floatVals)
                    if (floatResult.isFailure) {
                        val err = intResult.exceptionOrNull() ?: floatResult.exceptionOrNull()
                        warnings.add("uniform '$name' 绑定失败：${err?.message ?: err?.javaClass?.simpleName ?: "unknown"}")
                    }
                }
            }
            is AgslUniform.FloatValues -> {
                val floatResult = setFloatUniformValues(shader, name, uniform.values)
                if (floatResult.isFailure) {
                    val err = floatResult.exceptionOrNull()
                    warnings.add("uniform '$name' 绑定失败：${err?.message ?: err?.javaClass?.simpleName ?: "unknown"}")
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
        val baseShader: RuntimeShader?,
        val baseInputBitmap: Bitmap?,
        val baseBlurRadius: Float,
        val tileMode: Shader.TileMode,
        val fitMode: String,
        val postPasses: List<CompiledPostPass>,
    ) {
        class CompiledPostPass(
            val shader: RuntimeShader?,
            val inputShaderName: String,
            val blurRadius: Float,
        )

        fun updateTimeAndResolution(timeSec: Float, width: Int, height: Int) {
            baseShader?.let {
                runCatching { it.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
                runCatching { it.setFloatUniform("uTime", timeSec) }
            }
            for (p in postPasses) {
                p.shader?.let {
                    runCatching { it.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
                    runCatching { it.setFloatUniform("uTime", timeSec) }
                }
            }
        }

        fun buildRenderEffect(): RenderEffect? {
            var effect: RenderEffect? = null
            if (baseBlurRadius > 0f) {
                effect = RenderEffect.createBlurEffect(baseBlurRadius, baseBlurRadius, tileMode)
            }
            for (p in postPasses) {
                var stepEffect: RenderEffect? = null
                if (p.shader != null) {
                    stepEffect = RenderEffect.createRuntimeShaderEffect(p.shader, p.inputShaderName)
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

        fun recordToNode(node: RenderNode, width: Int, height: Int, opaque: Boolean) {
            node.setPosition(0, 0, width, height)
            node.setRenderEffect(buildRenderEffect())
            val canvas = node.beginRecording()
            if (!opaque) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }
            when {
                baseShader != null -> {
                    val paint = Paint().apply { shader = baseShader }
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                }
                baseInputBitmap != null -> {
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        shader = buildFittedBitmapShader(baseInputBitmap, width, height, tileMode, fitMode)
                    }
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                }
                else -> {
                    canvas.drawColor(if (opaque) Color.BLACK else Color.TRANSPARENT)
                }
            }
            node.endRecording()
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun compileAgslPipeline(
        baseAgsl: String?,
        width: Int,
        height: Int,
        timeSec: Float,
        tileMode: Shader.TileMode,
        fitMode: String,
        blurRadius: Float,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        extraPasses: List<AgslPassSpec>,
        passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
        warnings: MutableList<String>,
    ): CompiledAgslPipeline {
        val baseShader = baseAgsl?.let {
            configureAgslShader(
                agsl = it,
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
            postPasses = postPasses,
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun renderAgslImage(
        context: Context,
        baseAgsl: String?,
        width: Int,
        height: Int,
        timeSec: Float,
        tileMode: Shader.TileMode,
        fitMode: String,
        opaque: Boolean,
        blurRadius: Float,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        extraPasses: List<AgslPassSpec>,
        passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
        warnings: MutableList<String>,
        outFile: File,
        imageFormat: String,
        quality: Int,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        job.updateProgress(25, "gpu_draw")
        val pipeline = compileAgslPipeline(
            baseAgsl = baseAgsl,
            width = width,
            height = height,
            timeSec = timeSec,
            tileMode = tileMode,
            fitMode = fitMode,
            blurRadius = blurRadius,
            uniforms = uniforms,
            inputBitmaps = inputBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            extraPasses = extraPasses,
            passInputBitmaps = passInputBitmaps,
            warnings = warnings,
        )
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val renderer = HardwareRenderer()
        val node = RenderNode("pi-agsl-frame")
        try {
            renderer.setOpaque(opaque)
            pipeline.recordToNode(node, width, height, opaque)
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
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("width", width)
            put("height", height)
            put("bytes", outFile.length())
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun renderAgslVideo(
        context: Context,
        baseAgsl: String?,
        width: Int,
        height: Int,
        durationMs: Long,
        fps: Int,
        bitrate: Int,
        bitrateMode: Int?,
        iFrameIntervalSec: Int,
        videoMime: String,
        tileMode: Shader.TileMode,
        fitMode: String,
        blurRadius: Float,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        extraPasses: List<AgslPassSpec>,
        passInputBitmaps: List<Pair<Map<String, Bitmap>, Map<String, Bitmap>>>,
        warnings: MutableList<String>,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
        val pipeline = compileAgslPipeline(
            baseAgsl = baseAgsl,
            width = width,
            height = height,
            timeSec = 0f,
            tileMode = tileMode,
            fitMode = fitMode,
            blurRadius = blurRadius,
            uniforms = uniforms,
            inputBitmaps = inputBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            extraPasses = extraPasses,
            passInputBitmaps = passInputBitmaps,
            warnings = warnings,
        )

        var extInput: EglSurfaceBlitter.ExternalSurfaceInput? = null
        var renderer: HardwareRenderer? = null
        var node: RenderNode? = null
        var curW = -1
        var curH = -1

        val detachRenderer = {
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
                    // True GPU zero-copy: HardwareRenderer draws directly into SurfaceTexture (GL_TEXTURE_EXTERNAL_OES),
                    // which EglSurfaceBlitter samples directly onto MediaCodec's input Surface with zero CPU readback.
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
                val timeSec = presentationTimeUs / 1_000_000f
                pipeline.updateTimeAndResolution(timeSec, encWidth, encHeight)
                pipeline.recordToNode(requireNotNull(node), encWidth, encHeight, opaque = true)
                val (prevSeq, frameLatch) = activeInput.armWaiter()
                val syncResult = requireNotNull(renderer).createRenderRequest().setWaitForPresent(true).syncAndDraw()
                if (syncResult != HardwareRenderer.SYNC_OK && syncResult != HardwareRenderer.SYNC_REDRAW_REQUESTED) {
                    throw IllegalStateException("HardwareRenderer frame sync 失败：$syncResult")
                }
                activeInput.awaitFrame(prevSeq, frameLatch, 500L)
                blitter.drawExternalTexture(activeInput, presentationTimeUs)
            }
        } finally {
            detachRenderer()
        }

        return JSONObject().apply {
            put("mode", "video")
            put("codec", encodeResult.mime)
            put("passes", 1 + extraPasses.size)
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

    // ----------------------------------------- Hardware-Accelerated WebView ----

    fun startWebRender(context: Context, spec: JSONObject): JSONObject {
        val url = spec.optString("url").trim()
        val htmlInline = spec.optString("html").trim()
        val htmlPath = spec.optString("htmlPath").trim()
        if (url.isEmpty() && htmlInline.isEmpty() && htmlPath.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "web_render 需要提供 url、html 或 htmlPath 之一。"),
            )
        }
        if (url.isNotEmpty() && !url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "url 必须以 http:// 或 https:// 开头。"),
            )
        }

        val rawMode = spec.optString("mode").trim().lowercase()
        val rawFormat = spec.optString("format").trim().lowercase()
        val defaultMode = when {
            rawFormat == "mp4" -> "video"
            rawFormat == "pdf" -> "pdf"
            url.isNotEmpty() -> "extract"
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
        val hardware = spec.optBoolean("hardware", mode != "pdf")
        val requireHardware = spec.optBoolean("requireHardware", false)
        val initScript = spec.optString("initScript").trim().takeIf { it.isNotEmpty() }
        val fps = spec.optInt("fps", 30).coerceIn(1, 120)
        val durationMs = spec.optLong("durationMs", 3000L).coerceIn(100L, 1_800_000L)
        val timeMs = spec.optLong("timeMs", 0L).coerceAtLeast(0L)
        val waitMs = spec.optLong("waitMs", if (url.isNotEmpty()) 500L else 120L).coerceIn(0L, 15_000L)
        val waitForSelector = spec.optString("waitForSelector").trim().takeIf { it.isNotEmpty() }
        val evalJs = spec.optString("evalJs").trim().takeIf { it.isNotEmpty() }
        val includeHtml = spec.optBoolean("includeHtml", false)
        val userAgent = spec.optString("userAgent").trim().takeIf { it.isNotEmpty() }
        val headers = parseStringMap(spec.optJSONObject("headers"))
        val cookiesSpec = spec.optJSONObject("cookies")
        val pdfOptions = WebViewPdfExporter.parseOptions(spec)
        val bitrate = spec.optInt("bitrate", 10_000_000).coerceIn(500_000, 80_000_000)
        val bitrateMode = parseBitrateMode(spec.optString("bitrateMode"))
        val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(0, 60)
        val videoMime = resolveCodecMime(spec.optString("codec"))
        val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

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
        val outputPathRaw = spec.optString("outputPath").takeIf { it.isNotBlank() }
        val outFile = if (mode == "extract" && outputPathRaw == null) {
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
                        htmlInline = htmlInline,
                        sourceFile = sourceFile,
                        localHtmlText = localHtmlText,
                        mode = mode,
                        width = width,
                        height = height,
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
        val frameSeq: java.util.concurrent.atomic.AtomicLong,
        val fallbackReason: String?,
        val initScriptApplied: Boolean,
        val msgBridge: WebMsgBridge,
        val supportsWebMessageListener: Boolean,
    ) {
        private val deadFlag = AtomicBoolean(false)
        @Volatile var fatalError: String? = null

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
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runWebRenderPipeline(
        context: Context,
        url: String,
        htmlInline: String,
        sourceFile: File?,
        localHtmlText: String?,
        mode: String,
        width: Int,
        height: Int,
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
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val hostRef = AtomicReference<OffscreenWebHost?>(null)
        val pipelineClosed = AtomicBoolean(false)
        val loadLatch = CountDownLatch(1)
        val loadError = AtomicReference<String?>(null)
        val consoleErrors = ArrayList<String>()
        val mainHttpStatus = AtomicReference<Int?>(null)

        fun recordError(message: String) {
            synchronized(consoleErrors) {
                if (consoleErrors.size < 100) consoleErrors.add(message)
            }
        }

        job.setCancelHook {
            loadLatch.countDown()
            hostRef.get()?.cancelPending()
        }

        // Serve local HTML, workspace files, phone storage media, and MediaStore content:// URIs over
        // https://pi-local.androidplatform.net with HTTP 206 Range seeking (disabled for remote URLs).
        val isRemoteUrl = url.isNotEmpty()
        val allowLocalMedia = !isRemoteUrl
        val localBaseDir: File? = when {
            isRemoteUrl -> null
            sourceFile != null -> sourceFile.parentFile
            else -> DeviceWorkspace.shellPath()?.let { File(it) }?.takeIf { it.isDirectory }
        }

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
                val frameSeq = java.util.concurrent.atomic.AtomicLong(0L)
                var fallbackReason: String? = null
                var initScriptApplied = false
                val msgBridge = WebMsgBridge(UUID.randomUUID().toString().replace("-", ""))
                val supportsWebMsg = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                try {
                    if (pipelineClosed.get() || job.isCancelled) {
                        loadLatch.countDown()
                        return@post
                    }

                    val appContext = context.applicationContext
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    if (cookiesSpec != null) {
                        val setList = cookiesSpec.optJSONArray("set")
                        if (setList != null) {
                            for (i in 0 until setList.length()) {
                                val item = setList.optJSONObject(i) ?: continue
                                val cUrl = item.optString("url").trim().ifEmpty { url }
                                val cVal = item.optString("cookie").trim()
                                if (cUrl.isNotEmpty() && cVal.isNotEmpty()) cookieManager.setCookie(cUrl, cVal)
                            }
                        }
                        cookieManager.flush()
                    }

                    val activeActivity = PiActivityTracker.currentActivity()
                    var displayCtx: Context = appContext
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
                                appContext.resources.displayMetrics.densityDpi,
                                imgReader.surface,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                            )
                            if (vd != null) {
                                vDisplay = vd
                                reader = imgReader
                                readerThread = thread
                                displayCtx = activeActivity.createDisplayContext(vd.display)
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
                            displayCtx = appContext
                        }
                    }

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
                            val ok = runCatching {
                                WebViewCompat.addDocumentStartJavaScript(target, initScript, setOf("*"))
                            }.isSuccess
                            if (ok) initScriptApplied = true
                        }
                        if (isSoftware) {
                            target.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        }
                        target.setBackgroundColor(if (mode == "extract" || mode == "pdf") Color.WHITE else Color.TRANSPARENT)
                        target.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            // Official Android WebView setting recommended alongside postVisualStateCallback
                            // for offscreen WebViews so heavy image grids finish rasterizing before capture.
                            offscreenPreRaster = true
                            databaseEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            allowContentAccess = false
                            allowFileAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                            cacheMode = WebSettings.LOAD_DEFAULT
                            useWideViewPort = true
                            loadWithOverviewMode = true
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
                                            loadError.compareAndSet(null, msg)
                                            hostRef.get()?.markDead(msg)
                                            loadLatch.countDown()
                                            runCatching { renderer?.terminate() }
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
                                    recordError(msg.message())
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
                                WebViewLocalMediaResponder.intercept(
                                    context = appContext,
                                    request = request,
                                    baseDir = localBaseDir,
                                    allowLocalMedia = allowLocalMedia,
                                )?.let { return it }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageFinished(view: WebView, finishedUrl: String?) {
                                loadLatch.countDown()
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError,
                            ) {
                                val errText = "页面加载失败（${error.errorCode}）：${error.description}"
                                if (request.isForMainFrame) {
                                    loadError.compareAndSet(null, errText)
                                    loadLatch.countDown()
                                } else {
                                    recordError("Subresource error (${request.url}): ${error.errorCode} ${error.description}")
                                }
                            }

                            override fun onReceivedHttpError(
                                view: WebView,
                                request: WebResourceRequest,
                                errorResponse: WebResourceResponse,
                            ) {
                                val status = errorResponse.statusCode
                                if (status >= 400) {
                                    if (request.isForMainFrame) mainHttpStatus.set(status)
                                    recordError("HTTP $status ${errorResponse.reasonPhrase} (${request.url})")
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                val msg = "WebView 渲染进程异常终止（didCrash=${detail.didCrash()}）。"
                                loadError.compareAndSet(null, msg)
                                val currentHost = hostRef.getAndSet(null)
                                if (currentHost != null) {
                                    currentHost.markDead(msg)
                                    destroyWebHostOnMain(currentHost)
                                } else {
                                    runCatching { view.destroy() }
                                }
                                loadLatch.countDown()
                                return true
                            }
                        }
                    }

                    var webView = WebView(displayCtx)
                    wv = webView
                    configureWebView(webView, isSoftware = vDisplay == null)

                    if (vDisplay != null && activeActivity != null) {
                        val pres = object : Presentation(activeActivity, vDisplay!!.display) {}
                        pres.setContentView(webView)
                        val shown = runCatching { pres.show() }.isSuccess
                        if (shown) {
                            presentation = pres
                        } else {
                            // Cleanly tear down display-bound WebView and recreate a clean appContext WebView for software mode.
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

                            webView = WebView(appContext)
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
                        msgBridge = msgBridge,
                        supportsWebMessageListener = supportsWebMsg,
                    )
                    hostRef.set(createdHost)

                    if (pipelineClosed.get() || job.isCancelled) {
                        hostRef.getAndSet(null)?.let { destroyWebHostOnMain(it) }
                        loadLatch.countDown()
                        return@post
                    }

                    when {
                        url.isNotEmpty() -> {
                            if (headers.isNotEmpty()) webView.loadUrl(url, headers) else webView.loadUrl(url)
                        }
                        sourceFile != null -> {
                            val baseUrl = "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX"
                            webView.loadDataWithBaseURL(baseUrl, localHtmlText.orEmpty(), "text/html", "UTF-8", null)
                        }
                        else -> {
                            val baseUrl = if (localBaseDir != null) {
                                "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX"
                            } else {
                                "https://$LOCAL_ASSET_DOMAIN/"
                            }
                            webView.loadDataWithBaseURL(baseUrl, htmlInline, "text/html", "UTF-8", null)
                        }
                    }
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
                    val bmp = captureHostBitmap(host, width, height, reusable = null, job = job)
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
                        "JSON.stringify({ h: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0, window.innerHeight||$height), vh: window.innerHeight||$height })",
                    ),
                )
                val scrollH = docMetrics.optDouble("h", height.toDouble())
                val viewH = docMetrics.optDouble("vh", height.toDouble()).coerceAtLeast(1.0)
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
                        evalJsSync(host, "window.scrollTo(0, $targetCssY)")
                        waitNextAnimationFrame(host, job)
                    },
                )
                return JSONObject().apply {
                    put("mode", "pdf")
                    put("format", "pdf")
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
                // Per Android WebView.postVisualStateCallback docs, the committed visual state is
                // drawn in the *next* onDraw — snapshot frameSeq AFTER onComplete so captureHostBitmap
                // always triggers and waits for a fresh post-commit VirtualDisplay frame.
                val seqAfterCommit = host.frameSeq.get()

                val bmp = captureHostBitmap(host, width, height, reusable = null, minFrameSeq = seqAfterCommit, job = job)
                try {
                    writeCompressedBitmap(bmp, targetFile, imageFormat, quality)
                } finally {
                    bmp.recycle()
                }
                return JSONObject().apply {
                    put("mode", "image")
                    put("format", normalizeImageFormat(imageFormat))
                    put("hardware", host.isHardware)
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

            // Inject reusable JS frame-step helper ONCE per render instead of recompiling a closure every frame.
            val stepHelperScript = if (host.supportsWebMessageListener) {
                buildWebStepHelperScript(WEB_MSG_BRIDGE_NAME, host.msgBridge.secret).also { helper ->
                    evalJsSync(host, "$helper;1;")
                }
            } else {
                null
            }
            if (job.isCancelled) return JSONObject()
            ensureWebHostAlive(host, loadError)

            val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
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
                ) { blitter, frameIndex, presentationTimeUs, _, _ ->
                    ensureWebHostAlive(host, loadError)
                    val tMs = presentationTimeUs / 1000L
                    if (host.isHardware) {
                        // Zero-copy GPU pipeline: redirect VirtualDisplay directly onto SurfaceTexture
                        // (GL_TEXTURE_EXTERNAL_OES), avoiding ImageReader -> CPU Bitmap -> texSubImage2D.
                        val ext = webExtInput ?: blitter.createExternalInputSurface(width, height).also { created ->
                            webExtInput = created
                            host.virtualDisplay?.setSurface(created.surface)
                        }
                        // Arm frame waiter BEFORE stepping JS clock so fast compositor commits wake immediately (0ms blind sleep).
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
                        // Only skip waiting when __renderAt explicitly returned false AND at least one real frame
                        // has already been latched into SurfaceTexture (prevSeq > 0L guarantees frame 0 is never empty).
                        if (unchanged && prevSeq > 0L) {
                            ext.disarmWaiter(firstLatch)
                        } else {
                            val schedule = webFrameWaitScheduleMs(hasReceivedAnyFrame = prevSeq > 0L)
                            var arrived = ext.awaitFrame(prevSeq, firstLatch, schedule[0])
                            var attempt = 1
                            while (!arrived && attempt < schedule.size && !job.isCancelled && !host.isDead) {
                                // Re-arm a fresh waiter BEFORE invalidating so onFrameAvailable wakes immediately
                                // rather than sleeping on the detached latch from the prior timeout.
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
                // Defensive cleanup in case encodeSurfaceFrames exited before invoking onBeforeBlitterRelease.
                detachWebSurface()
                swFrameBmp?.recycle()
            }

            return JSONObject().apply {
                put("mode", "video")
                put("hardware", host.isHardware)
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
            destroyWebHost(hostRef.getAndSet(null))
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
                        imgLatch.await(80L, TimeUnit.MILLISECONDS)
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

    /**
     * Builds an async-aware JavaScript wrapper that compiles [script] via `AsyncFunction` BEFORE
     * executing it: avoids compile-time SyntaxError hangs on multi-statement scripts and prevents
     * non-idempotent expressions from executing twice on runtime errors.
     */
    internal fun buildAsyncEvalWrapper(
        bridgeName: String,
        secret: String,
        token: String,
        script: String,
    ): String {
        val secretJson = JSONObject.quote(secret)
        val tokenJson = JSONObject.quote(token)
        val scriptJson = JSONObject.quote(script)
        return """
            (async () => {
              const __send = (payload) => {
                if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') {
                  window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload }));
                }
              };
              const __src = $scriptJson;
              const __AF = Object.getPrototypeOf(async function () {}).constructor;
              let __fn;
              try {
                __fn = new __AF('return (\n' + __src + '\n);');
              } catch (__syntaxErr) {
                try {
                  __fn = new __AF(__src);
                } catch (__syntaxErr2) {
                  __send(JSON.stringify({ error: 'SyntaxError: ' + String(__syntaxErr2 && __syntaxErr2.message ? __syntaxErr2.message : __syntaxErr2) }));
                  return;
                }
              }
              try {
                const __v = await __fn();
                __send(__v === undefined ? 'null' : JSON.stringify(__v));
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
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            valueRef.get()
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
                                    bufferInfo.presentationTimeUs = (writtenFrames * 1_000_000L) / fps.toLong()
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
            spec.optString(singleKey).trim().takeIf { it.isNotEmpty() }?.let { out[singleUniform] = it }
        }
        spec.optJSONObject(mapKey)?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k).trim()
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
            val v = obj.optString(k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
