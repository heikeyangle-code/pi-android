package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import app.pi.bridge.DeviceActionException
import app.pi.bridge.MediaPathResolver
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import android.os.Build
import androidx.media3.effect.Presentation
import app.pi.bridge.DeviceDenial

/**
 * Direct still-frame video/image decoder, FrameExtractor batch cache, canvas compositor,
 * and verify-frame extraction helpers.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioDirectStillRenderer {

    internal fun resolveStillTimeMs(
        requestedTimeMs: Long,
        ir: StudioTimelineIr.TimelineIr,
    ): Pair<Long, String?> {
        val safeReq = requestedTimeMs.coerceAtLeast(0L)
        if (ir.videoClips.isNotEmpty() && ir.hasExplicitDuration && ir.durationMs > 0L) {
            val clamped = safeReq.coerceIn(0L, ir.durationMs)
            val warn = if (safeReq > ir.durationMs) {
                "请求的 timeMs (${safeReq}ms) 超出视频时长 (${ir.durationMs}ms)，已钳制到末尾帧。"
            } else {
                null
            }
            return clamped to warn
        }
        // Pure HTML / JS / GSAP compositions (or any composition without declared data-duration):
        // ALWAYS honor the exact requested timestamp instead of silently clamping to a 5000ms fallback!
        val warn = if (ir.hasExplicitDuration && ir.durationMs > 0L && safeReq > ir.durationMs) {
            "请求的 timeMs (${safeReq}ms) 超出声明时长 (${ir.durationMs}ms)，已按请求时间点抓帧。"
        } else {
            null
        }
        return safeReq to warn
    }


    /**
     * Direct, zero-MediaCodec, zero-Muxer frame-accurate still compositor (<300ms):
     * decodes active `<video>` / `<img>` clip(s) at `timeMs` matching Media3 `LAYOUT_SCALE_TO_FIT`,
     * and composites the true-alpha HyperFrames HTML overlay on top.
     */
    private val GLOBAL_NON_SPATIAL_EFFECT_TYPES = setOf("brightness", "contrast", "hsl", "rgb", "filter", "lut")

    internal fun renderDirectStillBitmap(
        context: Context,
        compiled: PiStudioEngine.CompiledStudioJob,
        timeMs: Long,
        enableUltraHdr: Boolean = false,
    ): Bitmap {
        var out: Bitmap? = null
        renderDirectStillBatch(context, compiled, listOf(timeMs), enableUltraHdr = enableUltraHdr) { _, _, bmp -> out = bmp }
        return out ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
    }

    /**
     * Single-entry FrameExtractor reuse across a still batch. Media3 FrameExtractor shares one
     * process-wide ExoPlayer singleton, so at most one instance may stay open; switching key
     * closes the previous instance first. Timed effects (activeAtMs-dependent) are never cached.
     */
    private class FrameExtractorCache {
        private var key: String? = null
        private var extractor: FrameExtractor? = null

        fun obtain(newKey: String, build: () -> FrameExtractor): FrameExtractor {
            val current = extractor
            if (current != null && key == newKey) return current
            close()
            val created = build()
            key = newKey
            extractor = created
            return created
        }

        fun invalidate(brokenKey: String) {
            if (key == brokenKey) close()
        }

        fun close() {
            runCatching { extractor?.close() }
            extractor = null
            key = null
        }
    }

    internal fun renderDirectStillBatch(
        context: Context,
        compiled: PiStudioEngine.CompiledStudioJob,
        timesMs: List<Long>,
        enableUltraHdr: Boolean = false,
        onFrame: (index: Int, timeMs: Long, bitmap: Bitmap) -> Unit,
    ) {
        if (timesMs.isEmpty()) return
        val ir = compiled.ir
        val hasHtml = ir.assembledHtml != null && ir.hasHtmlGraphics
        val hasVideo = ir.videoClips.isNotEmpty()
        val hasMedia3OnlyClipFeatures = ir.videoClips.any { it.videoEffects.isNotEmpty() || it.isImage }
        val hasGlobalPreEffects = ir.videoEffects.any { !it.isOverlay() }
        val useUnifiedStill = hasHtml &&
            ir.videoClips.any { !it.isImage } &&
            (!ir.usesOverrideClips || (!hasMedia3OnlyClipFeatures && !hasGlobalPreEffects))

        if (hasHtml && !hasVideo) {
            StudioStillAndPdfRenderer.captureHtmlStillBatch(
                context, ir.assembledHtml, compiled.baseDir,
                ir.authoredWidth, ir.authoredHeight, ir.width, ir.height,
                timesMs, transparentBg = false, bgColorArgb = ir.backgroundColorArgb, onFrame = onFrame,
            )
            return
        }

        if (useUnifiedStill) {
            val preparedUnifiedHtml = StudioUnifiedVideoHtml.prepareUnifiedVideoHtml(
                html = ir.assembledHtml!!,
                clips = ir.videoClips,
                probes = compiled.plan.clipProbes,
            )
            StudioBinaryDemuxer.StudioDemuxSession(
                context = context,
                baseDir = compiled.baseDir,
                clips = ir.videoClips,
                probes = compiled.plan.clipProbes,
            ).use { demuxSession ->
                StudioStillAndPdfRenderer.captureHtmlStillBatch(
                    context = context,
                    html = preparedUnifiedHtml,
                    baseDir = compiled.baseDir,
                    authoredW = ir.authoredWidth,
                    authoredH = ir.authoredHeight,
                    outW = ir.width,
                    outH = ir.height,
                    timesMs = timesMs,
                    transparentBg = false,
                    bgColorArgb = ir.backgroundColorArgb,
                    demuxSession = demuxSession,
                    onFrame = onFrame,
                )
            }
            return
        }

        val extractorCache = FrameExtractorCache()

        fun compositeFrame(idx: Int, timeMs: Long, overlayBmp: Bitmap?) {
            val activeClips = if (hasVideo) selectActiveClipsAtTime(ir.videoClips, timeMs, ir.durationMs) else emptyList()
            // Fast Ultra HDR direct delivery: when enableUltraHdr is active on API 34+ and there's a single
            // full-frame video clip without HTML overlay, deliver the Gainmap-bearing Bitmap directly
            // without flattening onto an SDR ARGB_8888 Canvas.
            if (enableUltraHdr &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                overlayBmp == null &&
                activeClips.size == 1 &&
                !activeClips[0].isImage &&
                StudioMedia3Pipeline.isFullFrameRect(activeClips[0].rect) &&
                activeClips[0].rectKeyframes.isEmpty() &&
                activeClips[0].alpha >= 0.999f &&
                abs(activeClips[0].rotationDegrees) <= 0.01f &&
                activeClips[0].videoFadeInMs == 0L &&
                activeClips[0].videoFadeOutMs == 0L
            ) {
                val clip = activeClips[0]
                val clipIdx = ir.videoClips.indexOf(clip)
                val clipDur = StudioMedia3Pipeline.effectiveClipDurationMs(clip, compiled.plan.clipProbes.getOrNull(clipIdx))
                val localMs = (timeMs - clip.timelineStartMs).coerceAtLeast(0L)
                val srcTimeMs = clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(localMs, clip.speed, clip.speedSegments)
                val directBmp = decodeClipSourceBitmap(
                    context = context,
                    baseDir = compiled.baseDir,
                    clip = clip,
                    srcTimeMs = srcTimeMs,
                    targetW = ir.width,
                    targetH = ir.height,
                    clipEffects = clip.videoEffects,
                    clipActiveAtMs = localMs,
                    clipDurationMs = clipDur,
                    globalEffects = ir.videoEffects,
                    globalActiveAtMs = timeMs,
                    totalDurationMs = ir.durationMs,
                    enableUltraHdr = true,
                    extractorCache = extractorCache,
                )
                if (directBmp != null) {
                    onFrame(idx, timeMs, directBmp)
                    return
                }
            }

            val canvasBmp = Bitmap.createBitmap(ir.width, ir.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(ir.backgroundColorArgb)
            var delivered = false
            try {
                if (activeClips.isNotEmpty()) {
                    val globalForClip = if (activeClips.size == 1) {
                        ir.videoEffects
                    } else {
                        ir.videoEffects.filter { it.type in GLOBAL_NON_SPATIAL_EFFECT_TYPES }
                    }
                    for (clip in activeClips) {
                        val clipIdx = ir.videoClips.indexOf(clip)
                        val clipDur = StudioMedia3Pipeline.effectiveClipDurationMs(clip, compiled.plan.clipProbes.getOrNull(clipIdx))
                        val localMs = (timeMs - clip.timelineStartMs).coerceAtLeast(0L)
                        val pipState = StudioMedia3Effects.evaluatePipAt(clip, localMs, clipDur)
                        if (pipState.alpha <= 1e-4f) continue
                        val srcTimeMs = clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(localMs, clip.speed, clip.speedSegments)
                        val effRect = StudioTimelineIr.NormalizedRect(pipState.x, pipState.y, pipState.w, pipState.h)
                        val targetW = (effRect.w * ir.width).roundToInt().coerceIn(64, ir.width)
                        val targetH = (effRect.h * ir.height).roundToInt().coerceIn(64, ir.height)
                        decodeClipSourceBitmap(
                            context = context,
                            baseDir = compiled.baseDir,
                            clip = clip,
                            srcTimeMs = srcTimeMs,
                            targetW = targetW,
                            targetH = targetH,
                            clipEffects = clip.videoEffects,
                            clipActiveAtMs = localMs,
                            clipDurationMs = clipDur,
                            globalEffects = globalForClip,
                            globalActiveAtMs = timeMs,
                            totalDurationMs = ir.durationMs,
                            enableUltraHdr = false,
                            extractorCache = extractorCache,
                        )?.let { raw ->
                            try {
                                drawClipBitmapFitToCanvas(
                                    canvas = canvas,
                                    srcBmp = raw,
                                    canvasW = ir.width,
                                    canvasH = ir.height,
                                    rect = effRect,
                                    fit = clip.fit,
                                    alpha = pipState.alpha,
                                    rotationDegrees = pipState.rotationDegrees,
                                )
                            } finally {
                                runCatching { if (!raw.isRecycled) raw.recycle() }
                            }
                        }
                    }
                }
                if (overlayBmp != null) canvas.drawBitmap(overlayBmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                delivered = true
                onFrame(idx, timeMs, canvasBmp)
            } catch (t: Throwable) {
                if (!delivered) runCatching { if (!canvasBmp.isRecycled) canvasBmp.recycle() }
                throw t
            } finally {
                if (overlayBmp != null) runCatching { if (!overlayBmp.isRecycled) overlayBmp.recycle() }
            }
        }

        try {
            if (hasHtml) {
                StudioStillAndPdfRenderer.captureHtmlStillBatch(
                    context, ir.assembledHtml, compiled.baseDir,
                    ir.authoredWidth, ir.authoredHeight, ir.width, ir.height,
                    timesMs, transparentBg = true,
                ) { idx, tMs, overlay -> compositeFrame(idx, tMs, overlay) }
            } else {
                timesMs.forEachIndexed { idx, tMs -> compositeFrame(idx, tMs, null) }
            }
        } finally {
            extractorCache.close()
        }
    }

    internal fun selectActiveClipsAtTime(
        clips: List<StudioTimelineIr.VideoClipIr>,
        timeMs: Long,
        totalDurationMs: Long,
    ): List<StudioTimelineIr.VideoClipIr> {
        if (clips.isEmpty()) return emptyList()
        val sorted = clips.sortedWith(compareBy<StudioTimelineIr.VideoClipIr> { it.zIndex }.thenBy { it.timelineStartMs })
        val active = sorted.filter { clip ->
            val endMs = clip.timelineStartMs + (clip.durationMs ?: totalDurationMs).coerceAtLeast(1L)
            timeMs >= clip.timelineStartMs && timeMs < endMs
        }
        if (active.isNotEmpty()) return active
        // If timeMs sits right at the end boundary, show the clip(s) ending at totalDurationMs
        if (timeMs >= totalDurationMs - 50L) {
            val tail = sorted.filter { clip ->
                val endMs = clip.timelineStartMs + (clip.durationMs ?: totalDurationMs).coerceAtLeast(1L)
                abs(endMs - totalDurationMs) <= 60L || endMs >= totalDurationMs
            }
            if (tail.isNotEmpty()) return tail
        }
        return emptyList()
    }

    internal fun roundToEvenDim(v: Int): Int {
        val clamped = v.coerceIn(16, 4096)
        return if (clamped % 2 == 0) clamped else clamped + 1
    }

    private fun decodeClipSourceBitmap(
        context: Context,
        baseDir: File?,
        clip: StudioTimelineIr.VideoClipIr,
        srcTimeMs: Long,
        targetW: Int = 1920,
        targetH: Int = 1920,
        clipEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        clipActiveAtMs: Long = 0L,
        clipDurationMs: Long = 0L,
        globalEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        globalActiveAtMs: Long = 0L,
        totalDurationMs: Long = 0L,
        enableUltraHdr: Boolean = false,
        extractorCache: FrameExtractorCache? = null,
    ): Bitmap? {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
        return if (clip.isImage) {
            val sourceSpec = uri.path?.takeIf { uri.scheme == "file" } ?: uri.toString()
            runCatching {
                MediaPathResolver.decodeBitmap(
                    context = context,
                    rawSource = sourceSpec,
                    maxSide = max(targetW, targetH).coerceIn(64, 4096),
                    allowHardware = false,
                )
            }.getOrNull() ?: runCatching {
                if (uri.scheme == "file" && uri.path != null) {
                    BitmapFactory.decodeFile(uri.path)
                } else {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }
            }.getOrNull()
        } else {
            val evenW = roundToEvenDim(targetW)
            val evenH = roundToEvenDim(targetH)
            val tsMs = srcTimeMs.coerceAtLeast(0L)
            val clipPre = clipEffects.filter { !it.isOverlay() }
            val clipOverlays = clipEffects.filter { it.isOverlay() }
            val globalPre = globalEffects.filter { !it.isOverlay() }
            val globalOverlays = globalEffects.filter { it.isOverlay() }
            val extractorEffects = buildList<Effect> {
                if (clipPre.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = clipPre,
                            baseDir = baseDir,
                            activeAtMs = clipActiveAtMs,
                            totalDurationMs = clipDurationMs,
                            canvasWidth = evenW,
                            canvasHeight = evenH,
                        ),
                    )
                }
                if (globalPre.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalPre,
                            baseDir = baseDir,
                            activeAtMs = globalActiveAtMs,
                            totalDurationMs = totalDurationMs,
                            canvasWidth = evenW,
                            canvasHeight = evenH,
                        ),
                    )
                }
                add(Presentation.createForWidthAndHeight(evenW, evenH, StudioMedia3Effects.resolvePresentationLayout(clip.fit)))
                if (clipOverlays.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = clipOverlays,
                            baseDir = baseDir,
                            activeAtMs = clipActiveAtMs,
                            totalDurationMs = clipDurationMs,
                            canvasWidth = evenW,
                            canvasHeight = evenH,
                        ),
                    )
                }
                if (globalOverlays.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalOverlays,
                            baseDir = baseDir,
                            activeAtMs = globalActiveAtMs,
                            totalDurationMs = totalDurationMs,
                            canvasWidth = evenW,
                            canvasHeight = evenH,
                        ),
                    )
                }
            }
            // Official Media3 FrameExtractor: FrameExtractorInternal allocates a fresh caller-owned Bitmap
            // (including native Gainmap when enableUltraHdr=true) and never recycles it on close().
            // Key by the exact active effect subset (and timestamps when any active effect is time-varying)
            // so static batches reuse FrameExtractor while animated keyframes always evaluate accurately.
            val activeClipSpecs = clipEffects.filter { it.isActiveAt(clipActiveAtMs) }
            val activeGlobalSpecs = globalEffects.filter { it.isActiveAt(globalActiveAtMs) }
            val cacheKey = if (extractorCache != null) {
                buildString {
                    append(uri).append('|').append(evenW).append('x').append(evenH).append('|').append(clip.fit).append('|').append(enableUltraHdr)
                    if (activeClipSpecs.any { it.isTimeVarying() }) append("|CT:").append(clipActiveAtMs)
                    if (activeGlobalSpecs.any { it.isTimeVarying() }) append("|GT:").append(globalActiveAtMs)
                    for (ef in activeClipSpecs) append("|C:").append(ef.fingerprint())
                    for (ef in activeGlobalSpecs) append("|G:").append(ef.fingerprint())
                }
            } else {
                null
            }
            fun buildExtractor(): FrameExtractor {
                val builder = FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.EXACT)
                    .setEffects(extractorEffects)
                if (enableUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    builder.setEnableUltraHdr(true)
                }
                return builder.build()
            }
            val media3Bmp = runCatching {
                app.pi.bridge.media.MediaExecutionScheduler.withFrameExtractorLock {
                    if (cacheKey != null && extractorCache != null) {
                        val extractor = extractorCache.obtain(cacheKey) { buildExtractor() }
                        try {
                            extractor.getFrame(tsMs).get(12L, TimeUnit.SECONDS).bitmap.takeIf { !it.isRecycled }
                        } catch (t: Throwable) {
                            extractorCache.invalidate(cacheKey)
                            throw t
                        }
                    } else {
                        // Ensure no cached extractor stays open while another instance is created
                        // (Media3 FrameExtractor shares one process-wide ExoPlayer singleton).
                        extractorCache?.close()
                        buildExtractor().use { extractor ->
                            extractor.getFrame(tsMs).get(12L, TimeUnit.SECONDS).bitmap.takeIf { !it.isRecycled }
                        }
                    }
                }
            }.getOrNull()
            if (media3Bmp != null) return media3Bmp

            // Fallback: scaled platform MediaMetadataRetriever (API 28+ BitmapParams ARGB_8888)
            extractorCache?.close()
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme == "file" && uri.path != null) {
                    retriever.setDataSource(uri.path)
                } else {
                    retriever.setDataSource(context, uri)
                }
                val us = tsMs * 1000L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val params = MediaMetadataRetriever.BitmapParams().apply {
                        preferredConfig = Bitmap.Config.ARGB_8888
                    }
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, evenW, evenH, params)
                        ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH, params)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, evenW, evenH)
                        ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH)
                } else {
                    retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    /** Matches Media3 `Presentation.LAYOUT_*` (`contain` / `cover` / `stretch`) plus PiP alpha & rotation. */
    private fun drawClipBitmapFitToCanvas(
        canvas: Canvas,
        srcBmp: Bitmap,
        canvasW: Int,
        canvasH: Int,
        rect: StudioTimelineIr.NormalizedRect?,
        fit: String = "contain",
        alpha: Float = 1f,
        rotationDegrees: Float = 0f,
    ) {
        val effRect = rect ?: StudioTimelineIr.NormalizedRect()
        val boxL = effRect.x * canvasW
        val boxT = effRect.y * canvasH
        val boxW = (effRect.w * canvasW).coerceAtLeast(1f)
        val boxH = (effRect.h * canvasH).coerceAtLeast(1f)
        val srcW = srcBmp.width.coerceAtLeast(1).toFloat()
        val srcH = srcBmp.height.coerceAtLeast(1).toFloat()
        val srcRect = RectF(0f, 0f, srcW, srcH)
        val dstBox = RectF(boxL, boxT, boxL + boxW, boxT + boxH)
        val matrix = Matrix()
        when (fit.lowercase()) {
            "stretch", "fill" -> matrix.setRectToRect(srcRect, dstBox, Matrix.ScaleToFit.FILL)
            "cover", "crop", "fill_crop" -> {
                val scale = max(boxW / srcW, boxH / srcH)
                val dx = boxL + (boxW - srcW * scale) * 0.5f
                val dy = boxT + (boxH - srcH * scale) * 0.5f
                matrix.setScale(scale, scale)
                matrix.postTranslate(dx, dy)
            }
            else -> matrix.setRectToRect(srcRect, dstBox, Matrix.ScaleToFit.CENTER)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.alpha = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        }
        val saveCount = canvas.save()
        try {
            if (abs(rotationDegrees) > 0.01f) {
                // OpenGL NDC +Y is up (CCW positive); Android Canvas +Y is down, so negate angle.
                canvas.rotate(-rotationDegrees, dstBox.centerX(), dstBox.centerY())
            }
            if (fit.equals("cover", ignoreCase = true) || fit.equals("crop", ignoreCase = true)) {
                canvas.clipRect(dstBox)
            }
            canvas.drawBitmap(srcBmp, matrix, paint)
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    /**
     * Batch-extracts scaled verification frames from [videoFile] using a single Media3
     * [FrameExtractor] (GPU hardware decode + HDR->SDR + GPU downscale), falling back to a
     * single [MediaMetadataRetriever] only for any timestamps that Media3 cannot decode.
     */
    internal fun extractVerifyFramesBatch(
        context: Context,
        videoFile: File,
        timestampsMs: List<Long>,
        maxWidth: Int = 480,
    ): Map<Long, Bitmap> {
        val out = LinkedHashMap<Long, Bitmap>(timestampsMs.size)
        if (!videoFile.isFile || videoFile.length() == 0L || timestampsMs.isEmpty()) return out
        val uri = Uri.fromFile(videoFile)
        val probe = StudioSmartPlanner.probeUri(context, uri)
        val dispW = if (probe.valid && probe.width > 0 && probe.height > 0) {
            if (probe.rotation % 180 != 0) probe.height else probe.width
        } else {
            maxWidth
        }
        val dispH = if (probe.valid && probe.width > 0 && probe.height > 0) {
            if (probe.rotation % 180 != 0) probe.width else probe.height
        } else {
            maxWidth
        }
        val dstW = roundToEvenDim(min(dispW, maxWidth).coerceAtLeast(64))
        val dstH = roundToEvenDim(((dispH.toDouble() * dstW) / dispW.coerceAtLeast(1).toDouble()).roundToInt().coerceAtLeast(64))

        runCatching {
            app.pi.bridge.media.MediaExecutionScheduler.withFrameExtractorLock {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.EXACT)
                    .setEffects(listOf(Presentation.createForWidthAndHeight(dstW, dstH, Presentation.LAYOUT_SCALE_TO_FIT)))
                    .build()
                    .use { extractor ->
                        for (ts in timestampsMs) {
                            runCatching {
                                val frame = extractor.getFrame(ts.coerceAtLeast(0L)).get(10L, TimeUnit.SECONDS)
                                val bmp = frame.bitmap
                                if (!bmp.isRecycled) {
                                    out[ts] = bmp
                                }
                            }
                        }
                    }
            }
        }

        val missing = timestampsMs.filter { !out.containsKey(it) }
        if (missing.isNotEmpty()) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoFile.absolutePath)
                for (ts in missing) {
                    val us = ts.coerceAtLeast(0L) * 1000L
                    val bmp = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val params = MediaMetadataRetriever.BitmapParams().apply {
                                preferredConfig = Bitmap.Config.ARGB_8888
                            }
                            retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, dstW, dstH, params)
                                ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH, params)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, dstW, dstH)
                                ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH)
                        } else {
                            retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                                ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    }.getOrNull()
                    if (bmp != null) out[ts] = bmp
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
        }
        return out
    }
}
