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

internal fun GpuRenderEngine.resolveWebRenderTargetImpl(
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

internal fun GpuRenderEngine.startWebRenderImpl(context: Context, spec: JSONObject): JSONObject {
    val capturedCwd = MediaPathResolver.currentRequestCwd()
    val itemsArr = spec.optJSONArray("items") ?: spec.optJSONArray("batch")
    if (itemsArr != null && itemsArr.length() > 0) {
        return startWebRenderBatch(context, spec, itemsArr, capturedCwd)
    }

    val framesArr = spec.optJSONArray("frames")
    val hasMultiFrames = framesArr != null && framesArr.length() > 0
    val rawUrl = optStr(spec, "url")
    val rawHtmlInline = if (spec.has("html") && !spec.isNull("html")) spec.optString("html", "") else ""
    val rawHtmlPath = optStr(spec, "htmlPath")

    val rawMode = optStr(spec, "mode").lowercase()
    val rawFormat = optStr(spec, "format").lowercase()
    val defaultMode = when {
        hasMultiFrames -> "image"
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

    val target = resolveWebRenderTarget(
        rawUrl = rawUrl,
        rawHtmlInline = rawHtmlInline,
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
internal fun GpuRenderEngine.startWebRenderBatch(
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
        val rawItemUrl = optStr(item, "url")
        val rawItemHtml = if (item.has("html") && !item.isNull("html")) item.optString("html", "") else ""
        val rawItemHtmlPath = optStr(item, "htmlPath")
        val target = resolveWebRenderTarget(
            rawUrl = rawItemUrl,
            rawHtmlInline = rawItemHtml,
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

internal fun GpuRenderEngine.checkoutWarmHost(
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

internal fun GpuRenderEngine.returnOrDestroyWebHost(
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
internal fun GpuRenderEngine.runWebRenderPipeline(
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
            ?: runCatching { DeviceWorkspace.resolveHostDir(context) }.getOrNull()?.takeIf { it.isDirectory }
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

internal fun GpuRenderEngine.createPinnedDensityContext(base: Context, densityDpi: Int): Context {
    val cfg = Configuration(base.resources.configuration).apply {
        this.densityDpi = densityDpi
        this.fontScale = 1.0f
    }
    return base.createConfigurationContext(cfg)
}

internal fun GpuRenderEngine.loadContentIntoWebView(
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
internal fun GpuRenderEngine.resolveCookieGetUrlImpl(cookiesSpec: JSONObject?, fallbackUrl: String): String? {
    if (cookiesSpec == null || !cookiesSpec.has("get")) return null
    return resolveCookieGetValue(cookiesSpec.opt("get"), fallbackUrl)
}

internal fun GpuRenderEngine.resolveCookieGetValueImpl(raw: Any?, fallbackUrl: String): String? = when (raw) {
    is Boolean -> if (raw && fallbackUrl.isNotEmpty()) fallbackUrl else null
    is String -> raw.trim().takeIf { it.isNotEmpty() } ?: fallbackUrl.takeIf { it.isNotEmpty() }
    else -> null
}

internal fun GpuRenderEngine.layoutWebViewSoftware(wv: WebView, width: Int, height: Int) {
    val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
    wv.measure(wSpec, hSpec)
    wv.layout(0, 0, width, height)
}

internal fun GpuRenderEngine.ensureWebHostAlive(host: OffscreenWebHost, loadError: AtomicReference<String?>) {
    if (host.isDead) {
        throw IllegalStateException(host.fatalError ?: loadError.get() ?: "WebView 渲染进程已终止。")
    }
}

internal fun GpuRenderEngine.captureHostBitmap(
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
internal fun GpuRenderEngine.buildWebStepHelperScriptImpl(bridgeName: String, secret: String): String {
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
internal fun GpuRenderEngine.stepWebClockAndWaitFrame(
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
internal fun GpuRenderEngine.awaitVisualStateCommit(host: OffscreenWebHost, job: MediaJobManager.JobHandle, timeoutMs: Long = 1_500L) {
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

internal fun GpuRenderEngine.waitNextAnimationFrame(host: OffscreenWebHost, job: MediaJobManager.JobHandle) {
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
internal fun GpuRenderEngine.jsonStringLiteralImpl(raw: String): String = buildString(raw.length + 2) {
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
internal fun GpuRenderEngine.buildAsyncEvalWrapperImpl(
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
internal fun GpuRenderEngine.evalJsAsyncAware(host: OffscreenWebHost, script: String, timeoutMs: Long): String {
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

internal fun GpuRenderEngine.waitForDomSelector(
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

internal fun GpuRenderEngine.evalJsSync(host: OffscreenWebHost, script: String): String {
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

internal fun GpuRenderEngine.parseEvaluatedJsonObject(raw: String): JSONObject {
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

internal fun GpuRenderEngine.stepWebClock(host: OffscreenWebHost, timeMs: Long): Boolean {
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

internal fun GpuRenderEngine.drawWebViewIntoCanvas(host: OffscreenWebHost, bmp: Bitmap, canvas: Canvas) {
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

internal fun GpuRenderEngine.destroyWebHost(host: OffscreenWebHost?) {
    if (host == null) return
    host.markDead()
    if (Looper.myLooper() == Looper.getMainLooper()) {
        destroyWebHostOnMain(host)
    } else {
        mainHandler.post { destroyWebHostOnMain(host) }
    }
}

internal fun GpuRenderEngine.destroyWebHostOnMain(host: OffscreenWebHost) {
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

internal fun GpuRenderEngine.sleepCancellable(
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

