package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.TimestampWrapper
import androidx.media3.effect.lottie.LottieOverlay
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.WebViewPdfExporter
import app.pi.bridge.media.CompositionDraftStore
import app.pi.bridge.media.PiMuxerFactory
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pi Media Architecture v4 — Unified Hardware Studio Engine.
 */
@OptIn(UnstableApi::class)
object PiStudioEngine {

    const val STUDIO_CACHE_DIR = StudioSegmentCache.CACHE_DIR_NAME

    private val renderExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "PiStudioRender").apply { isDaemon = true }
    }

    private data class CompiledStudioJob(
        val ir: StudioTimelineIr.TimelineIr,
        val plan: StudioSmartPlanner.ExecutionPlan,
        val baseDir: File?,
    )

    private fun compileAndPlan(
        context: Context,
        spec: JSONObject,
        previewMode: Boolean = false,
    ): CompiledStudioJob {
        val rawHtml = spec.optString("html", "").trim()
        val rawHtmlPath = spec.optString("htmlPath", "").ifBlank {
            spec.optString("projectPath", "").ifBlank { spec.optString("entry", "") }
        }.trim()
        val rawProjectDir = spec.optString("projectDir", "").trim()

        var baseDir: File? = null
        val ir: StudioTimelineIr.TimelineIr = when {
            rawHtml.isNotEmpty() || rawHtmlPath.isNotEmpty() || rawProjectDir.isNotEmpty() -> {
                val htmlContent: String
                when {
                    rawHtml.isNotEmpty() -> {
                        htmlContent = rawHtml
                        if (rawProjectDir.isNotEmpty()) {
                            baseDir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                        }
                    }
                    rawHtmlPath.isNotEmpty() -> {
                        val maybeDir = MediaPathResolver.resolveExistingDirectory(context, rawHtmlPath)
                        val entryFile = if (maybeDir != null && maybeDir.isDirectory) {
                            File(maybeDir, "index.html")
                        } else {
                            MediaPathResolver.resolveExistingFile(context, rawHtmlPath)
                        }
                        if (!entryFile.isFile) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "未找到 HTML 入口文件：${entryFile.name}", stage = "validation"),
                            )
                        }
                        baseDir = entryFile.parentFile
                        htmlContent = entryFile.readText(Charsets.UTF_8)
                    }
                    else -> {
                        val dir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$rawProjectDir", stage = "validation"),
                            )
                        val entryFile = File(dir, "index.html")
                        if (!entryFile.isFile) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                            )
                        }
                        baseDir = dir
                        htmlContent = entryFile.readText(Charsets.UTF_8)
                    }
                }
                StudioTimelineIr.compileHyperFramesHtml(
                    html = htmlContent,
                    baseDir = baseDir,
                    overrides = spec,
                )
            }
            else -> StudioTimelineIr.parseTimelineJson(spec)
        }

        val finalIr = if (previewMode) {
            val scale = min(1.0, 720.0 / max(ir.width, ir.height).coerceAtLeast(1).toDouble())
            ir.copy(
                width = StudioTimelineIr.alignEven((ir.width * scale).roundToInt().coerceAtLeast(360)),
                height = StudioTimelineIr.alignEven((ir.height * scale).roundToInt().coerceAtLeast(360)),
                fps = min(ir.fps, 24),
                quality = "fast",
            )
        } else {
            ir
        }

        val explicitResize = spec.has("width") || spec.has("height") ||
            spec.optJSONObject("output")?.let { it.has("width") || it.has("height") } == true
        val plan = StudioSmartPlanner.plan(
            context = context,
            ir = finalIr,
            baseDir = baseDir,
            explicitResize = explicitResize || previewMode,
        )
        return CompiledStudioJob(finalIr, plan, baseDir)
    }

    fun check(context: Context, spec: JSONObject): JSONObject {
        val compiled = compileAndPlan(context, spec, previewMode = false)
        val ir = compiled.ir
        val plan = compiled.plan
        val issuesArr = JSONArray()
        for (iss in ir.issues) issuesArr.put(iss.toJson())
        return JSONObject()
            .put("valid", !ir.hasBlockingErrors())
            .put("sourceKind", ir.sourceKind)
            .put("compositionId", ir.compositionId)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("fps", ir.fps)
            .put("durationMs", ir.durationMs)
            .put("container", ir.container)
            .put("tier", plan.tier.id)
            .put("plan", plan.toJson())
            .put("videoClipCount", ir.videoClips.size)
            .put("audioTrackCount", ir.audioTracks.size)
            .put("subtitleTrackCount", ir.subtitleTracks.size)
            .put("lottieLayerCount", ir.lottieLayers.size)
            .put("hasHtmlGraphics", ir.hasHtmlGraphics)
            .put("htmlIsStaticPromotable", ir.htmlIsStaticPromotable)
            .put("issues", issuesArr)
    }

    fun still(context: Context, spec: JSONObject): JSONObject {
        val compiled = compileAndPlan(context, spec, previewMode = false)
        val ir = compiled.ir
        val timeMs = spec.optLong("timeMs", 0L).coerceIn(0L, max(0L, ir.durationMs))
        val format = spec.optString("format", "png").trim().lowercase(Locale.US)
        val ext = when (format) {
            "jpg", "jpeg" -> "jpg"
            "webp" -> "webp"
            else -> "png"
        }
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.ifBlank { null },
            defaultName = "studio_still_${System.currentTimeMillis()}.$ext",
        )
        outFile.parentFile?.mkdirs()

        val bmp: Bitmap = if (ir.assembledHtml != null && ir.hasHtmlGraphics) {
            captureHtmlStillBitmap(
                context = context.applicationContext,
                html = ir.assembledHtml,
                baseDir = compiled.baseDir,
                authoredW = ir.authoredWidth,
                authoredH = ir.authoredHeight,
                outW = ir.width,
                outH = ir.height,
                timeMs = timeMs,
            )
        } else if (ir.videoClips.isNotEmpty()) {
            captureVideoClipStillBitmap(context, compiled.baseDir, ir.videoClips.first(), timeMs, ir.width, ir.height)
        } else {
            Bitmap.createBitmap(ir.width, ir.height, Bitmap.Config.ARGB_8888).apply {
                eraseColor(ir.backgroundColorArgb)
            }
        }

        val compressFmt = when (ext) {
            "jpg" -> Bitmap.CompressFormat.JPEG
            "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            else -> Bitmap.CompressFormat.PNG
        }
        val quality = spec.optInt("quality", if (ext == "png") 100 else 92).coerceIn(10, 100)
        try {
            FileOutputStream(outFile).use { fos ->
                bmp.compress(compressFmt, quality, fos)
            }
        } finally {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }

        val guestOut = MediaPathResolver.toGuestPath(context, outFile)
        val fileLen = outFile.length()
        return JSONObject()
            .put("path", guestOut)
            .put("outputPath", guestOut)
            .put("hostPath", outFile.absolutePath)
            .put("bytes", fileLen)
            .put("sizeBytes", fileLen)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("timeMs", timeMs)
            .put("format", ext)
    }

    private fun captureHtmlStillBitmap(
        context: Context,
        html: String,
        baseDir: File?,
        authoredW: Int,
        authoredH: Int,
        outW: Int,
        outH: Int,
        timeMs: Long,
    ): Bitmap {
        val mainHandler = Handler(Looper.getMainLooper())
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val latch = CountDownLatch(1)
        val bmpRef = AtomicReference<Bitmap?>(null)
        val errRef = AtomicReference<Throwable?>(null)
        val prepared = StudioGpuEffects.injectDeterministicClockShim(html, authoredW, authoredH, outW, outH, transparentBg = false)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        mainHandler.post {
            try {
                val wv = WebView(context).apply {
                    setBackgroundColor(Color.BLACK)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.useWideViewPort = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                }
                val wSpec = View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY)
                wv.measure(wSpec, hSpec)
                wv.layout(0, 0, outW, outH)
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val req = request ?: return null
                        return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        wv.evaluateJavascript("window.__piStudioSeek && window.__piStudioSeek($timeMs);") {
                            wv.postDelayed({
                                try {
                                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                                    val canvas = Canvas(bmp)
                                    wv.draw(canvas)
                                    bmpRef.set(bmp)
                                } catch (t: Throwable) {
                                    errRef.set(t)
                                } finally {
                                    runCatching { wv.stopLoading(); wv.destroy() }
                                    latch.countDown()
                                }
                            }, 80L)
                        }
                    }
                }
                wv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
            } catch (t: Throwable) {
                errRef.set(t)
                latch.countDown()
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染超时（15s）。", stage = "still"))
        }
        errRef.get()?.let {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still"))
        }
        return bmpRef.get()
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
    }

    private fun captureVideoClipStillBitmap(
        context: Context,
        baseDir: File?,
        clip: StudioTimelineIr.VideoClipIr,
        timeMs: Long,
        outW: Int,
        outH: Int,
    ): Bitmap {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
        val rawBmp: Bitmap? = if (clip.isImage) {
            if (uri.scheme == "file" && uri.path != null) {
                BitmapFactory.decodeFile(uri.path)
            } else {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme == "file" && uri.path != null) {
                    retriever.setDataSource(uri.path)
                } else {
                    retriever.setDataSource(context, uri)
                }
                retriever.getFrameAtTime((clip.inMs + timeMs) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime((clip.inMs + timeMs) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                runCatching { retriever.release() }
            }
        }
        val src = rawBmp ?: throw DeviceActionException(
            DeviceDenial(DeviceDenial.ERROR, "无法从素材抽取帧：${clip.src}", stage = "still"),
        )
        if (src.width == outW && src.height == outH) return src
        val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    fun pdf(context: Context, spec: JSONObject): JSONObject {
        val rawHtml = spec.optString("html", "").trim()
        val rawPath = spec.optString("htmlPath", "").ifBlank { spec.optString("entry", "") }.trim()
        var baseDir: File? = null
        val htmlContent = when {
            rawHtml.isNotEmpty() -> {
                val proj = spec.optString("projectDir", "").trim()
                if (proj.isNotEmpty()) baseDir = MediaPathResolver.resolveExistingDirectory(context, proj)
                rawHtml
            }
            rawPath.isNotEmpty() -> {
                val f = MediaPathResolver.resolveExistingFile(context, rawPath)
                baseDir = f.parentFile
                f.readText(Charsets.UTF_8)
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "pdf 需要提供 html 或 htmlPath。", stage = "validation"),
            )
        }
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.ifBlank { null },
            defaultName = "studio_doc_${System.currentTimeMillis()}.pdf",
        )
        outFile.parentFile?.mkdirs()

        val options = WebViewPdfExporter.parseOptions(spec)
        val viewportW = spec.optInt("viewportWidth", 1080).coerceIn(320, 2400)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val readyLatch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val docHeightRef = AtomicReference(1400)
        val errRef = AtomicReference<Throwable?>(null)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        mainHandler.post {
            try {
                val wv = WebView(appContext).apply {
                    setBackgroundColor(options.backgroundColor)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.useWideViewPort = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                }
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, viewportW, 1600)
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val req = request ?: return null
                        return WebViewLocalMediaResponder.intercept(appContext, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        wv.evaluateJavascript("Math.max(document.body.scrollHeight, document.documentElement.scrollHeight, 600)") { raw ->
                            val h = raw?.trim()?.toDoubleOrNull()?.roundToInt()?.coerceIn(400, 32000) ?: 1600
                            docHeightRef.set(h)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, h)
                            wv.postDelayed({ readyLatch.countDown() }, 60L)
                        }
                    }
                }
                wvRef.set(wv)
                wv.loadDataWithBaseURL(baseUrl, htmlContent, "text/html", "UTF-8", null)
            } catch (t: Throwable) {
                errRef.set(t)
                readyLatch.countDown()
            }
        }
        try {
            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载超时（15s）。", stage = "pdf"))
            }
            errRef.get()?.let {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载失败：${it.message}", stage = "pdf"))
            }
            val wv = wvRef.get() ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "PDF WebView 初始化失败。", stage = "pdf"),
            )
            val result = WebViewPdfExporter.export(
                webView = wv,
                viewportWidthPx = viewportW,
                documentHeightPx = docHeightRef.get(),
                outFile = outFile,
                options = options,
            )
            val guestPdf = MediaPathResolver.toGuestPath(context, outFile)
            result.put("path", guestPdf)
            result.put("outputPath", guestPdf)
            result.put("hostPath", outFile.absolutePath)
            result.put("bytes", outFile.length())
            result.put("sizeBytes", outFile.length())
            return result
        } finally {
            mainHandler.post {
                runCatching { wvRef.getAndSet(null)?.let { it.stopLoading(); it.destroy() } }
            }
        }
    }

    fun startRender(
        context: Context,
        spec: JSONObject,
        previewMode: Boolean = false,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val compiled = compileAndPlan(appContext, spec, previewMode = previewMode)
        val ir = compiled.ir
        val plan = compiled.plan

        if (ir.hasBlockingErrors()) {
            val first = ir.issues.first { it.severity == "error" }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "编译校验失败（${first.rule}）：${first.message}", stage = "validation"),
            )
        }

        val rawOutPath = spec.optString("outputPath", "").ifBlank {
            spec.optJSONObject("output")?.optString("path", "").orEmpty()
        }.ifBlank { spec.optString("output", "") }.trim()

        val isDraft = spec.optBoolean("draft", false) ||
            spec.optJSONObject("output")?.optBoolean("previewOnly", false) == true ||
            rawOutPath.lowercase(Locale.US).endsWith(CompositionDraftStore.DRAFT_SUFFIX) ||
            rawOutPath.lowercase(Locale.US).endsWith(".pi-studio.json")

        if (isDraft) {
            val draftFile = MediaPathResolver.resolveOutputFile(
                context = appContext,
                raw = rawOutPath.ifBlank { null },
                defaultName = "studio_preview_${System.currentTimeMillis()}${CompositionDraftStore.DRAFT_SUFFIX}",
            )
            CompositionDraftStore.writeDraft(draftFile, spec)
            val guestDraft = MediaPathResolver.toGuestPath(appContext, draftFile)
            return JSONObject()
                .put("status", "completed")
                .put("draft", true)
                .put("path", guestDraft)
                .put("outputPath", guestDraft)
                .put("hostPath", draftFile.absolutePath)
                .put("tier", plan.tier.id)
                .put("durationMs", ir.durationMs)
                .put("width", ir.width)
                .put("height", ir.height)
        }

        val container = PiMuxerFactory.resolveContainer(ir.container, rawOutPath.ifBlank { null })
        val outFile = MediaPathResolver.resolveOutputFile(
            context = appContext,
            raw = rawOutPath.ifBlank { null },
            defaultName = "studio_${if (previewMode) "preview" else "render"}_${System.currentTimeMillis()}.${container.extension}",
        )
        outFile.parentFile?.mkdirs()

        val job = MediaJobManager.create(if (previewMode) "studio_preview" else "studio_render")
        val useCache = spec.optBoolean("useCache", true) && !container.isAudioOnly
        val verifyTimesMs = parseVerifyFrameTimes(spec, ir.durationMs)
        val waitSync = spec.optBoolean("sync", false)

        val task = Runnable {
            val startWallMs = System.currentTimeMillis()
            val tempFiles = ArrayList<File>()
            try {
                MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    if (useCache && verifyTimesMs.isEmpty()) {
                        val cached = StudioSegmentCache.lookup(appContext, plan.segmentFingerprint)
                        if (cached != null) {
                            job.updateProgress(90, "cache_hit")
                            cached.copyTo(outFile, overwrite = true)
                            val elapsed = System.currentTimeMillis() - startWallMs
                            job.complete(
                                buildResultJson(
                                    context = appContext,
                                    outFile = outFile,
                                    ir = ir,
                                    plan = plan,
                                    elapsedMs = elapsed,
                                    cacheHit = true,
                                    verifyFrames = emptyList(),
                                    parallelUsed = 1,
                                ),
                            )
                            return@withRequestCwd
                        }
                    }

                    val canParallelSplit = !previewMode &&
                        !container.isAudioOnly &&
                        plan.parallelWorkers > 1 &&
                        plan.tier == StudioTimelineIr.RenderTier.TIER_3_ZERO_COPY_WEBVIEW &&
                        ir.videoClips.isEmpty() &&
                        ir.durationMs >= 8_000L &&
                        verifyTimesMs.isEmpty()

                    var capturedVerify: List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> = emptyList()
                    var workersUsed = 1

                    if (canParallelSplit) {
                        workersUsed = plan.parallelWorkers
                        job.updateProgress(5, "parallel_encode_x$workersUsed")
                        executeParallelTier3Render(
                            context = appContext,
                            ir = ir,
                            plan = plan,
                            baseDir = compiled.baseDir,
                            container = container,
                            outFile = outFile,
                            workers = workersUsed,
                            job = job,
                            tempFiles = tempFiles,
                        )
                    } else {
                        job.updateProgress(5, plan.tier.id)
                        capturedVerify = executeSinglePassRender(
                            context = appContext,
                            ir = ir,
                            plan = plan,
                            baseDir = compiled.baseDir,
                            container = container,
                            outFile = outFile,
                            verifyTimesMs = verifyTimesMs,
                            job = job,
                            tempFiles = tempFiles,
                        )
                    }

                    if (useCache && container == PiMuxerFactory.OutputContainer.MP4 && outFile.isFile && outFile.length() > 1024L) {
                        StudioSegmentCache.store(appContext, plan.segmentFingerprint, outFile)
                    }

                    val saveToGallery = spec.optBoolean("saveToGallery", false) ||
                        spec.optJSONObject("output")?.optBoolean("saveToGallery", false) == true
                    val galleryAlbum = spec.optString("album", "").ifBlank {
                        spec.optJSONObject("output")?.optString("album", "").orEmpty()
                    }.ifBlank { null }

                    val elapsed = System.currentTimeMillis() - startWallMs
                    val resultJson = buildResultJson(
                        context = appContext,
                        outFile = outFile,
                        ir = ir,
                        plan = plan,
                        elapsedMs = elapsed,
                        cacheHit = false,
                        verifyFrames = capturedVerify,
                        parallelUsed = workersUsed,
                    )
                    if (saveToGallery && outFile.isFile) {
                        job.updateProgress(96, "saving_to_gallery")
                        runCatching {
                            app.pi.bridge.MediaLibraryEngine.saveToGallery(
                                context = appContext,
                                sourcePath = outFile.absolutePath,
                                displayName = null,
                                album = galleryAlbum,
                            )
                        }.onSuccess { saved ->
                            resultJson.put("gallery", saved)
                        }.onFailure { err ->
                            val warns = resultJson.optJSONArray("warnings") ?: JSONArray()
                            warns.put("写入相册失败（成片已保留在工作区）：${err.message}")
                            resultJson.put("warnings", warns)
                        }
                    }
                    job.complete(resultJson)
                }
            } catch (t: Throwable) {
                job.fail(t.message ?: t.javaClass.simpleName)
            } finally {
                for (f in tempFiles) runCatching { if (f.exists()) f.delete() }
            }
        }

        if (waitSync) {
            task.run()
            return job.toJson()
        }

        renderExecutor.submit(task)
        return JSONObject()
            .put("jobId", job.id)
            .put("status", "running")
            .put("tier", plan.tier.id)
            .put("outputPath", MediaPathResolver.toGuestPath(appContext, outFile))
            .put("plan", plan.toJson())
    }

    private fun executeSinglePassRender(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
        tempFiles: MutableList<File>,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        val frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = if (verifyTimesMs.isNotEmpty() && !container.isAudioOnly) {
            val tapDir = File(context.cacheDir, "studio_verify/${job.id}")
            StudioGpuEffects.InPipelineFrameTapEffect(verifyTimesMs, tapDir, maxWidth = 480)
        } else {
            null
        }

        val composition = buildMedia3Composition(
            context = context,
            ir = ir,
            plan = plan,
            baseDir = baseDir,
            container = container,
            tempFiles = tempFiles,
            frameTap = frameTap,
            segmentOffsetMs = segmentOffsetMs,
            segmentDurationMs = segmentDurationMs,
        )

        runTransformerSync(
            context = context,
            composition = composition,
            ir = ir,
            plan = plan,
            container = container,
            outFile = outFile,
            job = job,
            progressMin = 5,
            progressMax = 96,
        )

        frameTap?.awaitPendingEncodes(3_000L)
        return frameTap?.capturedFrames?.toList().orEmpty()
    }

    private fun executeParallelTier3Render(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        workers: Int,
        job: MediaJobManager.JobHandle,
        tempFiles: MutableList<File>,
    ) {
        val totalMs = ir.durationMs.coerceAtLeast(1000L)
        val chunkMs = totalMs / workers
        val segmentFiles = (0 until workers).map { idx ->
            File(context.cacheDir, "studio_seg_${job.id}_$idx.mp4").also { tempFiles.add(it) }
        }
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val futures = (0 until workers).map { idx ->
                val segStart = idx * chunkMs
                val segDur = if (idx == workers - 1) totalMs - segStart else chunkMs
                val segOut = segmentFiles[idx]
                val segIr = ir.copy(audioTracks = emptyList(), durationMs = segDur)
                pool.submit(
                    Callable {
                        executeSinglePassRender(
                            context = context,
                            ir = segIr,
                            plan = plan,
                            baseDir = baseDir,
                            container = PiMuxerFactory.OutputContainer.MP4,
                            outFile = segOut,
                            verifyTimesMs = emptyList(),
                            job = job,
                            tempFiles = tempFiles,
                            segmentOffsetMs = segStart,
                            segmentDurationMs = segDur,
                        )
                    },
                )
            }
            for (f in futures) f.get()
        } finally {
            pool.shutdownNow()
        }

        job.updateProgress(85, "lossless_splice")
        val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        for (segFile in segmentFiles) {
            seqBuilder.addItem(
                EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(segFile)))
                    .setRemoveAudio(true)
                    .build(),
            )
        }
        val sequences = ArrayList<EditedMediaItemSequence>()
        sequences.add(seqBuilder.build())
        appendAudioTrackSequences(context, ir, baseDir, sequences)

        val spliceComp = Composition.Builder(sequences).build()
        val splicePlan = plan.copy(
            tier = StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH,
            passthrough = StudioSmartPlanner.PassthroughDecision(
                canTransmuxVideo = true,
                canTransmuxAudio = ir.audioTracks.isEmpty(),
                canSmartTrim = false,
                reason = "parallel_segment_splice",
            ),
        )
        runTransformerSync(
            context = context,
            composition = spliceComp,
            ir = ir,
            plan = splicePlan,
            container = container,
            outFile = outFile,
            job = job,
            progressMin = 86,
            progressMax = 99,
        )
    }

    private fun buildMedia3Composition(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        tempFiles: MutableList<File>,
        frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = null,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
    ): Composition {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val isPassthrough = plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH && frameTap == null

        if (!container.isAudioOnly) {
            if (ir.videoClips.isNotEmpty()) {
                val primaryTrackTypes = if (ir.videoClips.any { it.hasAudio && !it.isImage }) {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO)
                }
                val videoSeq = EditedMediaItemSequence.Builder(primaryTrackTypes)
                val sortedClips = ir.videoClips.sortedBy { it.timelineStartMs }
                var cursorMs = 0L

                for (clip in sortedClips) {
                    val gapMs = clip.timelineStartMs - cursorMs
                    if (gapMs > 16L && !isPassthrough) {
                        val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                        val gapMediaItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(blankPng))
                            .setImageDurationMs(gapMs.coerceAtLeast(1L))
                            .build()
                        videoSeq.addItem(
                            EditedMediaItem.Builder(gapMediaItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        cursorMs += gapMs
                    }

                    val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
                    val mediaItemBuilder = MediaItem.Builder().setUri(uri)
                    if (!clip.isImage && (clip.inMs > 0L || clip.outMs != null)) {
                        val clipCfg = MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                        if (clip.outMs != null && clip.outMs > clip.inMs) {
                            clipCfg.setEndPositionMs(clip.outMs)
                        }
                        mediaItemBuilder.setClippingConfiguration(clipCfg.build())
                    }

                    val clipVideoEffects = ArrayList<Effect>()
                    val clipAudioProcs = ArrayList<AudioProcessor>()

                    if (!isPassthrough) {
                        val clipDur = clip.durationMs
                            ?: clip.outMs?.let { (it - clip.inMs).coerceAtLeast(0L) }
                            ?: 0L
                        val unifiedFx = StudioGpuEffects.PiUnifiedGlEffect(
                            grade = clip.colorGrade ?: StudioTimelineIr.ColorGradeIr(),
                            opacity = clip.opacity,
                            cornerRadiusPx = clip.cornerRadiusPx,
                            fadeInMs = clip.fadeInMs,
                            fadeOutMs = clip.fadeOutMs,
                            durationMs = clipDur,
                            transition = clip.transition,
                        )
                        if (!unifiedFx.isNoOp()) clipVideoEffects.add(unifiedFx)
                    }

                    if (abs(clip.speed - 1f) > 0.01f && !clip.isImage) {
                        val sonic = SonicAudioProcessor().apply {
                            setSpeed(clip.speed.coerceIn(0.25f, 8f))
                        }
                        clipAudioProcs.add(sonic)
                    }

                    if (clip.hasAudio && !clip.isImage && !isPassthrough) {
                        val clipDur = clip.durationMs
                            ?: clip.outMs?.let { (it - clip.inMs).coerceAtLeast(0L) }
                            ?: 0L
                        val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                            volume = clip.volume,
                            fadeInMs = clip.fadeInMs,
                            fadeOutMs = clip.fadeOutMs,
                            durationMs = clipDur,
                        )
                        if (!gainProc.isNoOp()) clipAudioProcs.add(gainProc)
                    }

                    if (clip.isImage) {
                        mediaItemBuilder.setImageDurationMs((clip.durationMs ?: 3000L).coerceAtLeast(100L))
                    }
                    val editedBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
                        .setRemoveAudio(!clip.hasAudio || clip.isImage)
                    if (clip.isImage) {
                        editedBuilder.setFrameRate(ir.fps)
                    }
                    if (clipVideoEffects.isNotEmpty() || clipAudioProcs.isNotEmpty()) {
                        editedBuilder.setEffects(Effects(clipAudioProcs, clipVideoEffects))
                    }
                    videoSeq.addItem(editedBuilder.build())
                    cursorMs += clip.durationMs ?: 3000L
                }
                sequences.add(videoSeq.build())
            } else {
                val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val baseMediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(blankPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                val baseSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    .addItem(
                        EditedMediaItem.Builder(baseMediaItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build(),
                    )
                    .build()
                sequences.add(baseSeq)
            }
        }

        appendAudioTrackSequences(context, ir, baseDir, sequences)

        val compBuilder = Composition.Builder(sequences)

        if (!container.isAudioOnly && !isPassthrough) {
            val globalVideoEffects = ArrayList<Effect>()
            globalVideoEffects.add(
                Presentation.createForWidthAndHeight(
                    ir.width,
                    ir.height,
                    Presentation.LAYOUT_SCALE_TO_FIT,
                ),
            )
            ir.globalColorGrade?.takeIf { !it.isIdentity() }?.let { grade ->
                globalVideoEffects.add(StudioGpuEffects.PiUnifiedGlEffect(grade = grade))
            }

            globalVideoEffects.addAll(buildLottieEffects(context, baseDir, ir.lottieLayers))

            if (ir.subtitleTracks.isNotEmpty()) {
                globalVideoEffects.add(StudioGpuEffects.RenderNodeSubtitleEffect(ir.subtitleTracks))
            }

            if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
                globalVideoEffects.add(
                    StudioGpuEffects.WebViewOesCompositeEffect(
                        html = ir.assembledHtml,
                        baseDir = baseDir,
                        authoredWidth = ir.authoredWidth,
                        authoredHeight = ir.authoredHeight,
                        durationMs = segmentDurationMs,
                        timeOffsetMs = segmentOffsetMs,
                        staticSinglePaint = ir.htmlIsStaticPromotable,
                        staticFadeInMs = ir.staticHtmlFadeInMs,
                        staticFadeOutMs = ir.staticHtmlFadeOutMs,
                        transparentBackground = ir.videoClips.isNotEmpty(),
                    ),
                )
            }

            if (frameTap != null) {
                globalVideoEffects.add(frameTap)
            }

            compBuilder.setEffects(Effects(emptyList(), globalVideoEffects))
        }

        return compBuilder.build()
    }

    private fun appendAudioTrackSequences(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        sequences: MutableList<EditedMediaItemSequence>,
    ) {
        if (ir.audioTracks.isEmpty()) return
        val duckWindows = ir.subtitleTracks.flatMap { track ->
            track.cues.map { LongRange(it.startMs, it.endMs) }
        }
        for (track in ir.audioTracks) {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src)
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            if (track.timelineStartMs > 0L) {
                seqBuilder.addGap(track.timelineStartMs * 1000L)
            }
            val mediaBuilder = MediaItem.Builder().setUri(uri)
            if (track.inMs > 0L || track.outMs != null) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(track.inMs.coerceAtLeast(0L))
                if (track.outMs != null && track.outMs > track.inMs) {
                    clipCfg.setEndPositionMs(track.outMs)
                }
                mediaBuilder.setClippingConfiguration(clipCfg.build())
            }
            val trackDur = track.durationMs
                ?: track.outMs?.let { (it - track.inMs).coerceAtLeast(0L) }
                ?: ir.durationMs
            val duckGain = Math.pow(10.0, track.duckDb.coerceIn(-36.0, 0.0) / 20.0).toFloat()
            val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                volume = track.volume,
                fadeInMs = track.fadeInMs,
                fadeOutMs = track.fadeOutMs,
                durationMs = trackDur,
                duckWindowsMs = if (track.autoDuck) duckWindows else emptyList(),
                duckGainLinear = duckGain,
            )
            val editedAudio = EditedMediaItem.Builder(mediaBuilder.build())
                .setRemoveVideo(true)
                .apply {
                    if (!gainProc.isNoOp()) {
                        setEffects(Effects(listOf(gainProc), emptyList()))
                    }
                }
                .build()
            seqBuilder.addItem(editedAudio)
            if (track.loop) seqBuilder.setIsLooping(true)
            sequences.add(seqBuilder.build())
        }
    }

    private fun buildLottieEffects(
        context: Context,
        baseDir: File?,
        layers: List<StudioTimelineIr.LottieLayerIr>,
    ): List<Effect> {
        if (layers.isEmpty()) return emptyList()
        val result = ArrayList<Effect>()
        val alwaysOverlays = ArrayList<TextureOverlay>()

        for (layer in layers) {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, layer.src)
            val jsonText = if (uri.scheme == "file" && uri.path != null) {
                File(uri.path!!).readText(Charsets.UTF_8)
            } else {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: continue
            }
            val comp: LottieComposition = LottieCompositionFactory.fromJsonStringSync(jsonText, null).value ?: continue
            val cx = (layer.rect.x + layer.rect.w * 0.5f) * 2f - 1f
            val cy = 1f - (layer.rect.y + layer.rect.h * 0.5f) * 2f
            val settings = StaticOverlaySettings.Builder()
                .setOverlayFrameAnchor(0f, 0f)
                .setBackgroundFrameAnchor(cx.coerceIn(-1f, 1f), cy.coerceIn(-1f, 1f))
                .setScale(layer.rect.w.coerceIn(0.05f, 4f), layer.rect.h.coerceIn(0.05f, 4f))
                .setAlphaScale(layer.opacity.coerceIn(0f, 1f))
                .build()
            val overlay = LottieOverlay.Builder(
                object : LottieOverlay.LottieProvider {
                    override fun getLottieComposition(): LottieComposition = comp
                    override fun release() {}
                },
            )
                .setOverlaySettings(settings)
                .setSpeed(layer.speed.coerceIn(0.1f, 16f))
                .build()

            if (layer.startMs > 0L || layer.endMs != null) {
                val startUs = layer.startMs * 1000L
                val endUs = (layer.endMs ?: (Long.MAX_VALUE / 2000L)) * 1000L
                result.add(TimestampWrapper(OverlayEffect(listOf(overlay)), startUs, endUs))
            } else {
                alwaysOverlays.add(overlay)
            }
        }
        if (alwaysOverlays.isNotEmpty()) {
            result.add(OverlayEffect(alwaysOverlays))
        }
        return result
    }

    private fun runTransformerSync(
        context: Context,
        composition: Composition,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        job: MediaJobManager.JobHandle,
        progressMin: Int,
        progressMax: Int,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val doneLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        val cancelled = AtomicBoolean(false)

        job.setCancelHook {
            cancelled.set(true)
            mainHandler.post {
                runCatching { transformerRef.get()?.cancel() }
                doneLatch.countDown()
            }
        }

        val (resolvedVideoMime, resolvedAudioMime) = PiMuxerFactory.resolveEffectiveMimes(
            container = container,
            requestedVideoMime = ir.videoMime,
            requestedAudioMime = ir.audioMime,
        )
        val isPassthrough = plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH

        mainHandler.post {
            try {
                val builder = Transformer.Builder(context)
                    .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(container))
                    .setAudioMixerFactory(
                        DefaultAudioMixer.Factory(
                            /* outputSilenceWithNoSources= */ false,
                            /* clipFloatOutput= */ false,
                            /* useConstantPowerMixingMatrices= */ true,
                        ),
                    )
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                doneLatch.countDown()
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                errorRef.set(exportException)
                                doneLatch.countDown()
                            }
                        },
                    )

                if (!container.isAudioOnly && resolvedVideoMime != null && !isPassthrough) {
                    builder.setVideoMimeType(resolvedVideoMime)
                }
                if (resolvedAudioMime != null && !plan.passthrough.canTransmuxAudio) {
                    builder.setAudioMimeType(resolvedAudioMime)
                }

                if (!isPassthrough) {
                    val encBuilder = DefaultEncoderFactory.Builder(context)
                        .setEnableFallback(true)
                        .setEnableCodecDbLite(true)
                    if (!container.isAudioOnly) {
                        val targetBps = StudioSmartPlanner.resolveTargetBitrate(
                            width = ir.width,
                            height = ir.height,
                            fps = ir.fps,
                            quality = ir.quality,
                            explicitBitrate = ir.bitrate,
                            targetSizeMb = ir.targetSizeMb,
                            durationMs = ir.durationMs,
                            audioBitrate = ir.audioBitrate,
                        )
                        val vSettings = VideoEncoderSettings.Builder()
                            .setBitrate(targetBps)
                            .setiFrameIntervalSeconds(2.0f)
                            .build()
                        encBuilder.setRequestedVideoEncoderSettings(vSettings)
                    }
                    val aBps = if (ir.audioBitrate > 0) ir.audioBitrate.coerceIn(32_000, 512_000) else 192_000
                    encBuilder.setRequestedAudioEncoderSettings(
                        AudioEncoderSettings.Builder().setBitrate(aBps).build(),
                    )
                    builder.setEncoderFactory(encBuilder.build())
                    if (!container.isAudioOnly) {
                        builder.setEnsureFileStartsOnVideoFrameEnabled(true)
                    }
                } else {
                    if (plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4) {
                        builder.experimentalSetTrimOptimizationEnabled(true)
                        builder.experimentalSetMp4EditListTrimEnabled(true)
                    } else if (plan.passthrough.canTransmuxVideo && container == PiMuxerFactory.OutputContainer.MP4) {
                        builder.experimentalSetMp4EditListTrimEnabled(true)
                    }
                }

                val transformer = builder.build()
                transformerRef.set(transformer)
                if (outFile.exists()) outFile.delete()
                transformer.start(composition, outFile.absolutePath)

                val holder = ProgressHolder()
                val poller = object : Runnable {
                    override fun run() {
                        if (doneLatch.count == 0L || cancelled.get()) return
                        val state = runCatching { transformer.getProgress(holder) }.getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            val mapped = progressMin + ((progressMax - progressMin) * holder.progress / 100)
                            job.updateProgress(mapped.coerceIn(progressMin, progressMax), plan.tier.id)
                        }
                        mainHandler.postDelayed(this, 250L)
                    }
                }
                mainHandler.postDelayed(poller, 250L)
            } catch (t: Throwable) {
                errorRef.set(t)
                doneLatch.countDown()
            }
        }

        if (!doneLatch.await(15, TimeUnit.MINUTES)) {
            mainHandler.post { runCatching { transformerRef.get()?.cancel() } }
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "视频渲染超时。", stage = "render"))
        }
        if (cancelled.get()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
        }
        errorRef.get()?.let { err ->
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "渲染失败：${err.message}", stage = "render"),
            )
        }
    }

    fun buildLivePreviewComposition(
        context: Context,
        spec: JSONObject,
        tempFiles: MutableList<File>,
    ): CompositionDraftStore.PreviewCompositionHandle {
        val compiled = compileAndPlan(context, spec, previewMode = true)
        val ir = compiled.ir
        val plan = compiled.plan
        val composition = buildMedia3Composition(
            context = context,
            ir = ir,
            plan = plan,
            baseDir = compiled.baseDir,
            container = PiMuxerFactory.OutputContainer.MP4,
            tempFiles = tempFiles,
            frameTap = null,
        )
        return CompositionDraftStore.PreviewCompositionHandle(
            composition = composition,
            spec = spec,
            estimatedDurationMs = ir.durationMs,
            width = ir.width,
            height = ir.height,
            overlayBitmaps = emptyList(),
            tempFiles = tempFiles.toList(),
        )
    }

    private fun ensureSolidCanvasPng(context: Context, colorArgb: Int): File {
        val hex = String.format(Locale.US, "%08x", colorArgb)
        val cacheDir = File(context.cacheDir, "studio_canvas").apply { mkdirs() }
        val file = File(cacheDir, "canvas_$hex.png")
        if (file.isFile && file.length() > 32L) return file
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(colorArgb)
        try {
            FileOutputStream(file).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
        } finally {
            bmp.recycle()
        }
        return file
    }

    private fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> {
        val raw = spec.opt("verifyFrames") ?: return emptyList()
        return when (raw) {
            is Number -> {
                val count = raw.toInt().coerceIn(0, 6)
                if (count == 0 || durationMs <= 0L) emptyList()
                else if (count == 1) listOf(durationMs / 2L)
                else (0 until count).map { i ->
                    ((durationMs.toDouble() * (i + 0.5)) / count.toDouble()).toLong().coerceIn(0L, durationMs)
                }
            }
            is JSONArray -> {
                val out = ArrayList<Long>()
                for (i in 0 until min(raw.length(), 6)) {
                    val v = raw.optDouble(i, -1.0)
                    if (v >= 0.0) out.add(v.toLong().coerceIn(0L, durationMs))
                }
                out
            }
            is Boolean -> {
                if (!raw || durationMs <= 0L) emptyList()
                else listOf((durationMs * 0.15).toLong(), (durationMs * 0.50).toLong(), (durationMs * 0.85).toLong())
            }
            else -> emptyList()
        }
    }

    private fun buildResultJson(
        context: Context,
        outFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        elapsedMs: Long,
        cacheHit: Boolean,
        verifyFrames: List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>,
        parallelUsed: Int,
    ): JSONObject {
        val verifyArr = JSONArray()
        for (vf in verifyFrames) {
            verifyArr.put(
                JSONObject()
                    .put("requestedMs", vf.requestedMs)
                    .put("actualMs", vf.actualMs)
                    .put("path", MediaPathResolver.toGuestPath(context, vf.file))
                    .put("width", vf.width)
                    .put("height", vf.height),
            )
        }
        val guestOut = MediaPathResolver.toGuestPath(context, outFile)
        val fileLen = outFile.length()
        return JSONObject()
            .put("path", guestOut)
            .put("outputPath", guestOut)
            .put("hostPath", outFile.absolutePath)
            .put("bytes", fileLen)
            .put("sizeBytes", fileLen)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("fps", ir.fps)
            .put("durationMs", ir.durationMs)
            .put("container", ir.container)
            .put("tier", plan.tier.id)
            .put("passthroughReason", plan.passthrough.reason)
            .put("parallelWorkersUsed", parallelUsed)
            .put("cacheHit", cacheHit)
            .put("elapsedMs", elapsedMs)
            .put("verifyFrames", verifyArr)
    }

    fun trimMemory(context: Context, aggressive: Boolean) {
        StudioSegmentCache.clear(context, aggressive = aggressive)
        if (aggressive) {
            runCatching {
                File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
            }
        }
    }

    fun clearCache(context: Context): JSONObject {
        val freed = StudioSegmentCache.clear(context, aggressive = true)
        runCatching {
            File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
        }
        return JSONObject()
            .put("cleared", true)
            .put("freedBytes", freed)
    }
}
