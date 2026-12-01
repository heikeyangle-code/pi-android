package app.pi.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Offscreen GPU rendering engine:
 *  1. **AGSL (`RuntimeShader` + `HardwareRenderer` + `RenderNode`, Android 13+)**:
 *     Renders procedural shaders or photo filters directly on GPU into PNG/JPEG or
 *     deterministic fixed-FPS MP4 via `MediaCodec.createInputSurface()` + `MediaMuxer`.
 *  2. **Deterministic `WebView` + `MediaCodec`**:
 *     Loads local HTML/CSS/SVG/Canvas/WebGL scenes offscreen, drives `window.__renderAt(ms)`
 *     step-by-step at exact frame timestamps, and hardware-encodes into PNG/JPEG or MP4
 *     with zero frame drops.
 */
object GpuRenderEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pi-gpu-render").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------ AGSL ----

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
        val mode = spec.optString("mode", "image").trim().lowercase()
        val width = alignEven(spec.optInt("width", 1080).coerceIn(64, 3840))
        val height = alignEven(spec.optInt("height", 1920).coerceIn(64, 3840))
        val fps = spec.optInt("fps", 30).coerceIn(1, 60)
        val durationMs = spec.optLong("durationMs", 3000L).coerceIn(100L, 120_000L)
        val timeSec = spec.optDouble("timeSec", 0.0).toFloat()
        val bitrate = spec.optInt("bitrate", 8_000_000).coerceIn(500_000, 40_000_000)
        val format = spec.optString("format", if (mode == "video") "mp4" else "png").trim().lowercase()
        val inputImagePath = spec.optString("inputImage").trim().takeIf { it.isNotEmpty() }
        val uniforms = parseUniforms(spec.optJSONObject("uniforms"))
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

        val defaultExt = if (mode == "video") "mp4" else if (format == "jpg" || format == "jpeg") "jpg" else "png"
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "shader_${System.currentTimeMillis()}.$defaultExt",
        )

        val job = MediaJobManager.create("shader_render")
        job.updateProgress(0, "compiling_agsl")

        workerPool.execute {
            if (job.isCancelled) return@execute
            try {
                val inputBitmap = inputImagePath?.let { path ->
                    val f = MediaPathResolver.resolveExistingFile(context, path)
                    BitmapFactory.decodeFile(f.absolutePath)
                        ?: throw IllegalArgumentException("无法解码输入图片：$path")
                }
                try {
                    val result = if (mode == "video") {
                        renderAgslVideo(
                            context = context,
                            agsl = agsl,
                            width = width,
                            height = height,
                            durationMs = durationMs,
                            fps = fps,
                            bitrate = bitrate,
                            uniforms = uniforms,
                            inputBitmap = inputBitmap,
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
                            uniforms = uniforms,
                            inputBitmap = inputBitmap,
                            outFile = outFile,
                            useJpeg = defaultExt == "jpg",
                            job = job,
                        )
                    }
                    if (!job.isCancelled) {
                        if (saveToGallery) {
                            runCatching {
                                result.put(
                                    "gallery",
                                    MediaLibraryEngine.saveToGallery(context, outFile.absolutePath, outFile.name, album),
                                )
                            }.onFailure { result.put("galleryError", it.message ?: "save failed") }
                        }
                        job.complete(result)
                    }
                } finally {
                    inputBitmap?.recycle()
                }
            } catch (error: Exception) {
                job.fail("AGSL 渲染失败：${error.message}")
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
        uniforms: Map<String, FloatArray>,
        inputBitmap: Bitmap?,
    ): RuntimeShader {
        val shader = RuntimeShader(agsl)
        runCatching { shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
        runCatching { shader.setFloatUniform("uTime", timeSec) }
        if (inputBitmap != null) {
            val bmpShader = BitmapShader(inputBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            runCatching { shader.setInputShader("uInput", bmpShader) }
            runCatching { shader.setFloatUniform("uInputSize", inputBitmap.width.toFloat(), inputBitmap.height.toFloat()) }
        }
        for ((name, values) in uniforms) {
            runCatching {
                when (values.size) {
                    1 -> shader.setFloatUniform(name, values[0])
                    2 -> shader.setFloatUniform(name, values[0], values[1])
                    3 -> shader.setFloatUniform(name, values[0], values[1], values[2])
                    4 -> shader.setFloatUniform(name, values[0], values[1], values[2], values[3])
                    else -> shader.setFloatUniform(name, values)
                }
            }
        }
        return shader
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun renderAgslImage(
        context: Context,
        agsl: String,
        width: Int,
        height: Int,
        timeSec: Float,
        uniforms: Map<String, FloatArray>,
        inputBitmap: Bitmap?,
        outFile: File,
        useJpeg: Boolean,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        job.updateProgress(25, "gpu_draw")
        val shader = configureAgslShader(agsl, width, height, timeSec, uniforms, inputBitmap)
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
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()

            val image = imageReader.acquireLatestImage()
                ?: throw IllegalStateException("HardwareRenderer 未产出帧。")
            val bmp = try {
                imageToBitmap(image, width, height)
            } finally {
                image.close()
            }
            try {
                job.updateProgress(80, "saving")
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
        } finally {
            runCatching { renderer.destroy() }
            runCatching { imageReader.close() }
        }

        return JSONObject().apply {
            put("mode", "image")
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
        uniforms: Map<String, FloatArray>,
        inputBitmap: Bitmap?,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
        val shader = configureAgslShader(agsl, width, height, 0f, uniforms, inputBitmap)
        val paint = Paint().apply { this.shader = shader }

        encodeSurfaceFrames(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            totalFrames = totalFrames,
            outFile = outFile,
            job = job,
        ) { surface, frameIndex, presentationTimeUs ->
            val timeSec = presentationTimeUs / 1_000_000f
            runCatching { shader.setFloatUniform("uTime", timeSec) }
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        }

        return JSONObject().apply {
            put("mode", "video")
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("width", width)
            put("height", height)
            put("fps", fps)
            put("durationMs", durationMs)
            put("frames", totalFrames)
            put("bytes", outFile.length())
        }
    }

    // -------------------------------------------------------------- WebView ----

    fun startWebRender(context: Context, spec: JSONObject): JSONObject {
        val htmlInline = spec.optString("html").trim()
        val htmlPath = spec.optString("htmlPath").trim()
        if (htmlInline.isEmpty() && htmlPath.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "web_render 需要提供 html 或 htmlPath。"),
            )
        }
        val mode = spec.optString("mode", "video").trim().lowercase()
        val width = alignEven(spec.optInt("width", 1080).coerceIn(64, 2160))
        val height = alignEven(spec.optInt("height", 1920).coerceIn(64, 2160))
        val fps = spec.optInt("fps", 30).coerceIn(1, 60)
        val durationMs = spec.optLong("durationMs", 3000L).coerceIn(100L, 120_000L)
        val timeMs = spec.optLong("timeMs", 0L).coerceAtLeast(0L)
        val bitrate = spec.optInt("bitrate", 8_000_000).coerceIn(500_000, 40_000_000)
        val format = spec.optString("format", if (mode == "video") "mp4" else "png").trim().lowercase()
        val saveToGallery = spec.optBoolean("saveToGallery", false)
        val album = spec.optString("album").takeIf { it.isNotBlank() }

        val sourceFile = if (htmlPath.isNotEmpty()) MediaPathResolver.resolveExistingFile(context, htmlPath) else null
        val defaultExt = if (mode == "video") "mp4" else if (format == "jpg" || format == "jpeg") "jpg" else "png"
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "web_${System.currentTimeMillis()}.$defaultExt",
        )

        val job = MediaJobManager.create("web_render")
        job.updateProgress(0, "loading_webview")

        workerPool.execute {
            if (job.isCancelled) return@execute
            try {
                val result = runWebRenderPipeline(
                    context = context,
                    htmlInline = htmlInline,
                    sourceFile = sourceFile,
                    mode = mode,
                    width = width,
                    height = height,
                    fps = fps,
                    durationMs = durationMs,
                    timeMs = timeMs,
                    bitrate = bitrate,
                    useJpeg = defaultExt == "jpg",
                    outFile = outFile,
                    job = job,
                )
                if (!job.isCancelled) {
                    if (saveToGallery) {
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
                job.fail("WebView 渲染失败：${error.message}")
            }
        }
        return job.toJson()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runWebRenderPipeline(
        context: Context,
        htmlInline: String,
        sourceFile: File?,
        mode: String,
        width: Int,
        height: Int,
        fps: Int,
        durationMs: Long,
        timeMs: Long,
        bitrate: Int,
        useJpeg: Boolean,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ): JSONObject {
        val webViewRef = AtomicReference<WebView?>(null)
        val loadLatch = CountDownLatch(1)
        val loadError = AtomicReference<String?>(null)
        val consoleErrors = ArrayList<String>()

        mainHandler.post {
            try {
                val wv = WebView(context.applicationContext)
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                wv.setBackgroundColor(Color.TRANSPARENT)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = true
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = true
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            synchronized(consoleErrors) {
                                if (consoleErrors.size < 10) consoleErrors.add(msg.message())
                            }
                        }
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        loadLatch.countDown()
                    }
                }
                val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                wv.measure(wSpec, hSpec)
                wv.layout(0, 0, width, height)
                webViewRef.set(wv)

                if (sourceFile != null) {
                    val baseUrl = "file://${sourceFile.parentFile?.absolutePath ?: ""}/"
                    val html = sourceFile.readText(Charsets.UTF_8)
                    wv.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                } else {
                    val baseUrl = DeviceWorkspace.shellPath()?.let { "file://$it/" } ?: "about:blank"
                    wv.loadDataWithBaseURL(baseUrl, htmlInline, "text/html", "UTF-8", null)
                }
            } catch (error: Exception) {
                loadError.set(error.message ?: "WebView init failed")
                loadLatch.countDown()
            }
        }

        if (!loadLatch.await(15, TimeUnit.SECONDS)) {
            destroyWebView(webViewRef.get())
            throw IllegalStateException("WebView 加载页面超时（15s）。")
        }
        loadError.get()?.let {
            destroyWebView(webViewRef.get())
            throw IllegalStateException(it)
        }
        val wv = webViewRef.get() ?: throw IllegalStateException("WebView 初始化失败。")

        // Allow fonts/layout one short settle tick.
        Thread.sleep(120L)

        try {
            if (mode != "video") {
                job.updateProgress(40, "capturing_image")
                stepWebClock(wv, timeMs)
                val bmp = captureWebViewBitmap(wv, width, height)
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
                    put("mode", "image")
                    put("path", MediaPathResolver.toGuestPath(context, outFile))
                    put("hostPath", outFile.absolutePath)
                    put("width", width)
                    put("height", height)
                    put("bytes", outFile.length())
                    if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
                }
            }

            val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L).toInt()
            val frameBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val frameCanvas = Canvas(frameBmp)
            try {
                encodeSurfaceFrames(
                    width = width,
                    height = height,
                    fps = fps,
                    bitrate = bitrate,
                    totalFrames = totalFrames,
                    outFile = outFile,
                    job = job,
                ) { surface, frameIndex, presentationTimeUs ->
                    val tMs = presentationTimeUs / 1000L
                    stepWebClock(wv, tMs)
                    drawWebViewIntoCanvas(wv, frameBmp, frameCanvas)
                    val surfaceCanvas = surface.lockHardwareCanvas()
                    try {
                        surfaceCanvas.drawBitmap(frameBmp, 0f, 0f, null)
                    } finally {
                        surface.unlockCanvasAndPost(surfaceCanvas)
                    }
                }
            } finally {
                frameBmp.recycle()
            }

            return JSONObject().apply {
                put("mode", "video")
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                put("width", width)
                put("height", height)
                put("fps", fps)
                put("durationMs", durationMs)
                put("frames", totalFrames)
                put("bytes", outFile.length())
                if (consoleErrors.isNotEmpty()) put("consoleErrors", JSONArray(consoleErrors))
            }
        } finally {
            destroyWebView(wv)
        }
    }

    private fun stepWebClock(wv: WebView, timeMs: Long) {
        val latch = CountDownLatch(1)
        val script = "if (typeof window.__renderAt === 'function') { window.__renderAt($timeMs); } true;"
        mainHandler.post {
            wv.evaluateJavascript(script) { latch.countDown() }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun captureWebViewBitmap(wv: WebView, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawWebViewIntoCanvas(wv, bmp, canvas)
        return bmp
    }

    private fun drawWebViewIntoCanvas(wv: WebView, bmp: Bitmap, canvas: Canvas) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            bmp.eraseColor(Color.TRANSPARENT)
            wv.draw(canvas)
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun destroyWebView(wv: WebView?) {
        if (wv == null) return
        mainHandler.post {
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
    }

    // --------------------------------------------------- MediaCodec + Muxer ----

    private fun encodeSurfaceFrames(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        totalFrames: Int,
        outFile: File,
        job: MediaJobManager.JobHandle,
        renderFrame: (surface: Surface, frameIndex: Int, presentationTimeUs: Long) -> Unit,
    ) {
        if (outFile.exists()) outFile.delete()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var inputSurface: Surface? = null
        var muxerStarted = false
        var trackIndex = -1
        val bufferInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) codec.signalEndOfInputStream()
            val timeoutUs = if (endOfStream) 10_000L else 0L
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encoded: ByteBuffer? = codec.getOutputBuffer(outIndex)
                        if (encoded != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                            if (muxerStarted) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                            }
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

            val frameDurationUs = 1_000_000L / fps.toLong()
            for (i in 0 until totalFrames) {
                if (job.isCancelled) return
                val ptsUs = i * frameDurationUs
                renderFrame(inputSurface, i, ptsUs)
                drainEncoder(endOfStream = false)
                val pct = (((i + 1) * 95) / totalFrames).coerceIn(1, 95)
                job.updateProgress(pct, "rendering_frame_${i + 1}/$totalFrames")
            }
            drainEncoder(endOfStream = true)
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface?.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun imageToBitmap(image: android.media.Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        if (paddedWidth == width) return raw
        val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
        raw.recycle()
        return cropped
    }

    private fun parseUniforms(obj: JSONObject?): Map<String, FloatArray> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, FloatArray>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = obj.opt(k)) {
                is Number -> out[k] = floatArrayOf(v.toFloat())
                is JSONArray -> out[k] = FloatArray(v.length()) { idx -> v.optDouble(idx, 0.0).toFloat() }
            }
        }
        return out
    }

    private fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
