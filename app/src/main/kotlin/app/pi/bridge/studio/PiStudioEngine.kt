package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodecInfo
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
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.Size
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
import app.pi.PiActivityTracker
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.WebViewPdfExporter
import app.pi.bridge.media.CompositionDraftStore
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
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
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pi Media Architecture v4 — Unified Hardware Studio Engine.
 */
@OptIn(UnstableApi::class)
object PiStudioEngine {

    const val STUDIO_CACHE_DIR = StudioSegmentCache.CACHE_DIR_NAME

    // Bounded background-priority render pool prevents UI/streaming stutter and OOM storms.
    private val renderExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "PiStudioRender").apply { isDaemon = true }
    }

    // Serialize offscreen Chromium WebView captures (still / pdf) so parallel calls never exhaust RAM.
    private val webViewSemaphore = Semaphore(1, true)

    private data class CompiledStudioJob(
        val ir: StudioTimelineIr.TimelineIr,
        val plan: StudioSmartPlanner.ExecutionPlan,
        val baseDir: File?,
    )

    private fun resolveHtmlEntryInDirectory(dir: File): File? {
        val indexFile = File(dir, "index.html")
        if (indexFile.isFile) return indexFile
        val htmlFiles = dir.listFiles()?.filter {
            it.isFile && (it.name.endsWith(".html", ignoreCase = true) || it.name.endsWith(".htm", ignoreCase = true))
        }.orEmpty()
        return if (htmlFiles.size == 1) htmlFiles.first() else null
    }

    private fun readSubtitleText(context: Context, baseDir: File?, source: String): String? = runCatching {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, source)
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        } else {
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }
    }.getOrNull()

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
                            resolveHtmlEntryInDirectory(maybeDir) ?: File(maybeDir, "index.html")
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
                        val entryFile = resolveHtmlEntryInDirectory(dir)
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                            )
                        baseDir = dir
                        htmlContent = entryFile.readText(Charsets.UTF_8)
                    }
                }
                val resolvedBaseDir = baseDir
                StudioTimelineIr.compileHyperFramesHtml(
                    html = htmlContent,
                    baseDir = resolvedBaseDir,
                    overrides = spec,
                    subtitleTextLoader = { src -> readSubtitleText(context, resolvedBaseDir, src) },
                )
            }
            else -> StudioTimelineIr.parseTimelineJson(
                spec = spec,
                baseDir = null,
                subtitleTextLoader = { src -> readSubtitleText(context, null, src) },
            )
        }

        var resolvedIr = ir
        var firstClipDisplaySize: Pair<Int, Int>? = null
        if (resolvedIr.sourceKind == "timeline" && resolvedIr.videoClips.isNotEmpty()) {
            firstClipDisplaySize = probeFirstClipDisplaySize(context, baseDir, resolvedIr.videoClips.first())
            if (!resolvedIr.hasExplicitSize && firstClipDisplaySize != null) {
                val (dw, dh) = firstClipDisplaySize
                val evenW = StudioTimelineIr.alignEven(dw)
                val evenH = StudioTimelineIr.alignEven(dh)
                resolvedIr = resolvedIr.copy(
                    width = evenW,
                    height = evenH,
                    authoredWidth = evenW,
                    authoredHeight = evenH,
                )
            }
        }

        val scaledIr = if (previewMode) {
            val scale = min(1.0, 720.0 / max(resolvedIr.width, resolvedIr.height).coerceAtLeast(1).toDouble())
            resolvedIr.copy(
                width = StudioTimelineIr.alignEven((resolvedIr.width * scale).roundToInt().coerceAtLeast(360)),
                height = StudioTimelineIr.alignEven((resolvedIr.height * scale).roundToInt().coerceAtLeast(360)),
                fps = min(resolvedIr.fps, 24),
                quality = "fast",
            )
        } else {
            resolvedIr
        }

        val explicitResize = if (previewMode) {
            true
        } else if (!scaledIr.hasExplicitSize) {
            false
        } else if (firstClipDisplaySize != null) {
            val (dw, dh) = firstClipDisplaySize
            abs(scaledIr.width - dw) > 2 || abs(scaledIr.height - dh) > 2
        } else {
            true
        }

        val initialPlan = StudioSmartPlanner.plan(
            context = context,
            ir = scaledIr,
            baseDir = baseDir,
            explicitResize = explicitResize,
        )

        // Reconcile actual probed clip durations when clip.durationMs was omitted so reported durationMs
        // and audio clamping match actual media lengths — while preserving explicit timelineStartMs!
        val reconciledIr = if (scaledIr.sourceKind == "timeline" && scaledIr.videoClips.isNotEmpty()) {
            val hasExplicitTopDur = (spec.optJSONObject("output")?.optLong("durationMs", 0L) ?: 0L) > 0L ||
                spec.optLong("durationMs", 0L) > 0L
            var cursor = 0L
            val updatedClips = ArrayList<StudioTimelineIr.VideoClipIr>(scaledIr.videoClips.size)
            for (idx in scaledIr.videoClips.indices) {
                val clip = scaledIr.videoClips[idx]
                val probeDur = initialPlan.clipProbes.getOrNull(idx)?.durationMs ?: 0L
                val effectiveDur = clip.durationMs
                    ?: if (probeDur > 0L) ((probeDur - clip.inMs).coerceAtLeast(100L) / clip.speed).roundToLong() else 3000L
                val startMs = if (idx == 0 || clip.hasExplicitTimelineStart) {
                    clip.timelineStartMs
                } else {
                    val isOverlap = StudioTimelineIr.isTwoLaneTransition(clip.transition?.type)
                    val prevDur = updatedClips[idx - 1].durationMs ?: 3000L
                    val overlap = if (isOverlap && clip.transition != null) {
                        minOf(clip.transition.durationMs, prevDur / 2L, effectiveDur / 2L).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    max(0L, cursor - overlap)
                }
                cursor = max(cursor, startMs + effectiveDur)
                updatedClips.add(clip.copy(timelineStartMs = startMs, durationMs = effectiveDur))
            }
            val finalDur = if (hasExplicitTopDur) scaledIr.durationMs else cursor.coerceAtLeast(100L)
            scaledIr.copy(videoClips = updatedClips, durationMs = finalDur)
        } else {
            scaledIr
        }

        val reconciledPass = StudioSmartPlanner.evaluatePassthrough(reconciledIr, initialPlan.clipProbes, explicitResize)
        val reconciledTier = StudioSmartPlanner.selectTier(reconciledIr, reconciledPass)
        val finalPlan = initialPlan.copy(
            tier = reconciledTier,
            passthrough = reconciledPass,
            segmentFingerprint = StudioSmartPlanner.computeInputFingerprint(context, reconciledIr, baseDir),
        )

        return CompiledStudioJob(reconciledIr, finalPlan, baseDir)
    }

    private fun probeFirstClipDisplaySize(
        context: Context,
        baseDir: File?,
        clip: StudioTimelineIr.VideoClipIr,
    ): Pair<Int, Int>? = runCatching {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
        if (clip.isImage) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (uri.scheme == "file" && uri.path != null) {
                BitmapFactory.decodeFile(uri.path, opts)
            } else {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        } else {
            val probe = StudioSmartPlanner.probeUri(context, uri)
            if (probe.valid && probe.hasVideo && probe.width > 0 && probe.height > 0) {
                if (probe.rotation == 90 || probe.rotation == 270) {
                    probe.height to probe.width
                } else {
                    probe.width to probe.height
                }
            } else {
                null
            }
        }
    }.getOrNull()

    fun check(context: Context, spec: JSONObject): JSONObject {
        val compiled = try {
            compileAndPlan(context, spec, previewMode = false)
        } catch (err: DeviceActionException) {
            if (err.denial.code == DeviceDenial.NOT_FOUND) {
                val iss = StudioTimelineIr.LintIssue(
                    severity = "error",
                    rule = "missing-source",
                    message = err.denial.reason,
                    fix = "请检查 htmlPath / projectDir 或素材路径是否存在。",
                )
                return JSONObject()
                    .put("valid", false)
                    .put("issues", JSONArray().put(iss.toJson()))
            }
            throw err
        }
        val ir = compiled.ir
        val plan = compiled.plan
        val allIssues = ArrayList(ir.issues)

        fun verifySourceExists(label: String, src: String) {
            val res = runCatching { StudioSmartPlanner.resolveMediaUri(context, compiled.baseDir, src) }
            val uri = res.getOrNull()
            if (uri == null) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "error",
                        rule = "missing-source",
                        message = "${label}不存在或无法访问：$src",
                    ),
                )
            } else if (uri.scheme == "file" && uri.path != null && !File(uri.path!!).isFile) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "error",
                        rule = "missing-source",
                        message = "${label}文件不存在：$src",
                    ),
                )
            }
        }

        for ((i, c) in ir.videoClips.withIndex()) verifySourceExists("clips[$i]", c.src)
        for ((i, a) in ir.audioTracks.withIndex()) verifySourceExists("audioTracks[$i]", a.src)
        for ((i, l) in ir.lottieLayers.withIndex()) verifySourceExists("lottieOverlays[$i]", l.src)

        val issuesArr = JSONArray()
        for (iss in allIssues) issuesArr.put(iss.toJson())
        val valid = allIssues.none { it.severity == "error" }
        return JSONObject()
            .put("valid", valid)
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
        val explicitOut = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.trim()
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = explicitOut.ifBlank { ".pi-studio-tmp/studio_still_${System.currentTimeMillis()}.$ext" },
            defaultName = "studio_still_${System.currentTimeMillis()}.$ext",
        )
        outFile.parentFile?.mkdirs()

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

        val hasTimelineEffects = ir.videoClips.size > 1 ||
            ir.subtitleTracks.isNotEmpty() ||
            ir.lottieLayers.isNotEmpty() ||
            (ir.globalColorGrade != null && !ir.globalColorGrade.isIdentity()) ||
            ir.videoClips.any { c ->
                (c.colorGrade != null && !c.colorGrade.isIdentity()) ||
                    c.transition != null ||
                    c.fadeInMs > 0L ||
                    c.fadeOutMs > 0L ||
                    c.cornerRadiusPx > 0.5f ||
                    abs(c.opacity - 1f) > 0.005f
            }
        val isHybridHtmlVideo = ir.assembledHtml != null && ir.hasHtmlGraphics && ir.videoClips.isNotEmpty()

        if (isHybridHtmlVideo || (ir.videoClips.isNotEmpty() && hasTimelineEffects)) {
            capturePipelineStillToFile(
                context = context.applicationContext,
                compiled = compiled,
                timeMs = timeMs,
                outFile = outFile,
                compressFmt = compressFmt,
                quality = quality,
            )
        } else {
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
            try {
                FileOutputStream(outFile).use { fos ->
                    bmp.compress(compressFmt, quality, fos)
                }
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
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

    /**
     * Renders a fast, full-resolution micro-pass through the real Media3 GPU composition pipeline
     * so `still` reflects colorGrade, subtitles, Lottie, transitions, and HTML+<video> 100% identically
     * to `render` without duplicating any shader or overlay code.
     */
    private fun capturePipelineStillToFile(
        context: Context,
        compiled: CompiledStudioJob,
        timeMs: Long,
        outFile: File,
        compressFmt: Bitmap.CompressFormat,
        quality: Int,
    ) {
        val tempFiles = ArrayList<File>()
        val tmpMp4 = File(context.cacheDir, "studio_still_pass_${System.nanoTime()}.mp4").also { tempFiles.add(it) }
        val ir = compiled.ir.copy(
            audioTracks = emptyList(),
            quality = "fast",
            fps = min(compiled.ir.fps, 24),
        )
        val forcedPlan = compiled.plan.copy(
            tier = if (compiled.plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH) {
                StudioTimelineIr.RenderTier.TIER_1_GPU_MATRIX
            } else {
                compiled.plan.tier
            },
            passthrough = StudioSmartPlanner.PassthroughDecision(false, false, false, "still_pipeline_pass"),
        )
        val safeTargetMs = timeMs.coerceIn(0L, max(0L, ir.durationMs - 40L))
        val tapDir = outFile.parentFile ?: context.cacheDir
        val frameTap = StudioGpuEffects.InPipelineFrameTapEffect(
            targetTimesMs = listOf(safeTargetMs),
            outputDir = tapDir,
            maxWidth = max(ir.width, ir.height),
            preserveResolution = true,
            compressFormat = compressFmt,
            compressQuality = quality,
            explicitOutputFile = outFile,
        )
        val dummyJob = MediaJobManager.create("studio_still")
        try {
            val comp = buildMedia3Composition(
                context = context,
                ir = ir,
                plan = forcedPlan,
                baseDir = compiled.baseDir,
                container = PiMuxerFactory.OutputContainer.MP4,
                tempFiles = tempFiles,
                frameTap = frameTap,
                forceNoPassthrough = true,
            )
            runTransformerSync(
                context = context,
                composition = comp,
                ir = ir,
                plan = forcedPlan,
                container = PiMuxerFactory.OutputContainer.MP4,
                outFile = tmpMp4,
                job = dummyJob,
                progressMin = 0,
                progressMax = 100,
            )
            frameTap.awaitPendingEncodes(5_000L)
            if (!outFile.isFile || outFile.length() == 0L) {
                // Fallback: extract exact requested timestamp from rendered tmpMp4
                val bmp = extractFrameFromRenderedFile(tmpMp4, safeTargetMs)
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧管线未生成有效帧。", stage = "still"))
                try {
                    FileOutputStream(outFile).use { fos -> bmp.compress(compressFmt, quality, fos) }
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
            dummyJob.complete(JSONObject().put("ok", true))
        } catch (t: Throwable) {
            dummyJob.fail(t.message ?: "still_failed")
            throw t
        } finally {
            for (f in tempFiles) runCatching { if (f.exists()) f.delete() }
        }
    }

    private fun extractFrameFromRenderedFile(videoFile: File, timeMs: Long): Bitmap? {
        if (!videoFile.isFile || videoFile.length() == 0L) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            retriever.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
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
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        if (!webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染队列繁忙，请稍后重试。", stage = "still"))
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val latch = CountDownLatch(1)
        val bmpRef = AtomicReference<Bitmap?>(null)
        val errRef = AtomicReference<Throwable?>(null)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val captureTriggered = AtomicBoolean(false)
        val prepared = StudioGpuEffects.injectDeterministicClockShim(html, authoredW, authoredH, outW, outH, transparentBg = false)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun readBitmapFromReaderOrView(wv: WebView, reader: ImageReader?): Bitmap {
            if (reader != null) {
                val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (img != null) {
                    try {
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * outW
                        val padded = Bitmap.createBitmap(
                            outW + rowPadding / pixelStride.coerceAtLeast(1),
                            outH,
                            Bitmap.Config.ARGB_8888,
                        )
                        padded.copyPixelsFromBuffer(buf)
                        return if (padded.width == outW && padded.height == outH) {
                            padded
                        } else {
                            val cropped = Bitmap.createBitmap(padded, 0, 0, outW, outH)
                            padded.recycle()
                            cropped
                        }
                    } finally {
                        runCatching { img.close() }
                    }
                }
            }
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            wv.draw(canvas)
            return bmp
        }

        try {
            mainHandler.post {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var hostContext: Context = context
                    var reader: ImageReader? = null
                    var vd: VirtualDisplay? = null

                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 2)
                        val createdVd = dm.createVirtualDisplay(
                            "PiStudioStill_${System.nanoTime()}",
                            outW,
                            outH,
                            160,
                            r.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (createdVd != null) {
                            reader = r
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            hostContext = activity.createDisplayContext(createdVd.display)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(Color.BLACK)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(
                            if (usePresentation) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_SOFTWARE,
                            null,
                        )
                    }
                    wvRef.set(wv)

                    fun triggerCapture() {
                        if (!captureTriggered.compareAndSet(false, true)) return
                        wv.evaluateJavascript("window.__piStudioSeek && window.__piStudioSeek($timeMs);") {
                            wv.invalidate()
                            wv.postDelayed({
                                try {
                                    bmpRef.set(readBitmapFromReaderOrView(wv, readerRef.get()))
                                } catch (t: Throwable) {
                                    errRef.set(t)
                                } finally {
                                    latch.countDown()
                                }
                            }, 120L)
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            // Safety fallback if an external subresource stalls onPageFinished
                            view?.postDelayed({ triggerCapture() }, 900L)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            triggerCapture()
                        }
                    }

                    if (usePresentation && vd != null && activity != null) {
                        val pres = object : android.app.Presentation(activity, vd.display) {
                            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                super.onCreate(savedInstanceState)
                                setContentView(wv, android.view.ViewGroup.LayoutParams(outW, outH))
                            }
                        }
                        presRef.set(pres)
                        try {
                            pres.show()
                        } catch (_: Throwable) {
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, outW, outH)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, outW, outH)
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
        } finally {
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presRef.getAndSet(null)?.dismiss() }
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                runCatching { vdRef.getAndSet(null)?.release() }
                runCatching { readerRef.getAndSet(null)?.close() }
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            webViewSemaphore.release()
        }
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
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        val rawHtml = spec.optString("html", "").trim()
        val rawPath = spec.optString("htmlPath", "").ifBlank {
            spec.optString("projectPath", "").ifBlank { spec.optString("entry", "") }
        }.trim()
        val rawProjectDir = spec.optString("projectDir", "").trim()
        var baseDir: File? = null
        val htmlContent = when {
            rawHtml.isNotEmpty() -> {
                if (rawProjectDir.isNotEmpty()) baseDir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                rawHtml
            }
            rawPath.isNotEmpty() -> {
                val maybeDir = MediaPathResolver.resolveExistingDirectory(context, rawPath)
                val f = if (maybeDir != null && maybeDir.isDirectory) {
                    resolveHtmlEntryInDirectory(maybeDir) ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "目录中未找到 index.html：$rawPath", stage = "validation"),
                    )
                } else {
                    MediaPathResolver.resolveExistingFile(context, rawPath)
                }
                baseDir = f.parentFile
                f.readText(Charsets.UTF_8)
            }
            rawProjectDir.isNotEmpty() -> {
                val dir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$rawProjectDir", stage = "validation"),
                    )
                val f = resolveHtmlEntryInDirectory(dir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                    )
                baseDir = dir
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

        if (!webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 渲染队列繁忙，请稍后重试。", stage = "pdf"))
        }

        val options = WebViewPdfExporter.parseOptions(spec, htmlContent)
        val viewportW = spec.optInt("viewportWidth", 1080).coerceIn(320, 2400)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val readyLatch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val readyTriggered = AtomicBoolean(false)
        val docHeightRef = AtomicReference(1400)
        val errRef = AtomicReference<Throwable?>(null)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        try {
            mainHandler.post {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var hostContext: Context = appContext
                    var vd: VirtualDisplay? = null

                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(viewportW, 1600, PixelFormat.RGBA_8888, 2)
                        val createdVd = dm.createVirtualDisplay(
                            "PiStudioPdf_${System.nanoTime()}",
                            viewportW,
                            1600,
                            160,
                            r.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            hostContext = activity.createDisplayContext(createdVd.display)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(options.backgroundColor)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    wvRef.set(wv)

                    fun triggerMeasure() {
                        if (!readyTriggered.compareAndSet(false, true)) return
                        wv.evaluateJavascript("Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0, 600)") { raw ->
                            val h = raw?.trim()?.toDoubleOrNull()?.roundToInt()?.coerceIn(400, 32000) ?: 1600
                            docHeightRef.set(h)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, h)
                            wv.postDelayed({ readyLatch.countDown() }, 80L)
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(appContext, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            view?.postDelayed({ triggerMeasure() }, 900L)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            triggerMeasure()
                        }
                    }

                    if (usePresentation && vd != null && activity != null) {
                        val pres = object : android.app.Presentation(activity, vd.display) {
                            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                super.onCreate(savedInstanceState)
                                setContentView(wv, android.view.ViewGroup.LayoutParams(viewportW, 1600))
                            }
                        }
                        presRef.set(pres)
                        try {
                            pres.show()
                        } catch (_: Throwable) {
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, 1600)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, viewportW, 1600)
                    }

                    wv.loadDataWithBaseURL(baseUrl, htmlContent, "text/html", "UTF-8", null)
                } catch (t: Throwable) {
                    errRef.set(t)
                    readyLatch.countDown()
                }
            }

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
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presRef.getAndSet(null)?.dismiss() }
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                runCatching { vdRef.getAndSet(null)?.release() }
                runCatching { readerRef.getAndSet(null)?.close() }
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            webViewSemaphore.release()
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
            val normalizedDraftPath = rawOutPath.takeIf { it.isNotBlank() }?.let { raw ->
                val low = raw.lowercase(Locale.US)
                if (low.endsWith(CompositionDraftStore.DRAFT_SUFFIX) || low.endsWith(".pi-studio.json")) {
                    raw
                } else {
                    val dot = raw.lastIndexOf('.')
                    val slash = raw.lastIndexOf('/')
                    val base = if (dot > slash) raw.substring(0, dot) else raw
                    "$base${CompositionDraftStore.DRAFT_SUFFIX}"
                }
            }
            val draftFile = MediaPathResolver.resolveOutputFile(
                context = appContext,
                raw = normalizedDraftPath,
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
        if (container == PiMuxerFactory.OutputContainer.WAV) {
            val audioSeqs = ArrayList<EditedMediaItemSequence>()
            if (ir.videoClips.isNotEmpty()) {
                val clipSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                for (clip in ir.videoClips.sortedBy { it.timelineStartMs }) {
                    if (!clip.hasAudio || clip.isImage) continue
                    val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
                    val mBuilder = MediaItem.Builder().setUri(uri)
                    val effOutMs = clip.outMs ?: clip.durationMs?.let { clip.inMs + (it * clip.speed).roundToLong() }
                    if (clip.inMs > 0L || effOutMs != null) {
                        val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                        if (effOutMs != null && effOutMs > clip.inMs) cfg.setEndPositionMs(effOutMs)
                        mBuilder.setClippingConfiguration(cfg.build())
                    }
                    val procs = ArrayList<AudioProcessor>()
                    if (abs(clip.speed - 1f) > 0.01f) {
                        procs.add(SonicAudioProcessor().apply { setSpeed(clip.speed.coerceIn(0.25f, 8f)) })
                    }
                    val clipDur = clip.durationMs ?: effOutMs?.let { (it - clip.inMs).coerceAtLeast(0L) } ?: 0L
                    val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                        volume = clip.volume,
                        fadeInMs = clip.fadeInMs,
                        fadeOutMs = clip.fadeOutMs,
                        durationMs = clipDur,
                    )
                    if (!gainProc.isNoOp()) procs.add(gainProc)
                    clipSeq.addItem(
                        EditedMediaItem.Builder(mBuilder.build())
                            .setRemoveVideo(true)
                            .apply { if (procs.isNotEmpty()) setEffects(Effects(procs, emptyList())) }
                            .build(),
                    )
                }
                val built = runCatching { clipSeq.build() }.getOrNull()
                if (built != null && built.editedMediaItems.isNotEmpty()) audioSeqs.add(built)
            }
            appendAudioTrackSequences(context, ir, baseDir, audioSeqs)
            if (audioSeqs.isEmpty()) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "WAV 导出需要至少一条包含音频的片段或 audioTracks。", stage = "render"),
                )
            }
            MediaAnalyzerEngine.exportCompositionToWav(
                context = context,
                sequences = audioSeqs,
                compositionAudioProcessors = emptyList(),
                outputFile = outFile,
                job = job,
            )
            return emptyList()
        }

        val tapDir: File? = if (verifyTimesMs.isNotEmpty() && !container.isAudioOnly) {
            File(outFile.parentFile ?: context.cacheDir, ".pi_verify_${job.id}").apply { mkdirs() }
        } else {
            null
        }
        val frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = if (tapDir != null && plan.tier != StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH) {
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
            progressMax = if (ir.targetSizeMb != null) 78 else 96,
        )

        // If targetSizeMb was specified and hardware encoder overshot >10%, perform ONE tight-bitrate retry pass.
        if (ir.targetSizeMb != null && !container.isAudioOnly && outFile.isFile) {
            val targetBytes = (ir.targetSizeMb * 1_000_000.0).toLong().coerceAtLeast(32_000L)
            val actualBytes = outFile.length()
            if (actualBytes > (targetBytes * 1.10).toLong()) {
                val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                    explicitAudioBitrate = ir.audioBitrate,
                    targetSizeMb = ir.targetSizeMb,
                    durationMs = ir.durationMs,
                )
                val firstVideoBps = StudioSmartPlanner.resolveTargetBitrate(
                    width = ir.width,
                    height = ir.height,
                    fps = ir.fps,
                    quality = ir.quality,
                    explicitBitrate = ir.bitrate,
                    targetSizeMb = ir.targetSizeMb,
                    durationMs = ir.durationMs,
                    audioBitrate = aBps,
                )
                val ratio = (targetBytes.toDouble() / actualBytes.toDouble()).coerceIn(0.15, 0.85)
                val retryVideoBps = (firstVideoBps * ratio * 0.82).roundToInt().coerceIn(48_000, firstVideoBps)
                job.updateProgress(80, "size_budget_retry")
                val retryComp = buildMedia3Composition(
                    context = context,
                    ir = ir,
                    plan = plan,
                    baseDir = baseDir,
                    container = container,
                    tempFiles = tempFiles,
                    frameTap = null,
                    segmentOffsetMs = segmentOffsetMs,
                    segmentDurationMs = segmentDurationMs,
                )
                runTransformerSync(
                    context = context,
                    composition = retryComp,
                    ir = ir,
                    plan = plan,
                    container = container,
                    outFile = outFile,
                    job = job,
                    progressMin = 80,
                    progressMax = 96,
                    bitrateOverrideBps = retryVideoBps,
                )
            }
        }

        frameTap?.awaitPendingEncodes(5_000L)
        val capturedByReq = LinkedHashMap<Long, StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>()
        for (cf in frameTap?.capturedFrames.orEmpty()) {
            capturedByReq.putIfAbsent(cf.requestedMs, cf)
        }
        // Backfill any missing requested verifyFrames (e.g. Tier-0 passthrough or exact-end timestamps)
        // directly from the final encoded output file so callers ALWAYS receive the exact requested count.
        if (tapDir != null && verifyTimesMs.isNotEmpty() && outFile.isFile) {
            val targets = verifyTimesMs.distinct().sorted()
            for ((idx, reqMs) in targets.withIndex()) {
                if (capturedByReq.containsKey(reqMs)) continue
                val bmp = extractFrameFromRenderedFile(outFile, reqMs) ?: continue
                try {
                    val targetW = min(bmp.width, 480).coerceAtLeast(64)
                    val targetH = ((bmp.height.toDouble() * targetW) / bmp.width.coerceAtLeast(1).toDouble())
                        .roundToInt().coerceAtLeast(64)
                    val scaled = if (bmp.width == targetW && bmp.height == targetH) {
                        bmp
                    } else {
                        Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    }
                    val f = File(tapDir, "verify_${idx}_${reqMs}ms.jpg")
                    FileOutputStream(f).use { fos -> scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos) }
                    if (scaled !== bmp) scaled.recycle()
                    capturedByReq[reqMs] = StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame(
                        requestedMs = reqMs,
                        actualMs = reqMs,
                        file = f,
                        width = targetW,
                        height = targetH,
                    )
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
        }
        return capturedByReq.values.sortedBy { it.requestedMs }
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
        val pool = Executors.newFixedThreadPool(workers) { r ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                r.run()
            }, "PiStudioSegWorker").apply { isDaemon = true }
        }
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
        forceNoPassthrough: Boolean = false,
        forLivePlayer: Boolean = false,
    ): Composition {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val isPassthrough = !forceNoPassthrough &&
            !forLivePlayer &&
            plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH &&
            frameTap == null
        val applyAudioEffects = !plan.passthrough.canTransmuxAudio || !isPassthrough
        var compositorSettings: VideoCompositorSettings? = null

        fun buildEditedVideoClip(
            clip: StudioTimelineIr.VideoClipIr,
            skipTransitionShader: Boolean,
            forceRemoveAudio: Boolean = false,
            overrideTransition: StudioTimelineIr.TransitionIr? = null,
            transitionDelayMs: Long = 0L,
            outDipType: Int = 0,
            outDipStartMs: Long = 0L,
            outDipEndMs: Long = 0L,
            premultiplyAlpha: Boolean = true,
        ): EditedMediaItem {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
            val mediaItemBuilder = MediaItem.Builder().setUri(uri)
            val effOutMs = clip.outMs ?: if (!clip.isImage && clip.durationMs != null) {
                clip.inMs + (clip.durationMs * clip.speed).roundToLong().coerceAtLeast(1L)
            } else {
                null
            }
            if (!clip.isImage && (clip.inMs > 0L || effOutMs != null)) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                if (effOutMs != null && effOutMs > clip.inMs) {
                    clipCfg.setEndPositionMs(effOutMs)
                }
                mediaItemBuilder.setClippingConfiguration(clipCfg.build())
            }

            val clipVideoEffects = ArrayList<Effect>()
            val clipAudioProcs = ArrayList<AudioProcessor>()
            val clipDur = clip.durationMs
                ?: effOutMs?.let { ((it - clip.inMs) / clip.speed).roundToLong().coerceAtLeast(0L) }
                ?: 0L

            if (!isPassthrough) {
                val effectiveTrans = if (skipTransitionShader) null else (overrideTransition ?: clip.transition)
                val unifiedFx = StudioGpuEffects.PiUnifiedGlEffect(
                    grade = clip.colorGrade ?: StudioTimelineIr.ColorGradeIr(),
                    opacity = clip.opacity,
                    cornerRadiusPx = clip.cornerRadiusPx,
                    fadeInMs = clip.fadeInMs,
                    fadeOutMs = clip.fadeOutMs,
                    durationMs = clipDur,
                    transition = effectiveTrans,
                    transitionDelayMs = transitionDelayMs,
                    outDipType = outDipType,
                    outDipStartMs = outDipStartMs,
                    outDipEndMs = outDipEndMs,
                    premultiplyAlpha = premultiplyAlpha,
                )
                if (!unifiedFx.isNoOp()) clipVideoEffects.add(unifiedFx)
            }

            val keepAudio = !forceRemoveAudio && clip.hasAudio && !clip.isImage
            if (keepAudio && abs(clip.speed - 1f) > 0.01f) {
                val sonic = SonicAudioProcessor().apply {
                    setSpeed(clip.speed.coerceIn(0.25f, 8f))
                }
                clipAudioProcs.add(sonic)
            }

            if (keepAudio && applyAudioEffects) {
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
                .setRemoveAudio(!keepAudio)
            if (clip.isImage) {
                editedBuilder.setFrameRate(ir.fps)
            }
            if (clipVideoEffects.isNotEmpty() || clipAudioProcs.isNotEmpty()) {
                editedBuilder.setEffects(Effects(clipAudioProcs, clipVideoEffects))
            }
            return editedBuilder.build()
        }

        fun appendDecoupledClipAudioSequences(
            clips: List<StudioTimelineIr.VideoClipIr>,
            inOverlapsMs: LongArray,
            outOverlapsMs: LongArray,
        ) {
            for (i in clips.indices) {
                val clip = clips[i]
                if (!clip.hasAudio || clip.isImage) continue
                val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
                val probe = plan.clipProbes.getOrNull(i)
                if (probe != null && probe.valid && !probe.hasAudio) continue
                val mBuilder = MediaItem.Builder().setUri(uri)
                val effOutMs = clip.outMs ?: clip.durationMs?.let { clip.inMs + (it * clip.speed).roundToLong().coerceAtLeast(1L) }
                if (clip.inMs > 0L || effOutMs != null) {
                    val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                    if (effOutMs != null && effOutMs > clip.inMs) cfg.setEndPositionMs(effOutMs)
                    mBuilder.setClippingConfiguration(cfg.build())
                }
                val procs = ArrayList<AudioProcessor>()
                if (abs(clip.speed - 1f) > 0.01f) {
                    procs.add(SonicAudioProcessor().apply { setSpeed(clip.speed.coerceIn(0.25f, 8f)) })
                }
                val clipDur = clip.durationMs
                    ?: effOutMs?.let { ((it - clip.inMs) / clip.speed).roundToLong().coerceAtLeast(0L) }
                    ?: probe?.durationMs ?: 0L
                val effFadeIn = max(clip.fadeInMs, inOverlapsMs[i])
                val effFadeOut = max(clip.fadeOutMs, outOverlapsMs[i])
                val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                    volume = clip.volume,
                    fadeInMs = effFadeIn,
                    fadeOutMs = effFadeOut,
                    durationMs = clipDur,
                )
                if (!gainProc.isNoOp()) procs.add(gainProc)
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                if (clip.timelineStartMs > 0L) {
                    seqBuilder.addGap(clip.timelineStartMs * 1000L)
                }
                seqBuilder.addItem(
                    EditedMediaItem.Builder(mBuilder.build())
                        .setRemoveVideo(true)
                        .apply { if (procs.isNotEmpty()) setEffects(Effects(procs, emptyList())) }
                        .build(),
                )
                sequences.add(seqBuilder.build())
            }
        }

        if (container.isAudioOnly) {
            if (ir.videoClips.isNotEmpty()) {
                val sortedClips = ir.videoClips.sortedBy { it.timelineStartMs }
                val zeros = LongArray(sortedClips.size)
                appendDecoupledClipAudioSequences(sortedClips, zeros, zeros)
            }
        } else {
            if (ir.videoClips.isNotEmpty()) {
                val sortedClips = ir.videoClips.sortedBy { it.timelineStartMs }
                val hasOverlapOrTwoLane = !forLivePlayer && !isPassthrough && sortedClips.size >= 2 && (
                    sortedClips.drop(1).any { StudioTimelineIr.isTwoLaneTransition(it.transition?.type) } ||
                        (1 until sortedClips.size).any { i ->
                            val prevEnd = sortedClips[i - 1].timelineStartMs + (sortedClips[i - 1].durationMs ?: 3000L)
                            sortedClips[i].timelineStartMs < prevEnd - 16L
                        }
                    )

                if (hasOverlapOrTwoLane) {
                    // Decoupled 2-lane GPU video compositing:
                    // BOTH lanes are strictly VIDEO-ONLY so image spacers never collide with C.TRACK_TYPE_AUDIO
                    // (eliminates Media3 Asset loader error when audio + overlap coexist!).
                    // Clip audio is cleanly routed via independent audio-only sequences with smooth overlap crossfades.
                    val lane0Seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    val lane1Seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                    val clearPng = ensureSolidCanvasPng(context, 0x00000000)

                    fun spacerItem(png: File, durMs: Long): EditedMediaItem {
                        val mi = MediaItem.Builder()
                            .setUri(Uri.fromFile(png))
                            .setImageDurationMs(durMs.coerceAtLeast(1L))
                            .build()
                        return EditedMediaItem.Builder(mi)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build()
                    }

                    // Mode: 0 = smooth alpha crossfade, 1 = hard switch at midpoint (dip), 2 = full alpha (shader mask)
                    data class Lane1Window(
                        val startUs: Long,
                        val endUs: Long,
                        val fadeInUs: Long,
                        val fadeInMode: Int,
                        val fadeOutUs: Long,
                        val fadeOutMode: Int,
                    )
                    val lane1Windows = ArrayList<Lane1Window>()
                    val inOverlapsMs = LongArray(sortedClips.size)
                    val outOverlapsMs = LongArray(sortedClips.size)
                    var lane0CursorMs = 0L
                    var lane1CursorMs = 0L

                    for (i in sortedClips.indices) {
                        val clip = sortedClips[i]
                        val durMs = (clip.durationMs ?: 3000L).coerceAtLeast(100L)
                        val clipStartMs = clip.timelineStartMs.coerceAtLeast(0L)
                        val clipEndMs = clipStartMs + durMs
                        val isTopLane = (i % 2 == 1)
                        val nextClip = sortedClips.getOrNull(i + 1)

                        val inTransType = clip.transition?.type?.trim()?.lowercase(Locale.US)
                        val inOverlapMs = if (i > 0) {
                            val prevEnd = sortedClips[i - 1].timelineStartMs + (sortedClips[i - 1].durationMs ?: 3000L)
                            (prevEnd - clipStartMs).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        val nextTransType = nextClip?.transition?.type?.trim()?.lowercase(Locale.US)
                        val outOverlapMs = if (nextClip != null) {
                            (clipEndMs - nextClip.timelineStartMs).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        inOverlapsMs[i] = inOverlapMs
                        outOverlapsMs[i] = outOverlapMs

                        // Outgoing dip-to-black / dip-to-white if next clip uses a DIP transition
                        val nextDipCode = when (nextTransType) {
                            "fade_black", "dip_to_black", "fade_to_black" -> 1
                            "fade_white", "dip_to_white", "fade_to_white", "flash" -> 2
                            else -> 0
                        }
                        val outDipStartMs = if (nextDipCode > 0 && outOverlapMs > 0L) (durMs - outOverlapMs).coerceAtLeast(0L) else 0L
                        val outDipEndMs = if (nextDipCode > 0 && outOverlapMs > 0L) (durMs - outOverlapMs / 2L).coerceAtLeast(outDipStartMs + 16L) else 0L

                        val inIsDip = inTransType in StudioTimelineIr.DIP_TRANSITIONS
                        val inIsAlphaCrossfade = inTransType in setOf("crossfade", "dissolve", "fade") || (inTransType == null && inOverlapMs > 0L)
                        val inIsShaderMask = !inIsDip && !inIsAlphaCrossfade && inTransType != null && StudioGpuEffects.transitionCodeFor(inTransType) > 0

                        val overrideTrans: StudioTimelineIr.TransitionIr?
                        val transDelayMs: Long
                        val skipShader: Boolean
                        val premul: Boolean
                        if (inIsDip && inOverlapMs > 0L && inTransType != null) {
                            // Incoming clip rises from black/white during the 2nd half of the overlap
                            overrideTrans = StudioTimelineIr.TransitionIr(inTransType, (inOverlapMs / 2L).coerceAtLeast(50L))
                            transDelayMs = inOverlapMs / 2L
                            skipShader = false
                            premul = true
                        } else if (inIsShaderMask && inTransType != null) {
                            val effTransDur = if (inOverlapMs > 0L) inOverlapMs else (clip.transition?.durationMs ?: 500L)
                            overrideTrans = StudioTimelineIr.TransitionIr(inTransType, effTransDur)
                            transDelayMs = 0L
                            skipShader = false
                            premul = !isTopLane
                        } else {
                            overrideTrans = null
                            transDelayMs = 0L
                            skipShader = inIsAlphaCrossfade
                            premul = true
                        }

                        val editedClip = buildEditedVideoClip(
                            clip = clip,
                            skipTransitionShader = skipShader,
                            forceRemoveAudio = true,
                            overrideTransition = overrideTrans,
                            transitionDelayMs = transDelayMs,
                            outDipType = nextDipCode,
                            outDipStartMs = outDipStartMs,
                            outDipEndMs = outDipEndMs,
                            premultiplyAlpha = premul,
                        )

                        if (!isTopLane) {
                            val gap = clipStartMs - lane0CursorMs
                            if (gap > 0L) {
                                lane0Seq.addItem(spacerItem(blankPng, gap))
                                lane0CursorMs += gap
                            }
                            lane0Seq.addItem(editedClip)
                            lane0CursorMs += durMs
                        } else {
                            val gap = clipStartMs - lane1CursorMs
                            if (gap > 0L) {
                                lane1Seq.addItem(spacerItem(clearPng, gap))
                                lane1CursorMs += gap
                            }
                            lane1Seq.addItem(editedClip)
                            lane1CursorMs += durMs
                            val inMode = when {
                                inIsDip -> 1
                                inIsShaderMask -> 2
                                else -> 0
                            }
                            val outMode = if (nextDipCode > 0) 1 else 0
                            lane1Windows.add(
                                Lane1Window(
                                    startUs = clipStartMs * 1000L,
                                    endUs = clipEndMs * 1000L,
                                    fadeInUs = inOverlapMs * 1000L,
                                    fadeInMode = inMode,
                                    fadeOutUs = outOverlapMs * 1000L,
                                    fadeOutMode = outMode,
                                ),
                            )
                        }
                    }

                    val totalEndMs = max(lane0CursorMs, lane1CursorMs)
                    if (lane0CursorMs < totalEndMs) {
                        lane0Seq.addItem(spacerItem(blankPng, totalEndMs - lane0CursorMs))
                    }
                    if (lane1CursorMs < totalEndMs) {
                        lane1Seq.addItem(spacerItem(clearPng, totalEndMs - lane1CursorMs))
                    }

                    sequences.add(lane0Seq.build())
                    sequences.add(lane1Seq.build())
                    appendDecoupledClipAudioSequences(sortedClips, inOverlapsMs, outOverlapsMs)

                    compositorSettings = object : VideoCompositorSettings {
                        override fun getOutputSize(inputSizes: List<Size>): Size =
                            Size(ir.width, ir.height)

                        override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                            if (inputId == 0) {
                                return StaticOverlaySettings.Builder().setAlphaScale(1f).build()
                            }
                            var alpha = 0f
                            for (win in lane1Windows) {
                                if (presentationTimeUs in win.startUs..win.endUs) {
                                    alpha = 1f
                                    if (win.fadeInUs > 0L && presentationTimeUs < win.startUs + win.fadeInUs) {
                                        when (win.fadeInMode) {
                                            1 -> {
                                                // Dip transition: Lane 0 dips to black/white in 1st half, Lane 1 rises in 2nd half
                                                val mid = win.startUs + win.fadeInUs / 2L
                                                alpha = if (presentationTimeUs < mid) 0f else 1f
                                            }
                                            2 -> {
                                                // Shader mask (wipe/slide/zoom/circle/blur/pixelize) drives per-pixel alpha
                                                alpha = 1f
                                            }
                                            else -> {
                                                val p = ((presentationTimeUs - win.startUs).toFloat() / win.fadeInUs.toFloat()).coerceIn(0f, 1f)
                                                alpha *= p * p * (3f - 2f * p)
                                            }
                                        }
                                    }
                                    if (win.fadeOutUs > 0L && presentationTimeUs > win.endUs - win.fadeOutUs) {
                                        when (win.fadeOutMode) {
                                            1 -> {
                                                val mid = win.endUs - win.fadeOutUs / 2L
                                                if (presentationTimeUs >= mid) alpha = 0f
                                            }
                                            else -> {
                                                val p = ((win.endUs - presentationTimeUs).toFloat() / win.fadeOutUs.toFloat()).coerceIn(0f, 1f)
                                                alpha *= p * p * (3f - 2f * p)
                                            }
                                        }
                                    }
                                    break
                                }
                            }
                            return StaticOverlaySettings.Builder().setAlphaScale(alpha.coerceIn(0f, 1f)).build()
                        }
                    }
                } else {
                    val hasAnyAudioClip = sortedClips.any { it.hasAudio && !it.isImage }
                    val hasGapsOrImages = sortedClips.any { it.isImage } || run {
                        var c = 0L
                        sortedClips.any { clip ->
                            val gap = clip.timelineStartMs - c
                            c = max(c, clip.timelineStartMs + (clip.durationMs ?: 3000L))
                            gap > 16L
                        }
                    }
                    // When mixing gaps/images with video clips, decouple audio into audio-only sequences so
                    // image items NEVER sit inside an audio-enabled sequence!
                    val decoupleAudio = hasAnyAudioClip && hasGapsOrImages && !isPassthrough
                    val primaryTrackTypes = if (hasAnyAudioClip && !decoupleAudio) {
                        setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                    } else {
                        setOf(C.TRACK_TYPE_VIDEO)
                    }
                    val videoSeq = EditedMediaItemSequence.Builder(primaryTrackTypes)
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
                        videoSeq.addItem(
                            buildEditedVideoClip(
                                clip = clip,
                                skipTransitionShader = false,
                                forceRemoveAudio = decoupleAudio,
                            ),
                        )
                        cursorMs += clip.durationMs ?: 3000L
                    }
                    sequences.add(videoSeq.build())
                    if (decoupleAudio) {
                        val zeros = LongArray(sortedClips.size)
                        appendDecoupledClipAudioSequences(sortedClips, zeros, zeros)
                    }
                }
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

        if (sequences.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "未找到可导出的音视频轨道（请确认素材包含有效音视频流）。", stage = "render"),
            )
        }

        val compBuilder = Composition.Builder(sequences)
        if (compositorSettings != null) {
            compBuilder.setVideoCompositorSettings(compositorSettings)
        }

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

            if (!forLivePlayer && ir.hasHtmlGraphics && ir.assembledHtml != null) {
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
            val remainingCompMs = (ir.durationMs - track.timelineStartMs).coerceAtLeast(100L)
            val maxAllowedDurMs = if (ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics) {
                min(track.durationMs ?: remainingCompMs, remainingCompMs)
            } else {
                track.durationMs ?: remainingCompMs
            }
            val effectiveOutMs: Long? = when {
                track.outMs != null && track.outMs > track.inMs -> {
                    val requestedLen = track.outMs - track.inMs
                    if ((ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics) && requestedLen > remainingCompMs) {
                        track.inMs + remainingCompMs
                    } else {
                        track.outMs
                    }
                }
                !track.loop && (ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics || track.durationMs != null) ->
                    track.inMs + maxAllowedDurMs
                else -> null
            }
            val mediaBuilder = MediaItem.Builder().setUri(uri)
            if (track.inMs > 0L || effectiveOutMs != null) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(track.inMs.coerceAtLeast(0L))
                if (effectiveOutMs != null && effectiveOutMs > track.inMs) {
                    clipCfg.setEndPositionMs(effectiveOutMs)
                }
                mediaBuilder.setClippingConfiguration(clipCfg.build())
            }
            val trackDur = effectiveOutMs?.let { (it - track.inMs).coerceAtLeast(100L) }
                ?: maxAllowedDurMs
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
                val f = File(uri.path!!)
                if (!f.isFile) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "Lottie 动画文件不存在：${layer.src}", stage = "validation"),
                    )
                }
                f.readText(Charsets.UTF_8)
            } else {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "无法读取 Lottie 动画：${layer.src}", stage = "validation"),
                    )
            }
            val parsed = LottieCompositionFactory.fromJsonStringSync(jsonText, null)
            val comp: LottieComposition = parsed.value ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "Lottie JSON 解析失败（${layer.src}）：${parsed.exception?.message ?: "格式无效"}",
                    stage = "validation",
                ),
            )
            val cx = layer.anchorX ?: ((layer.rect.x + layer.rect.w * 0.5f) * 2f - 1f)
            val cy = layer.anchorY ?: (1f - (layer.rect.y + layer.rect.h * 0.5f) * 2f)
            val sx = if (layer.anchorX != null) layer.scale else layer.rect.w
            val sy = if (layer.anchorY != null) layer.scale else layer.rect.h
            val settings = StaticOverlaySettings.Builder()
                .setOverlayFrameAnchor(0f, 0f)
                .setBackgroundFrameAnchor(cx.coerceIn(-1f, 1f), cy.coerceIn(-1f, 1f))
                .setScale(sx.coerceIn(0.05f, 4f), sy.coerceIn(0.05f, 4f))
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
        bitrateOverrideBps: Int? = null,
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
                    .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(container, isPassthrough = isPassthrough))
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
                    val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                        explicitAudioBitrate = ir.audioBitrate,
                        targetSizeMb = ir.targetSizeMb,
                        durationMs = ir.durationMs,
                    )
                    if (!container.isAudioOnly) {
                        val targetBps = bitrateOverrideBps ?: StudioSmartPlanner.resolveTargetBitrate(
                            width = ir.width,
                            height = ir.height,
                            fps = ir.fps,
                            quality = ir.quality,
                            explicitBitrate = ir.bitrate,
                            targetSizeMb = ir.targetSizeMb,
                            durationMs = ir.durationMs,
                            audioBitrate = aBps,
                        )
                        val vSettingsBuilder = VideoEncoderSettings.Builder()
                            .setBitrate(targetBps)
                            .setiFrameIntervalSeconds(if (ir.targetSizeMb != null) 4.0f else 2.0f)
                        if (ir.targetSizeMb != null) {
                            vSettingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        }
                        encBuilder.setRequestedVideoEncoderSettings(vSettingsBuilder.build())
                    }
                    encBuilder.setRequestedAudioEncoderSettings(
                        AudioEncoderSettings.Builder().setBitrate(aBps).build(),
                    )
                    builder.setEncoderFactory(encBuilder.build())
                    if (!container.isAudioOnly) {
                        builder.setEnsureFileStartsOnVideoFrameEnabled(true)
                    }
                } else if (plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4) {
                    builder.experimentalSetTrimOptimizationEnabled(true)
                    builder.experimentalSetMp4EditListTrimEnabled(true)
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
                        mainHandler.postDelayed(this, 350L)
                    }
                }
                mainHandler.postDelayed(poller, 350L)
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
            forceNoPassthrough = true,
            forLivePlayer = true,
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

    internal fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> {
        val raw = spec.opt("verifyFrames") ?: return emptyList()
        val maxSafeMs = if (durationMs > 120L) durationMs - 80L else max(0L, durationMs)
        return when (raw) {
            is Number -> {
                val count = raw.toInt().coerceIn(0, 6)
                if (count == 0 || durationMs <= 0L) emptyList()
                else if (count == 1) listOf((durationMs / 2L).coerceIn(0L, maxSafeMs))
                else (0 until count).map { i ->
                    ((durationMs.toDouble() * (i + 0.5)) / count.toDouble()).toLong().coerceIn(40L, max(40L, maxSafeMs))
                }.distinct()
            }
            is JSONArray -> {
                val out = ArrayList<Long>()
                for (i in 0 until min(raw.length(), 6)) {
                    val v = raw.optDouble(i, -1.0)
                    if (v >= 0.0) out.add(v.toLong().coerceIn(0L, max(0L, durationMs)))
                }
                out.distinct().sorted()
            }
            is Boolean -> {
                if (!raw || durationMs <= 0L) emptyList()
                else listOf(
                    (durationMs * 0.15).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.50).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.85).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                ).distinct()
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
