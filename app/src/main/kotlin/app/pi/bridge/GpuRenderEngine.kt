package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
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
 *  1. **AGSL (`RuntimeShader` + `HardwareRenderer` + `RenderNode`, Android 13+)**:
 *     Renders multi-input GPU shaders directly into PNG/JPG/WebP or zero-readback hardware
 *     `MediaCodec.createInputSurface()` MP4 (H.264 / HEVC) with exact frame timestamps.
 *  2. **Hardware-accelerated `WebView` (`VirtualDisplay` + `Presentation` + `MediaCodec`)**:
 *     Runs real GPU WebGL / Three.js / CSS 3D / SVG / Canvas scenes on a `VirtualDisplay`
 *     (with automatic software fallback if an OEM ROM blocks virtual displays), synchronizes
 *     each stepped `window.__renderAt(timeMs)` frame via `requestAnimationFrame`, and writes
 *     frame-exact timestamps into `MediaCodec` + `MediaMuxer`.
 */
object GpuRenderEngine {

    private const val EOS_DRAIN_TIMEOUT_SECONDS = 10L
    private const val WEB_LOAD_TIMEOUT_MS = 20_000L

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
        if (agsl.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "shader_render 需要提供 agsl 着色器源码。"))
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
        val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)

        val inputImagePaths = LinkedHashMap<String, String>()
        spec.optString("inputImage").trim().takeIf { it.isNotEmpty() }?.let { inputImagePaths["uInput"] = it }
        spec.optJSONObject("inputImages")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k).trim()
                if (v.isNotEmpty()) inputImagePaths[k] = v
            }
        }
        val inputBufferPaths = LinkedHashMap<String, String>()
        spec.optJSONObject("inputBuffers")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k).trim()
                if (v.isNotEmpty()) inputBufferPaths[k] = v
            }
        }
        val parseWarnings = ArrayList<String>()
        val uniforms = parseUniforms(spec.optJSONObject("uniforms"), parseWarnings)
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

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
            val inputBitmaps = LinkedHashMap<String, Bitmap>()
            val inputBufferBitmaps = LinkedHashMap<String, Bitmap>()
            try {
                val decodeMaxSide = maxOf(width, height).coerceAtLeast(2048)
                for ((uniformName, path) in inputImagePaths) {
                    if (job.isCancelled) return@execute
                    inputBitmaps[uniformName] = MediaPathResolver.decodeBitmap(
                        context = context,
                        rawSource = path,
                        maxSide = decodeMaxSide,
                    )
                }
                for ((uniformName, path) in inputBufferPaths) {
                    if (job.isCancelled) return@execute
                    inputBufferBitmaps[uniformName] = MediaPathResolver.decodeBitmap(
                        context = context,
                        rawSource = path,
                        maxSide = decodeMaxSide,
                    )
                }
                if (job.isCancelled) return@execute

                val warnings = ArrayList<String>(parseWarnings)
                val result = if (mode == "video") {
                    renderAgslVideo(
                        context = context,
                        agsl = agsl,
                        width = width,
                        height = height,
                        durationMs = durationMs,
                        fps = fps,
                        bitrate = bitrate,
                        bitrateMode = bitrateMode,
                        iFrameIntervalSec = iFrameIntervalSec,
                        videoMime = videoMime,
                        tileMode = tileMode,
                        uniforms = uniforms,
                        inputBitmaps = inputBitmaps,
                        inputBufferBitmaps = inputBufferBitmaps,
                        warnings = warnings,
                        outFile = outFile,
                        job = job,
                    )
                } else {
                    renderAgslImage(
                        context = context,
                        agsl = agsl,
                        width = width,
                        height = height,
                        timeSec = timeSec,
                        tileMode = tileMode,
                        uniforms = uniforms,
                        inputBitmaps = inputBitmaps,
                        inputBufferBitmaps = inputBufferBitmaps,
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
                inputBitmaps.values.forEach { bmp -> runCatching { bmp.recycle() } }
                inputBufferBitmaps.values.forEach { bmp -> runCatching { bmp.recycle() } }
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
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        warnings: MutableList<String>,
    ): RuntimeShader {
        val shader = RuntimeShader(agsl)
        runCatching { shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
        runCatching { shader.setFloatUniform("uTime", timeSec) }
        for ((name, bmp) in inputBitmaps) {
            val bmpShader = BitmapShader(bmp, tileMode, tileMode)
            runCatching { shader.setInputShader(name, bmpShader) }.onFailure { err ->
                warnings.add("inputShader '$name' 绑定失败：${err.message ?: err.javaClass.simpleName}")
            }
            runCatching { shader.setFloatUniform("${name}Size", bmp.width.toFloat(), bmp.height.toFloat()) }
        }
        for ((name, bmp) in inputBufferBitmaps) {
            val bmpShader = BitmapShader(bmp, tileMode, tileMode)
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
                    // JSON integers like `2` may target a `uniform float` in AGSL; fall back to float uniform.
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
    private fun renderAgslImage(
        context: Context,
        agsl: String,
        width: Int,
        height: Int,
        timeSec: Float,
        tileMode: Shader.TileMode,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        warnings: MutableList<String>,
        outFile: File,
        imageFormat: String,
        quality: Int,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        job.updateProgress(25, "gpu_draw")
        val shader = configureAgslShader(
            agsl = agsl,
            width = width,
            height = height,
            timeSec = timeSec,
            tileMode = tileMode,
            uniforms = uniforms,
            inputBitmaps = inputBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            warnings = warnings,
        )
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val renderer = HardwareRenderer()
        val node = RenderNode("pi-agsl-frame")
        try {
            node.setPosition(0, 0, width, height)
            val paint = Paint().apply { this.shader = shader }
            val canvas = node.beginRecording()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            node.endRecording()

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
        agsl: String,
        width: Int,
        height: Int,
        durationMs: Long,
        fps: Int,
        bitrate: Int,
        bitrateMode: Int?,
        iFrameIntervalSec: Int,
        videoMime: String,
        tileMode: Shader.TileMode,
        uniforms: Map<String, AgslUniform>,
        inputBitmaps: Map<String, Bitmap>,
        inputBufferBitmaps: Map<String, Bitmap>,
        warnings: MutableList<String>,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
        val shader = configureAgslShader(
            agsl = agsl,
            width = width,
            height = height,
            timeSec = 0f,
            tileMode = tileMode,
            uniforms = uniforms,
            inputBitmaps = inputBitmaps,
            inputBufferBitmaps = inputBufferBitmaps,
            warnings = warnings,
        )
        val paint = Paint().apply { this.shader = shader }
        var resolvedWidth = width
        var resolvedHeight = height

        val encodeResult = encodeSurfaceFrames(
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
        ) { surface, _, presentationTimeUs, encWidth, encHeight ->
            if (encWidth != resolvedWidth || encHeight != resolvedHeight) {
                resolvedWidth = encWidth
                resolvedHeight = encHeight
                runCatching { shader.setFloatUniform("uResolution", encWidth.toFloat(), encHeight.toFloat()) }
            }
            val timeSec = presentationTimeUs / 1_000_000f
            runCatching { shader.setFloatUniform("uTime", timeSec) }
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.drawRect(0f, 0f, encWidth.toFloat(), encHeight.toFloat(), paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        }

        return JSONObject().apply {
            put("mode", "video")
            put("codec", encodeResult.mime)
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
        val defaultMode = if (rawFormat == "mp4") "video" else if (url.isNotEmpty()) "extract" else "video"
        val mode = rawMode.ifEmpty { defaultMode }
        if (mode != "extract" && mode != "image" && mode != "video") {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "web_render 不支持的 mode：$mode（仅支持 extract、image、video）。"),
            )
        }

        val format = rawFormat.ifEmpty { if (mode == "video") "mp4" else "png" }
        val width = alignEven(spec.optInt("width", if (mode == "extract") 1280 else 1080).coerceIn(64, 3840))
        val height = alignEven(spec.optInt("height", if (mode == "extract") 800 else 1920).coerceIn(64, 3840))
        val hardware = spec.optBoolean("hardware", true)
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
        val bitrate = spec.optInt("bitrate", 10_000_000).coerceIn(500_000, 80_000_000)
        val bitrateMode = parseBitrateMode(spec.optString("bitrateMode"))
        val iFrameIntervalSec = spec.optInt("iFrameIntervalSec", 1).coerceIn(0, 60)
        val videoMime = resolveCodecMime(spec.optString("codec"))
        val defaultQuality = if (format == "jpg" || format == "jpeg" || format == "webp") 92 else 100
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

        val sourceFile = if (htmlPath.isNotEmpty()) MediaPathResolver.resolveExistingFile(context, htmlPath) else null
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
                val result = runWebRenderPipeline(
                    context = context,
                    url = url,
                    htmlInline = htmlInline,
                    sourceFile = sourceFile,
                    mode = mode,
                    width = width,
                    height = height,
                    preferHardware = hardware,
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
                    bitrate = bitrate,
                    bitrateMode = bitrateMode,
                    iFrameIntervalSec = iFrameIntervalSec,
                    videoMime = videoMime,
                    imageFormat = format,
                    quality = quality,
                    outFile = outFile,
                    job = job,
                )
                if (!job.isCancelled) {
                    if (saveToGallery && outFile != null && outFile.isFile) {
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

    private class RafBridge {
        private val seq = AtomicLong(0L)
        private val pending = ConcurrentHashMap<String, CountDownLatch>()

        fun register(): Pair<String, CountDownLatch> {
            val token = seq.incrementAndGet().toString()
            val latch = CountDownLatch(1)
            pending[token] = latch
            return token to latch
        }

        fun remove(token: String) {
            pending.remove(token)
        }

        fun cancelAll() {
            val iter = pending.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                entry.value.countDown()
                iter.remove()
            }
        }

        @JavascriptInterface
        fun onFrame(token: String?) {
            if (token != null) {
                pending.remove(token)?.countDown()
            }
        }
    }

    private class OffscreenWebHost(
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val readerThread: HandlerThread?,
        val imageWaitLatch: AtomicReference<CountDownLatch?>,
        val rafBridge: RafBridge,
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
            rafBridge.cancelAll()
            imageWaitLatch.getAndSet(null)?.countDown()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runWebRenderPipeline(
        context: Context,
        url: String,
        htmlInline: String,
        sourceFile: File?,
        mode: String,
        width: Int,
        height: Int,
        preferHardware: Boolean,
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

        try {
            if (job.isCancelled) return JSONObject()

            // Wait for asynchronous CookieManager.removeAllCookies on worker thread to avoid races or main-thread deadlock.
            if (cookiesSpec != null && cookiesSpec.optBoolean("clear", false)) {
                val clearLatch = CountDownLatch(1)
                mainHandler.post {
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.removeAllCookies { clearLatch.countDown() }
                    }.onFailure {
                        clearLatch.countDown()
                    }
                }
                clearLatch.await(3, TimeUnit.SECONDS)
            }

            if (job.isCancelled) return JSONObject()

            val isRemoteUrl = url.isNotEmpty()
            val isLocalHtmlFile = !isRemoteUrl && sourceFile != null

            mainHandler.post {
                var vDisplay: VirtualDisplay? = null
                var presentation: Presentation? = null
                var reader: ImageReader? = null
                var readerThread: HandlerThread? = null
                var wv: WebView? = null
                val imageWaitLatch = AtomicReference<CountDownLatch?>(null)
                val rafBridge = RafBridge()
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

                    var displayCtx: Context = appContext

                    if (preferHardware) {
                        runCatching {
                            val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                            val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                            val thread = HandlerThread("pi-webrender-img-${System.nanoTime()}").apply { start() }
                            val threadHandler = Handler(thread.looper)
                            imgReader.setOnImageAvailableListener({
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
                                displayCtx = appContext.createDisplayContext(vd.display)
                            } else {
                                runCatching { imgReader.setOnImageAvailableListener(null, null) }
                                runCatching { imgReader.close() }
                                runCatching { thread.quitSafely() }
                            }
                        }.onFailure {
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

                    val webView = WebView(displayCtx)
                    wv = webView
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                    webView.addJavascriptInterface(rafBridge, "__piRafBridge")
                    if (vDisplay == null) {
                        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    webView.setBackgroundColor(if (mode == "extract") Color.WHITE else Color.TRANSPARENT)
                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        allowContentAccess = false
                        if (isRemoteUrl) {
                            allowFileAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                        } else {
                            allowFileAccess = true
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = isLocalHtmlFile
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                        }
                        cacheMode = WebSettings.LOAD_DEFAULT
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        if (userAgent != null) userAgentString = userAgent
                    }
                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                            if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                recordError(msg.message())
                            }
                            return true
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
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
                                if (request.isForMainFrame) {
                                    mainHttpStatus.set(status)
                                }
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

                    if (vDisplay != null) {
                        val pres = object : Presentation(displayCtx, vDisplay!!.display) {}
                        pres.setContentView(webView)
                        val shown = runCatching { pres.show() }.isSuccess
                        if (shown) {
                            presentation = pres
                        } else {
                            // Presentation.show() failed (e.g. BadTokenException on non-Activity Context); fall back to software rendering.
                            runCatching { pres.dismiss() }
                            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                            runCatching { vDisplay?.release() }
                            runCatching { reader?.setOnImageAvailableListener(null, null) }
                            runCatching { reader?.close() }
                            runCatching { readerThread?.quitSafely() }
                            vDisplay = null
                            reader = null
                            readerThread = null
                            presentation = null
                            webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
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
                        imageWaitLatch = imageWaitLatch,
                        rafBridge = rafBridge,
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
                            val baseUrl = "file://${sourceFile.parentFile?.absolutePath ?: ""}/"
                            val html = sourceFile.readText(Charsets.UTF_8)
                            webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                        }
                        else -> {
                            val baseUrl = DeviceWorkspace.shellPath()?.let { "file://$it/" } ?: "about:blank"
                            webView.loadDataWithBaseURL(baseUrl, htmlInline, "text/html", "UTF-8", null)
                        }
                    }
                } catch (error: Throwable) {
                    runCatching { presentation?.dismiss() }
                    runCatching { vDisplay?.release() }
                    runCatching { reader?.setOnImageAvailableListener(null, null) }
                    runCatching { reader?.close() }
                    runCatching { readerThread?.quitSafely() }
                    runCatching { wv?.destroy() }
                    loadError.compareAndSet(null, error.message ?: "WebView init failed")
                    loadLatch.countDown()
                }
            }

            // Wait for page load while staying responsive to cancellation.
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
            if (!pageLoaded) {
                throw IllegalStateException("WebView 加载页面超时（20s）。")
            }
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
                val jsEvalOut = if (evalJs != null) evalJsSync(host, evalJs) else null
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
                    if (cookiesSpec?.optBoolean("get", false) == true && finalUrl.isNotEmpty()) {
                        val cm = CookieManager.getInstance()
                        cm.flush()
                        put("cookies", cm.getCookie(finalUrl) ?: "")
                    }
                    synchronized(consoleErrors) {
                        if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                    }
                }

                if (outFile != null) {
                    if (job.isCancelled) return JSONObject()
                    job.updateProgress(85, "capturing_screenshot")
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
            if (mode != "video") {
                job.updateProgress(40, "capturing_image")
                if (evalJs != null) evalJsSync(host, evalJs)
                if (timeMs > 0L) stepWebClock(host, timeMs)
                waitNextAnimationFrame(host, job)
                if (job.isCancelled) return JSONObject()
                ensureWebHostAlive(host, loadError)

                val bmp = captureHostBitmap(host, width, height, reusable = null, job = job)
                try {
                    writeCompressedBitmap(bmp, targetFile, imageFormat, quality)
                } finally {
                    bmp.recycle()
                }
                return JSONObject().apply {
                    put("mode", "image")
                    put("format", normalizeImageFormat(imageFormat))
                    put("hardware", host.isHardware)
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

            if (evalJs != null) evalJsSync(host, evalJs)
            if (job.isCancelled) return JSONObject()
            ensureWebHostAlive(host, loadError)

            val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
            val frameBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val swCanvas = if (host.isHardware) null else Canvas(frameBmp)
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
                ) { surface, _, presentationTimeUs, encWidth, encHeight ->
                    ensureWebHostAlive(host, loadError)
                    val tMs = presentationTimeUs / 1000L
                    stepWebClock(host, tMs)
                    if (host.isHardware) {
                        waitNextAnimationFrame(host, job)
                        if (job.isCancelled) return@encodeSurfaceFrames
                        ensureWebHostAlive(host, loadError)
                        val frame = captureHostBitmap(host, width, height, reusable = frameBmp, job = job)
                        try {
                            drawBitmapToSurface(surface, frame, encWidth, encHeight)
                        } finally {
                            if (frame !== frameBmp) frame.recycle()
                        }
                    } else {
                        drawWebViewIntoCanvas(host, frameBmp, requireNotNull(swCanvas))
                        drawBitmapToSurface(surface, frameBmp, encWidth, encHeight)
                    }
                }
            } finally {
                frameBmp.recycle()
            }

            return JSONObject().apply {
                put("mode", "video")
                put("hardware", host.isHardware)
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

    private fun drawBitmapToSurface(surface: Surface, bmp: Bitmap, encWidth: Int, encHeight: Int) {
        val surfaceCanvas = surface.lockHardwareCanvas()
        try {
            if (bmp.width == encWidth && bmp.height == encHeight) {
                surfaceCanvas.drawBitmap(bmp, 0f, 0f, null)
            } else {
                surfaceCanvas.drawBitmap(
                    bmp,
                    Rect(0, 0, bmp.width, bmp.height),
                    Rect(0, 0, encWidth, encHeight),
                    null,
                )
            }
        } finally {
            surface.unlockCanvasAndPost(surfaceCanvas)
        }
    }

    private fun captureHostBitmap(
        host: OffscreenWebHost,
        width: Int,
        height: Int,
        reusable: Bitmap?,
        job: MediaJobManager.JobHandle,
    ): Bitmap {
        val reader = host.imageReader
        if (reader != null && host.isHardware && !host.isDead) {
            val imgLatch = CountDownLatch(1)
            host.imageWaitLatch.set(imgLatch)
            try {
                val redrawLatch = CountDownLatch(1)
                mainHandler.post {
                    if (!host.isDead) {
                        runCatching { host.webView.invalidate() }
                    }
                    redrawLatch.countDown()
                }
                redrawLatch.await(2, TimeUnit.SECONDS)

                // Check immediately for a frame already queued by requestAnimationFrame, then wait on OnImageAvailableListener.
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250L)
                while (!job.isCancelled && !host.isDead) {
                    val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                    if (img != null) {
                        return try {
                            imageToBitmap(img, width, height, reusable)
                        } finally {
                            img.close()
                        }
                    }
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    val currentLatch = CountDownLatch(1)
                    host.imageWaitLatch.set(currentLatch)
                    // Re-check once after arming latch so an image arriving right before set() is never missed.
                    val retryImg = runCatching { reader.acquireLatestImage() }.getOrNull()
                    if (retryImg != null) {
                        return try {
                            imageToBitmap(retryImg, width, height, reusable)
                        } finally {
                            retryImg.close()
                        }
                    }
                    currentLatch.await(remainingMs.coerceAtMost(80L), TimeUnit.MILLISECONDS)
                }
            } finally {
                host.imageWaitLatch.set(null)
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

    private fun waitNextAnimationFrame(host: OffscreenWebHost, job: MediaJobManager.JobHandle) {
        if (job.isCancelled || host.isDead) return
        val (token, latch) = host.rafBridge.register()
        val script = """
            (() => {
              const done = () => {
                if (window.__piRafBridge && typeof window.__piRafBridge.onFrame === 'function') {
                  window.__piRafBridge.onFrame('$token');
                }
              };
              if (typeof requestAnimationFrame === 'function') {
                requestAnimationFrame(() => requestAnimationFrame(done));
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
                runCatching {
                    host.webView.evaluateJavascript(script, null)
                }.onFailure {
                    latch.countDown()
                }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L)
            while (!job.isCancelled && !host.isDead) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) break
                if (latch.await(remainingMs.coerceAtMost(100L), TimeUnit.MILLISECONDS)) break
            }
        } finally {
            host.rafBridge.remove(token)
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
            }.onFailure {
                latch.countDown()
            }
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

    private fun stepWebClock(host: OffscreenWebHost, timeMs: Long) {
        if (host.isDead) return
        val latch = CountDownLatch(1)
        val script = "if (typeof window.__renderAt === 'function') { window.__renderAt($timeMs); } true;"
        mainHandler.post {
            if (host.isDead) {
                latch.countDown()
                return@post
            }
            runCatching {
                host.webView.evaluateJavascript(script) { latch.countDown() }
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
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
        runCatching { host.webView.removeJavascriptInterface("__piRafBridge") }
        runCatching { host.presentation?.dismiss() }
        runCatching { host.virtualDisplay?.release() }
        runCatching { host.imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { host.imageReader?.close() }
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

    // --------------------------------------------------- MediaCodec + Muxer ----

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
                        // Disable B-frames so output order strictly matches input order for exact CFR timestamps.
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

        // Scale down proportionally if the combined width x height exceeds encoder macroblock/pixel limits.
        val fallbackCaps = listOf(1920 to 1080, 1280 to 720, 960 to 540)
        for ((capLong, capShort) in fallbackCaps) {
            val targetMaxW = if (w >= h) capLong else capShort
            val targetMaxH = if (w >= h) capShort else capLong
            val scale = minOf(targetMaxW.toDouble() / w.toDouble(), targetMaxH.toDouble() / h.toDouble(), 1.0)
            val candW = alignDown((w * scale).toInt().coerceIn(minW, maxW), wAlign, minW)
            val candH = alignDown((h * scale).toInt().coerceIn(minH, maxH), hAlign, minH)
            if (videoCaps.isSizeSupported(candW, candH)) {
                return candW to candH
            }
        }
        w = alignDown(w, 16, minW)
        h = alignDown(h, 16, minH)
        return w to h
    }

    private fun alignDown(value: Int, alignment: Int, minValue: Int): Int {
        val step = alignment.coerceAtLeast(2)
        val aligned = (value / step) * step
        if (aligned >= minValue) return aligned
        val roundedUp = ((minValue + step - 1) / step) * step
        return roundedUp
    }

    private fun acquireVideoEncodeSlot(job: MediaJobManager.JobHandle): Boolean {
        while (!job.isCancelled) {
            if (videoEncodeSemaphore.tryAcquire(200L, TimeUnit.MILLISECONDS)) {
                return true
            }
        }
        return false
    }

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
        renderFrame: (surface: Surface, frameIndex: Int, presentationTimeUs: Long, encWidth: Int, encHeight: Int) -> Unit,
    ): EncodeResult {
        if (!acquireVideoEncodeSlot(job)) {
            return EncodeResult(mime = videoMime, width = width, height = height, writtenFrames = 0)
        }
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: Surface? = null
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
                                    // Enforce exact CFR timestamps without cumulative integer-division drift.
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
                renderFrame(inputSurface, i, ptsUs, actualWidth, actualHeight)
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
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 tileMode：$raw（仅支持 clamp、repeat、mirror）。"),
        )
    }

    private fun resolveOutputExtension(mode: String, format: String): String = when {
        mode == "video" -> "mp4"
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
                val canvas = Canvas(target)
                canvas.drawBitmap(raw, Rect(0, 0, width, height), Rect(0, 0, width, height), null)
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
                else -> {
                    warnings.add("uniform '$k' 类型不受支持，已跳过。")
                }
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
