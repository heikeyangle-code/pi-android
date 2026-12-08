package app.pi.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import androidx.exifinterface.media.ExifInterface
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.util.Pair as AndroidPair
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.SpeedParameters
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.DefaultGainProvider
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.effect.AlphaScale
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Brightness
import androidx.media3.effect.CanvasOverlay
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.PassthroughShaderProgram
import androidx.media3.effect.GaussianBlur
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.LanczosResample
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.lottie.LottieOverlay
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.TimestampWrapper
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.AudioMasteringChainBuilder
import app.pi.bridge.media.CompositionDraftStore
import app.pi.bridge.media.CompositionProjectStore
import app.pi.bridge.media.DynamicEqDuckingAudioProcessor
import app.pi.bridge.media.LookaheadTruePeakLimiterProcessor
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.Pcm16ToFloatAudioProcessor
import app.pi.bridge.media.PiGlEffects
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.media.RichTextTypography
import app.pi.bridge.media.StudioEffectsEngine
import app.pi.bridge.media.StudioWorkflowTools
import app.pi.bridge.media.TransitionTimelinePlanner
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Hardware video editing & GPU effects engine powered by official Jetpack Media3 Transformer (1.11.1).
 *
 * Uses official Media3 APIs throughout:
 *  - Audio: `GainProcessor` + `DefaultGainProvider` (linear / equal-power fades, arbitrary channels,
 *    keyframed BGM ducking) and `SilenceSkippingAudioProcessor`.
 *  - Video Effects: `Crop`, `ScaleAndRotateTransformation`, `AlphaScale`, `Contrast`, `Brightness`,
 *    `GaussianBlur`, `RgbAdjustment`, `HslAdjustment`, `RgbFilter`, `SingleColorLut` (`.cube` 3D LUT
 *    and HaldCLUT PNG), `LanczosResample`, `Presentation`, `SafeFrameDropEffect`, `TimestampWrapper`,
 *    `OverlayEffect` (`TextOverlay`, `BitmapOverlay`, `CanvasOverlay` for styled text / progress bar /
 *    live timecode + animated keyframe `OverlaySettings`), and zero-copy custom GLSL shaders.
 *  - Speed: constant `speed` or piecewise `speedSegments` via official `SpeedParameters` (`maintainPitch`).
 *  - Multi-track: `VideoCompositorSettings` with optional `primaryLayout` (`inputId = 0`) + secondary
 *    `videoTracks` and `audioTracks` with `addGap`.
 *  - Encoding: `DefaultEncoderFactory` with `CodecDbLite`, full `VideoEncoderSettings` (`bitrate`,
 *    `bitrateMode`, `iFrameIntervalSec`, `maxBFrames`), and `AudioEncoderSettings` (`audioBitrate`).
 */
@OptIn(UnstableApi::class)
object VideoComposeEngine {

    internal const val MAX_CONCURRENT_JOBS = 2
    internal const val PROGRESS_POLL_INTERVAL_MS = 400L
    internal const val DEFAULT_IMAGE_DURATION_MS = 3000L
    internal const val DEFAULT_IMAGE_FRAME_RATE = 30

    internal val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif", "avif",
    )

    internal val transformerThread: HandlerThread by lazy {
        HandlerThread("pi-media3-transformer").apply { start() }
    }

    internal val transformerHandler: Handler by lazy {
        Handler(transformerThread.looper)
    }

    internal val ioExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pi-media3-io").apply { isDaemon = true }
    }

    internal val composeSemaphore = Semaphore(MAX_CONCURRENT_JOBS, true)

    internal data class ClipVideoProbe(
        val width: Int,
        val height: Int,
        val isHdr: Boolean,
    )

    internal data class ClipBuildResult(
        val item: EditedMediaItem,
        val uri: Uri,
        val isImage: Boolean,
        val hasClipping: Boolean,
        val hasVideoEffect: Boolean,
        val hasAudioEffect: Boolean,
        val hasSpeedChange: Boolean,
        val removeAudio: Boolean,
        val removeVideo: Boolean,
        val estimatedDurationMs: Long,
        val maxSourceZoom: Float = 1f,
    )

    internal data class CompositionBuildResult(
        val composition: Composition,
        val sequences: List<EditedMediaItemSequence>,
        val compositionAudioProcessors: List<AudioProcessor>,
        val canTrimOptimize: Boolean,
        val imageDecodeMaxDim: Int? = null,
        val estimatedDurationMs: Long = 0L,
        val outputWidth: Int = 1080,
        val outputHeight: Int = 1920,
        val isAudioOnly: Boolean = false,
        val primarySpeechRanges: List<AudioDspMath.TimeIntervalMs> = emptyList(),
        val measuredInputLufs: Double? = null,
        val appliedLufsGainDb: Double? = null,
        val timelinePlan: TransitionTimelinePlanner.TimelinePlan = TransitionTimelinePlanner.TimelinePlan(false, 0L, emptyList(), emptyList()),
        val warnings: List<String> = emptyList(),
        val hdrMode: Int = Composition.HDR_MODE_KEEP_HDR,
    )

    internal data class GainKeyframe(val timeMs: Long, val gain: Float)
    internal data class SpeedSegment(val startUs: Long, val endUs: Long, val speed: Float)
    internal data class OverlayKeyframe(
        val timeUs: Long,
        val x: Float,
        val y: Float,
        val scaleX: Float,
        val scaleY: Float,
        val alpha: Float,
        val rotation: Float,
        val easing: String = "linear",
    )

    /**
     * Resolves whether `Transformer.Builder.setPortraitEncodingEnabled(true)` should be enabled.
     * Defaults to `true` whenever the target output is portrait (`width < height`) unless the
     * caller explicitly sets `output.portraitEncoding = false`.
     */
    internal fun resolvePortraitEncoding(
        outputSpec: JSONObject,
        outputWidth: Int,
        outputHeight: Int,
        isAudioOnly: Boolean,
    ): Boolean {
        if (isAudioOnly) return false
        if (outputSpec.has("portraitEncoding") && !outputSpec.isNull("portraitEncoding")) {
            return outputSpec.optBoolean("portraitEncoding", false)
        }
        return outputWidth > 0 && outputHeight > 0 && outputWidth < outputHeight
    }

    /**
     * Computes a crisp hardware-encoder-friendly default video bitrate when `output.bitrate` is omitted
     * (e.g., ~10.6 Mbps for 1080×1920@30fps, ~4.7 Mbps for 720p30, capped to 2..35 Mbps).
     */
    internal fun computeDefaultVideoBitrate(width: Int, height: Int, fps: Float): Int {
        val safeW = width.coerceAtLeast(160).toLong()
        val safeH = height.coerceAtLeast(160).toLong()
        val safeFps = fps.takeIf { !it.isNaN() && it > 0f }?.coerceIn(10f, 120f) ?: 30f
        return (safeW * safeH * safeFps.toDouble() * 0.17).toLong().coerceIn(2_000_000L, 35_000_000L).toInt()
    }

    internal fun hdrModeName(mode: Int): String = when (mode) {
        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL -> "tone_map_opengl"
        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC -> "tone_map_mediacodec"
        Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR -> "force_sdr"
        else -> "keep_hdr"
    }

    internal fun formatDiagnosticError(prefix: String, err: Throwable): String = buildString {
        if (prefix.isNotEmpty()) append(prefix).append(": ")
        if (err is ExportException) {
            append(err.errorCodeName)
            err.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        } else {
            append(err.javaClass.simpleName)
            err.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        }
        var cause: Throwable? = err.cause
        var depth = 0
        while (cause != null && depth < 5) {
            val msg = cause.message?.takeIf { it.isNotBlank() }
            append(" <- ").append(cause.javaClass.simpleName)
            if (msg != null) append("(").append(msg).append(")")
            cause = cause.cause
            depth++
        }
        val root = generateSequence(err) { it.cause }.last()
        val frame = root.stackTrace.firstOrNull { el ->
            el.className.startsWith("app.pi.") || el.className.startsWith("androidx.media3.")
        } ?: err.stackTrace.firstOrNull { el ->
            el.className.startsWith("app.pi.") || el.className.startsWith("androidx.media3.")
        }
        if (frame != null) {
            val simpleCls = frame.className.substringAfterLast('.')
            append(" @ ").append(simpleCls).append('.').append(frame.methodName)
            if (frame.lineNumber > 0) append(':').append(frame.lineNumber)
        }
    }

    internal fun probeOutputRotationAndMime(context: Context, file: File): Pair<Int, String?> {
        var rotation = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }
        var videoMime: String? = null
        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoMime = mime
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { extractor.release() }
        }
        return rotation to videoMime
    }

    /**
     * Builds an official Media3 [Composition] directly from a saved `.pi-comp.json` draft so
     * [androidx.media3.transformer.CompositionPlayer] plays multi-track transitions, LUTs,
     * color grading, audio mastering, and subtitles in real time without pre-encoding.
     */
    internal fun buildPreviewComposition(
        context: Context,
        spec: JSONObject,
        overlayBitmaps: MutableList<Bitmap>,
        tempFiles: MutableList<File> = ArrayList(),
    ): CompositionDraftStore.PreviewCompositionHandle {
        val clipsJson = spec.optJSONArray("clips")
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "草稿缺少 clips 片段。"))
        val outputSpec = spec.optJSONObject("output") ?: JSONObject()
        val built = buildComposition(
            context = context.applicationContext,
            spec = spec,
            clipsJson = clipsJson,
            outputSpec = outputSpec,
            overlayBitmaps = overlayBitmaps,
            tempFiles = tempFiles,
            forceRemoveVideo = false,
            detectedPrimarySpeech = emptyList(),
            lufsGainDb = null,
            lufsTruePeakDb = null,
        )
        return CompositionDraftStore.PreviewCompositionHandle(
            composition = built.composition,
            spec = spec,
            estimatedDurationMs = built.estimatedDurationMs,
            width = built.outputWidth,
            height = built.outputHeight,
            overlayBitmaps = overlayBitmaps,
            tempFiles = tempFiles,
        )
    }

    fun startCompose(context: Context, rawSpec: JSONObject): JSONObject {
        val appContext = context.applicationContext
        val resolvedProject = CompositionProjectStore.resolveSpecWithProject(appContext, rawSpec)
        val spec = resolvedProject.spec

        // Optional project dump / save before execution
        var savedProjectGuestPath: String? = null
        resolvedProject.dumpProjectPath?.let { dumpPath ->
            val dumpedFile = CompositionProjectStore.writeProject(appContext, dumpPath, spec, "composition_project.json")
            savedProjectGuestPath = MediaPathResolver.toGuestPath(appContext, dumpedFile)
            if (spec.optBoolean("dumpOnly", false) || !spec.has("clips")) {
                return JSONObject().apply {
                    put("dumpOnly", true)
                    put("dumped", true)
                    put("dumpedProject", savedProjectGuestPath)
                    put("status", "completed")
                    put("path", savedProjectGuestPath)
                    put("hostPath", dumpedFile.absolutePath)
                    put("bytes", dumpedFile.length())
                }
            }
        }
        resolvedProject.saveProjectPath?.let { savePath ->
            val savedFile = CompositionProjectStore.writeProject(appContext, savePath, spec, "composition_project.json")
            savedProjectGuestPath = MediaPathResolver.toGuestPath(appContext, savedFile)
        }

        val rawClipsJson = spec.optJSONArray("clips")
        if (rawClipsJson == null || rawClipsJson.length() == 0) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BAD_REQUEST,
                    reason = "video_compose 需要至少 1 个 clips 片段。",
                    stage = "validation",
                    hint = "请传入 clips 数组，或通过 project 指定已有工程文件。",
                ),
            )
        }
        // Work on an isolated copy of clips so beatSync / prepareAssets never mutate caller/cached JSON.
        val clipsJson = JSONArray(rawClipsJson.toString())
        val rawOutputSpec = spec.optJSONObject("output") ?: JSONObject()
        val outputSpec = JSONObject(rawOutputSpec.toString())
        val dryRun = spec.optBoolean("dryRun", false) || outputSpec.optBoolean("dryRun", false)
        val validateOnly = spec.optBoolean("validate", false) || outputSpec.optBoolean("validate", false)
        val previewOnly = outputSpec.optBoolean("previewOnly", false)

        if (validateOnly) {
            val report = validateFullSpec(appContext, spec, clipsJson, outputSpec)
            val unknownW = collectUnknownParamWarnings(spec, outputSpec, clipsJson)
            if (unknownW.isNotEmpty()) {
                val arr = report.optJSONArray("warnings") ?: JSONArray().also { report.put("warnings", it) }
                for (w in unknownW) arr.put(w)
            }
            savedProjectGuestPath?.let { report.put("savedProjectPath", it) }
            return report
        }

        // Snapshot mode: render exact frame(s) from the composition without encoding the full timeline!
        val snapshotTimesMs = parseSnapshotTimestamps(spec, outputSpec)
        if (snapshotTimesMs.isNotEmpty()) {
            val snapObj = spec.optJSONObject("snapshot") ?: outputSpec.optJSONObject("snapshot")
            val snapRes = renderCompositionSnapshots(
                context = appContext,
                spec = spec,
                clipsJson = clipsJson,
                outputSpec = outputSpec,
                timestampsMs = snapshotTimesMs,
                cropSpec = snapObj?.opt("crop"),
                buildStrip = snapObj?.optBoolean("strip", false) == true,
                measureLuma = snapObj?.let {
                    if (it.has("luma")) it.optBoolean("luma", true) else it.optBoolean("measureLuma", true)
                } ?: true,
                maxWidth = snapObj?.optInt("maxWidth", 1080) ?: 1080,
                outputDirRaw = snapObj?.optString("outputDir")?.takeIf { it.isNotBlank() },
                outputPathRaw = snapObj?.optString("outputPath")?.takeIf { it.isNotBlank() },
            )
            savedProjectGuestPath?.let { snapRes.put("savedProjectPath", it) }
            return snapRes
        }

        val container = PiMuxerFactory.resolveContainer(
            rawContainer = outputSpec.optString("container").takeIf { it.isNotBlank() },
            outputPath = outputSpec.optString("path").takeIf { it.isNotBlank() },
        )
        val requestedVideoMime = normalizeVideoMime(outputSpec.optString("videoMime"))
        val requestedAudioMime = normalizeAudioMime(outputSpec.optString("audioMime"))
        val (effectiveVideoMime, effectiveAudioMime) = PiMuxerFactory.resolveEffectiveMimes(
            container = container,
            requestedVideoMime = requestedVideoMime,
            requestedAudioMime = requestedAudioMime,
        )
        normalizeBitrateMode(outputSpec.optString("bitrateMode"))

        // Apply optional beatSync alignment cleanly to clipsJson before timeline planning / dryRun / render!
        val beatSyncReport = if (spec.opt("beatSync") == true || spec.optJSONObject("beatSync") != null) {
            applyBeatSyncToClips(appContext, spec, clipsJson, resolvedProject.piDocAssets)
        } else {
            null
        }

        // Resolve semantic quality ladder (`draft` downscales to 540p & 24fps!) before building composition.
        val rawQualityVal = if (outputSpec.has("quality") && !outputSpec.isNull("quality")) outputSpec.get("quality") else null
        val targetSizeMb = if (outputSpec.has("targetSizeMb") && !outputSpec.isNull("targetSizeMb")) {
            outputSpec.optDouble("targetSizeMb", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
        } else {
            null
        }
        val explicitBitrate = outputSpec.optInt("bitrate", 0)
        val explicitAudioBitrate = outputSpec.optInt("audioBitrate", 0)
        val explicitFps = if (outputSpec.has("frameRate") && !outputSpec.isNull("frameRate")) {
            outputSpec.optDouble("frameRate", 0.0).toFloat().takeIf { !it.isNaN() && it > 0f }
        } else {
            null
        }
        val preBaseSize = resolveInitialCanvasSize(appContext, clipsJson, outputSpec)
        val preQualityPlan = StudioWorkflowTools.resolveOutputQualitySpec(
            rawQuality = rawQualityVal,
            targetSizeMb = targetSizeMb,
            explicitBitrate = explicitBitrate,
            explicitAudioBitrate = explicitAudioBitrate,
            baseWidth = preBaseSize.width,
            baseHeight = preBaseSize.height,
            explicitFps = explicitFps,
            estimatedDurationMs = 30_000L, // refined with exact timeline duration right after buildComposition
        )
        val preflightWarnings = ArrayList<String>()
        preflightWarnings.addAll(collectUnknownParamWarnings(spec, outputSpec, clipsJson))
        var draftScaledFrom: String? = null
        if (!container.isAudioOnly && preQualityPlan.isDraft) {
            if (preBaseSize.width != preQualityPlan.width || preBaseSize.height != preQualityPlan.height) {
                draftScaledFrom = "${preBaseSize.width}x${preBaseSize.height}"
                preflightWarnings.add(
                    "output.quality='draft' 已将输出分辨率从 ${preBaseSize.width}x${preBaseSize.height} 降采样为 ${preQualityPlan.width}x${preQualityPlan.height} 以加速预览。",
                )
            }
            outputSpec.put("width", preQualityPlan.width)
            outputSpec.put("height", preQualityPlan.height)
            if (explicitFps == null) {
                outputSpec.put("frameRate", preQualityPlan.fps.toDouble())
            } else if (abs(explicitFps - preQualityPlan.fps) > 0.5f) {
                preflightWarnings.add(
                    "output.quality='draft' 默认帧率为 ${preQualityPlan.fps.toInt()}fps，当前因显式传入 output.frameRate=${explicitFps} 已保留为 ${explicitFps}fps。",
                )
            }
        }

        if (dryRun) {
            val dryBitmaps = ArrayList<Bitmap>()
            val dryTempFiles = ArrayList<File>()
            return try {
                val built = buildComposition(
                    context = appContext,
                    spec = spec,
                    clipsJson = clipsJson,
                    outputSpec = outputSpec,
                    overlayBitmaps = dryBitmaps,
                    tempFiles = dryTempFiles,
                    forceRemoveVideo = container.isAudioOnly,
                    effectiveVideoMime = effectiveVideoMime,
                )
                val finalQuality = StudioWorkflowTools.resolveOutputQualitySpec(
                    rawQuality = rawQualityVal,
                    targetSizeMb = targetSizeMb,
                    explicitBitrate = explicitBitrate,
                    explicitAudioBitrate = explicitAudioBitrate,
                    baseWidth = built.outputWidth,
                    baseHeight = built.outputHeight,
                    explicitFps = explicitFps ?: if (preQualityPlan.isDraft) preQualityPlan.fps else null,
                    estimatedDurationMs = built.estimatedDurationMs,
                )
                val portraitEncoding = resolvePortraitEncoding(outputSpec, built.outputWidth, built.outputHeight, container.isAudioOnly)
                JSONObject().apply {
                    put("dryRun", true)
                    put("status", "validated")
                    put("container", container.id)
                    put("durationMs", built.estimatedDurationMs)
                    put("width", built.outputWidth)
                    put("height", built.outputHeight)
                    put("portraitEncoding", portraitEncoding)
                    put("hdrMode", hdrModeName(built.hdrMode))
                    put("quality", finalQuality.tier)
                    put("bitrateReason", finalQuality.bitrateReason)
                    effectiveVideoMime?.let { put("effectiveVideoMime", it) }
                    effectiveAudioMime?.let { put("effectiveAudioMime", it) }
                    if (!container.isAudioOnly) put("targetVideoBitrate", finalQuality.targetVideoBitrate)
                    put("targetAudioBitrate", finalQuality.targetAudioBitrate)
                    put("timeline", built.timelinePlan.toJson())
                    beatSyncReport?.let { put("beatSync", it) }
                    savedProjectGuestPath?.let { put("savedProjectPath", it) }
                    draftScaledFrom?.let { put("draftScaledFrom", it) }
                    put("targetFps", finalQuality.fps.toDouble())
                    val allDryWarnings = (preflightWarnings + built.warnings).distinct()
                    if (allDryWarnings.isNotEmpty()) {
                        put("warnings", JSONArray(allDryWarnings))
                    }
                }
            } finally {
                recycleBitmaps(dryBitmaps)
                deleteTempFiles(dryTempFiles)
            }
        }

        if (previewOnly) {
            val previewBitmaps = ArrayList<Bitmap>()
            val previewTempFiles = ArrayList<File>()
            return try {
                val built = buildComposition(
                    context = appContext,
                    spec = spec,
                    clipsJson = clipsJson,
                    outputSpec = outputSpec,
                    overlayBitmaps = previewBitmaps,
                    tempFiles = previewTempFiles,
                    effectiveVideoMime = effectiveVideoMime,
                )
                val defaultDraftName = "compose_draft_${System.currentTimeMillis()}${CompositionDraftStore.DRAFT_SUFFIX}"
                val rawOut = outputSpec.optString("path").trim().takeIf { it.isNotEmpty() }?.let { p ->
                    if (CompositionDraftStore.isCompositionDraftFile(p)) p else "$p${CompositionDraftStore.DRAFT_SUFFIX}"
                }
                val draftFile = MediaPathResolver.resolveOutputFile(appContext, rawOut, defaultDraftName)
                val draftSpec = JSONObject(spec.toString()).put("clips", clipsJson)
                CompositionDraftStore.writeDraft(draftFile, draftSpec)
                JSONObject().apply {
                    put("previewOnly", true)
                    put("status", "completed")
                    put("path", MediaPathResolver.toGuestPath(appContext, draftFile))
                    put("hostPath", draftFile.absolutePath)
                    put("bytes", draftFile.length())
                    put("durationMs", built.estimatedDurationMs)
                    put("width", built.outputWidth)
                    put("height", built.outputHeight)
                    put("timeline", built.timelinePlan.toJson())
                    beatSyncReport?.let { put("beatSync", it) }
                    savedProjectGuestPath?.let { put("savedProjectPath", it) }
                    if (built.warnings.isNotEmpty()) {
                        put("warnings", JSONArray(built.warnings))
                    }
                }
            } finally {
                recycleBitmaps(previewBitmaps)
                deleteTempFiles(previewTempFiles)
            }
        }

        val resumeFromRaw = outputSpec.optString("resumeFromPath").trim().takeIf { it.isNotEmpty() }
        val resumeFile = resumeFromRaw?.let { raw ->
            if (!container.supportsResume) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "output.resumeFromPath 仅支持 mp4 容器（当前为 ${container.id}）。", stage = "validation"),
                )
            }
            val anySpeedEffect = (0 until clipsJson.length()).any { idx ->
                val c = clipsJson.optJSONObject(idx) ?: return@any false
                val segs = c.optJSONArray("speedSegments")
                val spd = c.optDouble("speed", 1.0)
                (segs != null && segs.length() > 0) || (!spd.isNaN() && !spd.isInfinite() && spd > 0.0 && spd != 1.0)
            }
            if (anySpeedEffect) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "output.resumeFromPath 暂不支持与 clips[].speed 或 speedSegments 变速特效同时使用（Media3 Transformer 限制）。",
                        stage = "validation",
                    ),
                )
            }
            MediaPathResolver.resolveExistingFile(appContext, raw)
        }

        val prepareAssetsCfg = spec.opt("prepareAssets")
        val wantsPrepareAssets = prepareAssetsCfg == true || prepareAssetsCfg is JSONObject
        val needsAutoDuck = hasAnyAutoDuckRequest(spec)
        val ambienceDuckCfg = resolveAmbienceDuckConfig(spec)
        val masterAudioObj = spec.optJSONObject("audio")
        val targetNormalizeLufs = masterAudioObj?.takeIf { it.has("normalizeLufs") && !it.isNull("normalizeLufs") }
            ?.optDouble("normalizeLufs", Double.NaN)
            ?.takeIf { !it.isNaN() && !it.isInfinite() }
            ?.coerceIn(-36.0, -5.0)
        val explicitTruePeakDb = masterAudioObj?.takeIf { it.has("truePeakLimitDb") && !it.isNull("truePeakLimitDb") }
            ?.optDouble("truePeakLimitDb", Double.NaN)
            ?.takeIf { !it.isNaN() && !it.isInfinite() }
            ?.coerceIn(-6.0, -0.1)
        val targetTruePeakDb = explicitTruePeakDb ?: -1.0
        val measureOutputLoudness = targetNormalizeLufs != null ||
            outputSpec.optBoolean("measureLoudness", false) ||
            masterAudioObj?.optBoolean("measureOutput", false) == true

        val exportAudioCfg = resolveExportAudioConfig(appContext, outputSpec)
        val sampleFramesCfg = parseSampleAndVerifyConfig(spec, outputSpec)

        val job = MediaJobManager.create("video_compose")
        val overlayBitmaps = ArrayList<Bitmap>()
        val tempFiles = ArrayList<File>()

        val outFile: File
        val initialBuilt: CompositionBuildResult
        val finalQualityPlan: StudioWorkflowTools.QualityPlan
        try {
            outFile = MediaPathResolver.resolveOutputFile(
                appContext,
                outputSpec.optString("path").takeIf { it.isNotBlank() },
                "compose_${job.id}.${container.extension}",
            )
            if (outFile.exists() && (resumeFile == null || outFile.canonicalPath != resumeFile.canonicalPath)) {
                outFile.delete()
            }

            // Always validate the full spec synchronously before returning jobId!
            initialBuilt = buildComposition(
                context = appContext,
                spec = spec,
                clipsJson = clipsJson,
                outputSpec = outputSpec,
                overlayBitmaps = overlayBitmaps,
                tempFiles = tempFiles,
                forceRemoveVideo = container.isAudioOnly,
                lufsTruePeakDb = if (targetNormalizeLufs == null) explicitTruePeakDb else null,
                effectiveVideoMime = effectiveVideoMime,
            )
            finalQualityPlan = StudioWorkflowTools.resolveOutputQualitySpec(
                rawQuality = rawQualityVal,
                targetSizeMb = targetSizeMb,
                explicitBitrate = explicitBitrate,
                explicitAudioBitrate = explicitAudioBitrate,
                baseWidth = initialBuilt.outputWidth,
                baseHeight = initialBuilt.outputHeight,
                explicitFps = explicitFps ?: if (preQualityPlan.isDraft) preQualityPlan.fps else null,
                estimatedDurationMs = initialBuilt.estimatedDurationMs,
            )
            val mp4EditListTrim = outputSpec.optBoolean("mp4EditListTrim", false)
            if (mp4EditListTrim) {
                val iFrameIntervalSec = outputSpec.optDouble("iFrameIntervalSec", -1.0).toFloat()
                val maxBFrames = outputSpec.optInt("maxBFrames", -1)
                val explicitPortraitEncoding = outputSpec.has("portraitEncoding") &&
                    !outputSpec.isNull("portraitEncoding") &&
                    outputSpec.optBoolean("portraitEncoding", false)
                val hasCustomVideoEncoder = explicitBitrate > 0 || outputSpec.has("bitrateMode") || iFrameIntervalSec > 0f || maxBFrames >= 0 || rawQualityVal != null || targetSizeMb != null
                val hasCustomAudioEncoder = explicitAudioBitrate > 0
                val canFastTrim = initialBuilt.canTrimOptimize &&
                    container == PiMuxerFactory.OutputContainer.MP4 &&
                    effectiveVideoMime == null &&
                    effectiveAudioMime == null &&
                    !hasCustomVideoEncoder &&
                    !hasCustomAudioEncoder &&
                    !explicitPortraitEncoding &&
                    !needsAutoDuck &&
                    ambienceDuckCfg == null &&
                    targetNormalizeLufs == null
                if (!canFastTrim) {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.BAD_REQUEST,
                            "output.mp4EditListTrim 仅支持单片段纯裁剪（不能与视频/音频特效、滤镜、叠加层、分辨率/帧率调整、多轨或重编码参数同时使用）。",
                            stage = "validation",
                        ),
                    )
                }
            }
        } catch (error: Throwable) {
            recycleBitmaps(overlayBitmaps)
            deleteTempFiles(tempFiles)
            val diag = CompositionProjectStore.classifyThrowable(error)
            job.fail(formatDiagnosticError("视频合成参数校验失败", error), diag.toJson())
            throw error
        }

        val saveToGallery = outputSpec.optBoolean("saveToGallery", false)
        val album = outputSpec.optString("album").takeIf { it.isNotBlank() }

        val activeTransformer = AtomicReference<Transformer?>(null)
        val activePoll = AtomicReference<Runnable?>(null)
        val activeAnalyzerCancel = AtomicReference<(() -> Unit)?>(null)
        val handedOffToTransformer = AtomicBoolean(false)
        val exportFinished = AtomicBoolean(false)
        val permitAcquired = AtomicBoolean(false)
        val permitReleased = AtomicBoolean(false)
        val fallbacks = JSONArray()

        fun releasePermitOnce() {
            if (permitAcquired.get() && permitReleased.compareAndSet(false, true)) {
                composeSemaphore.release()
            }
        }

        fun cleanupResources(deleteOutput: Boolean, safeToRecycleBitmaps: Boolean) {
            activePoll.getAndSet(null)?.let { transformerHandler.removeCallbacks(it) }
            if (safeToRecycleBitmaps) {
                recycleBitmaps(overlayBitmaps)
            } else {
                synchronized(overlayBitmaps) { overlayBitmaps.clear() }
            }
            deleteTempFiles(tempFiles)
            if (deleteOutput && !exportFinished.get()) {
                runCatching { if (outFile.exists()) outFile.delete() }
            }
            releasePermitOnce()
        }

        job.setCancelHook {
            activeAnalyzerCancel.getAndSet(null)?.invoke()
            if (handedOffToTransformer.get()) {
                transformerHandler.post {
                    activePoll.getAndSet(null)?.let { transformerHandler.removeCallbacks(it) }
                    activeTransformer.getAndSet(null)?.let { t ->
                        runCatching { t.cancel() }
                    }
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = false)
                }
            }
        }

        job.updateProgress(0, "queued")

        val capturedRequestCwd = MediaPathResolver.currentRequestCwd()
        ioExecutor.execute {
            while (!job.isCancelled) {
                val acquired = try {
                    composeSemaphore.tryAcquire(200L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (acquired) {
                    permitAcquired.set(true)
                    break
                }
            }
            if (job.isCancelled) {
                cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                return@execute
            }

            var activeBuilt = initialBuilt
            var preparedAssetsReport: StudioWorkflowTools.PrepareAssetsReport? = null
            var measuredLufs: Double? = null
            var appliedLufsGainDb: Double? = null
            var speechRanges: List<AudioDspMath.TimeIntervalMs> = emptyList()
            var ambienceDuckRanges: List<AudioDspMath.TimeIntervalMs> = emptyList()
            val cancelSignal = AtomicBoolean(false)

            // Optional asset normalization pre-pass (`prepareAssets: true`) with content-addressed disk cache.
            if (wantsPrepareAssets && !container.isAudioOnly && !job.isCancelled) {
                job.updateProgress(1, "preparing_assets")
                try {
                    MediaPathResolver.withRequestCwd(appContext, capturedRequestCwd) {
                        val prepObj = prepareAssetsCfg as? JSONObject
                        val prepFps = when {
                            prepObj != null && prepObj.has("targetFps") && !prepObj.isNull("targetFps") ->
                                prepObj.optDouble("targetFps", finalQualityPlan.fps.toDouble()).toFloat()
                            prepObj != null && prepObj.has("fps") && !prepObj.isNull("fps") ->
                                prepObj.optDouble("fps", finalQualityPlan.fps.toDouble()).toFloat()
                            else -> finalQualityPlan.fps
                        }
                        preparedAssetsReport = StudioWorkflowTools.prepareVideoAssets(
                            context = appContext,
                            clipsJson = clipsJson,
                            targetFps = prepFps,
                            maxLongSide = prepObj?.optInt("maxLongSide", maxOf(finalQualityPlan.width, finalQualityPlan.height, 1920))
                                ?: maxOf(finalQualityPlan.width, finalQualityPlan.height, 1920),
                            forceSdr = prepObj?.optBoolean("forceSdr", true) ?: true,
                            onProgress = { _, stage -> job.updateProgress(2, stage) },
                        )
                        if (!job.isCancelled && (preparedAssetsReport?.transcoded ?: 0) + (preparedAssetsReport?.cachedHits ?: 0) > 0) {
                            recycleBitmaps(overlayBitmaps)
                            deleteTempFiles(tempFiles)
                            activeBuilt = buildComposition(
                                context = appContext,
                                spec = spec,
                                clipsJson = clipsJson,
                                outputSpec = outputSpec,
                                overlayBitmaps = overlayBitmaps,
                                tempFiles = tempFiles,
                                forceRemoveVideo = container.isAudioOnly,
                                lufsTruePeakDb = if (targetNormalizeLufs == null) explicitTruePeakDb else null,
                                effectiveVideoMime = effectiveVideoMime,
                            )
                        }
                    }
                } catch (err: Throwable) {
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    val diag = CompositionProjectStore.classifyThrowable(err)
                    if (!job.isCancelled) job.fail(formatDiagnosticError("素材预处理失败", err), diag.toJson())
                    return@execute
                }
            }

            // Optional 2-pass official Media3 ExperimentalAnalyzerModeFactory audio pre-analysis
            // for Track-0 Auto-Ducking, Ambience Ducking, and/or exact ITU-R BS.1770-5 Loudness Normalization!
            if (needsAutoDuck || ambienceDuckCfg != null || targetNormalizeLufs != null) {
                job.updateProgress(2, "analyzing_audio")
                try {
                    MediaPathResolver.withRequestCwd(appContext, capturedRequestCwd) {
                        if (needsAutoDuck) {
                            val primaryAudioSeq = buildPrimaryAudioOnlySequenceForAnalysis(appContext, clipsJson)
                            if (primaryAudioSeq != null) {
                                val duckCfg = findFirstAutoDuckConfig(spec)
                                val speechReport = MediaAnalyzerEngine.analyzeAudioSequences(
                                    context = appContext,
                                    sequences = listOf(primaryAudioSeq),
                                    extraAudioProcessors = emptyList(),
                                    silenceThresholdDb = duckCfg.optDouble("thresholdDb", -36.0),
                                    minSilenceMs = duckCfg.optLong("minSilenceMs", 300L),
                                    paddingMs = duckCfg.optLong("paddingMs", 80L),
                                    computeBeats = false,
                                    cancelSignal = cancelSignal,
                                    onCancelAction = { fn ->
                                        activeAnalyzerCancel.set(
                                            if (fn == null) null else ({
                                                cancelSignal.set(true)
                                                fn()
                                            }),
                                        )
                                        if (job.isCancelled) {
                                            cancelSignal.set(true)
                                            fn?.invoke()
                                        }
                                    },
                                )
                                speechRanges = speechReport.speechRanges
                            }
                        }

                        if (ambienceDuckCfg != null && !job.isCancelled) {
                            val tracksArr = spec.optJSONArray("audioTracks")
                            val triggerTrack = tracksArr?.optJSONObject(ambienceDuckCfg.onTrackIndex)
                            val triggerSrc = triggerTrack?.optString("source")?.trim().orEmpty()
                            if (triggerTrack != null && triggerSrc.isNotEmpty()) {
                                val trackReport = MediaAnalyzerEngine.analyzeAudio(
                                    context = appContext,
                                    source = triggerSrc,
                                    silenceThresholdDb = ambienceDuckCfg.thresholdDb,
                                    minSilenceMs = 250L,
                                    paddingMs = 80L,
                                    computeBeats = false,
                                    speechDetectionMode = "energy",
                                )
                                val trackOffset = readOptionalMs(triggerTrack, "timelineStartMs", "insertAtMs", "gapMs").coerceAtLeast(0L)
                                val srcStart = readOptionalMs(triggerTrack, "trimStartMs", "clipStartMs", "sourceStartMs", "startMs").coerceAtLeast(0L)
                                val srcEnd = readOptionalMs(triggerTrack, "trimEndMs", "clipEndMs", "sourceEndMs", "endMs")
                                ambienceDuckRanges = trackReport.speechRanges.mapNotNull { seg ->
                                    val clippedStart = maxOf(seg.startMs, srcStart)
                                    val clippedEnd = if (srcEnd > srcStart) minOf(seg.endMs, srcEnd) else seg.endMs
                                    if (clippedEnd <= clippedStart) {
                                        null
                                    } else {
                                        AudioDspMath.TimeIntervalMs(
                                            clippedStart - srcStart + trackOffset,
                                            clippedEnd - srcStart + trackOffset,
                                        )
                                    }
                                }
                            }
                        }

                        if (targetNormalizeLufs != null && !job.isCancelled) {
                            val prePassBitmaps = ArrayList<Bitmap>()
                            val prePassTemps = ArrayList<File>()
                            try {
                                val preBuilt = buildComposition(
                                    context = appContext,
                                    spec = spec,
                                    clipsJson = clipsJson,
                                    outputSpec = outputSpec,
                                    overlayBitmaps = prePassBitmaps,
                                    tempFiles = prePassTemps,
                                    forceRemoveVideo = true,
                                    detectedPrimarySpeech = speechRanges,
                                    ambienceDuckTriggerRanges = ambienceDuckRanges,
                                    effectiveVideoMime = effectiveVideoMime,
                                )
                                val report = MediaAnalyzerEngine.analyzeAudioSequences(
                                    context = appContext,
                                    sequences = preBuilt.sequences,
                                    extraAudioProcessors = preBuilt.compositionAudioProcessors,
                                    computeBeats = false,
                                    cancelSignal = cancelSignal,
                                    onCancelAction = { fn ->
                                        activeAnalyzerCancel.set(
                                            if (fn == null) null else ({
                                                cancelSignal.set(true)
                                                fn()
                                            }),
                                        )
                                        if (job.isCancelled) {
                                            cancelSignal.set(true)
                                            fn?.invoke()
                                        }
                                    },
                                )
                                if (report.integratedLufs > AudioDspMath.MIN_DB + 1.0) {
                                    measuredLufs = report.integratedLufs
                                    appliedLufsGainDb = (targetNormalizeLufs - report.integratedLufs).coerceIn(-24.0, 24.0)
                                }
                            } finally {
                                recycleBitmaps(prePassBitmaps)
                                deleteTempFiles(prePassTemps)
                            }
                        }

                        if (!job.isCancelled) {
                            recycleBitmaps(overlayBitmaps)
                            deleteTempFiles(tempFiles)
                            activeBuilt = buildComposition(
                                context = appContext,
                                spec = spec,
                                clipsJson = clipsJson,
                                outputSpec = outputSpec,
                                overlayBitmaps = overlayBitmaps,
                                tempFiles = tempFiles,
                                forceRemoveVideo = container.isAudioOnly,
                                detectedPrimarySpeech = speechRanges,
                                ambienceDuckTriggerRanges = ambienceDuckRanges,
                                lufsGainDb = appliedLufsGainDb,
                                lufsTruePeakDb = if (targetNormalizeLufs != null) targetTruePeakDb else explicitTruePeakDb,
                                effectiveVideoMime = effectiveVideoMime,
                            )
                        }
                    }
                    if (job.isCancelled) {
                        cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                        return@execute
                    }
                } catch (err: Throwable) {
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    val diag = CompositionProjectStore.classifyThrowable(err)
                    if (!job.isCancelled) {
                        job.fail(formatDiagnosticError("音频预分析失败", err), diag.toJson())
                    }
                    return@execute
                }
            }

            // Lossless WAV export via official ExperimentalAnalyzerModeFactory + WavSinkAudioProcessor + WavMuxer
            if (container == PiMuxerFactory.OutputContainer.WAV) {
                job.updateProgress(3, "encoding")
                try {
                    val wavDurMs = MediaAnalyzerEngine.exportCompositionToWav(
                        context = appContext,
                        sequences = activeBuilt.sequences,
                        compositionAudioProcessors = activeBuilt.compositionAudioProcessors,
                        outputFile = outFile,
                        job = job,
                        onCancelAction = { fn ->
                            activeAnalyzerCancel.set(fn)
                            if (job.isCancelled) fn?.invoke()
                        },
                    )
                    exportFinished.set(true)
                    cleanupResources(deleteOutput = false, safeToRecycleBitmaps = true)
                    val result = JSONObject().apply {
                        put("path", MediaPathResolver.toGuestPath(appContext, outFile))
                        put("hostPath", outFile.absolutePath)
                        put("container", "wav")
                        put("bytes", outFile.length())
                        put("durationMs", wavDurMs)
                        put("audioEncoder", "pcm_s16le")
                        put("actualAudioMime", "audio/raw")
                        put("timeline", activeBuilt.timelinePlan.toJson())
                        beatSyncReport?.let { put("beatSync", it) }
                        savedProjectGuestPath?.let { put("savedProjectPath", it) }
                        if (activeBuilt.warnings.isNotEmpty()) put("warnings", JSONArray(activeBuilt.warnings))
                        measuredLufs?.let { put("measuredInputLufs", (it * 100.0).roundToInt() / 100.0) }
                        appliedLufsGainDb?.let { put("appliedLufsGainDb", (it * 100.0).roundToInt() / 100.0) }
                    }
                    if (measureOutputLoudness && outFile.isFile) {
                        runCatching {
                            val outAudio = MediaAnalyzerEngine.analyzeAudio(appContext, outFile.absolutePath, computeBeats = false)
                            if (outAudio.integratedLufs > AudioDspMath.MIN_DB + 1.0) {
                                result.put("outputLufs", (outAudio.integratedLufs * 100.0).roundToInt() / 100.0)
                                result.put("outputTruePeakDbtp", (outAudio.truePeakDbtp * 100.0).roundToInt() / 100.0)
                                result.put("outputLra", (outAudio.loudnessRangeLu * 100.0).roundToInt() / 100.0)
                            }
                        }
                    }
                    if (saveToGallery) {
                        runCatching {
                            val saved = MediaLibraryEngine.saveToGallery(
                                context = appContext,
                                sourcePath = outFile.absolutePath,
                                displayName = outFile.name,
                                album = album,
                            )
                            result.put("gallery", saved)
                        }.onFailure { err ->
                            result.put("galleryError", err.message ?: "save failed")
                        }
                    }
                    resolvedProject.projectFile?.let { CompositionProjectStore.appendRenderHistory(it, result) }
                    job.complete(result)
                } catch (err: Throwable) {
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    val diag = CompositionProjectStore.classifyThrowable(err)
                    if (!job.isCancelled) job.fail(formatDiagnosticError("WAV 导出失败", err), diag.toJson())
                }
                return@execute
            }

            job.updateProgress(3, "preparing")
            handedOffToTransformer.set(true)

            transformerHandler.post {
                if (job.isCancelled) {
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    return@post
                }

                val built = activeBuilt
                val transformerBuilder = try {
                    buildTransformerBuilder(
                        appContext = appContext,
                        outputSpec = outputSpec,
                        built = built,
                        container = container,
                        effectiveVideoMime = effectiveVideoMime,
                        effectiveAudioMime = effectiveAudioMime,
                        hasTwoPassAudio = needsAutoDuck || ambienceDuckCfg != null || targetNormalizeLufs != null,
                        qualityPlan = finalQualityPlan,
                    )
                } catch (err: Throwable) {
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    val diag = CompositionProjectStore.classifyThrowable(err)
                    job.fail(formatDiagnosticError("Transformer 配置失败", err), diag.toJson())
                    return@post
                }

                val transformer = transformerBuilder
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult,
                            ) {
                                exportFinished.set(true)
                                activeTransformer.set(null)
                                cleanupResources(deleteOutput = false, safeToRecycleBitmaps = true)

                                val safeDurationMs = when {
                                    exportResult.durationMs != C.TIME_UNSET && exportResult.durationMs >= 0L ->
                                        exportResult.durationMs
                                    exportResult.approximateDurationMs != C.TIME_UNSET && exportResult.approximateDurationMs >= 0L ->
                                        exportResult.approximateDurationMs
                                    else -> 0L
                                }
                                val (rotationDegrees, probedVideoMime) = if (!container.isAudioOnly) {
                                    probeOutputRotationAndMime(appContext, outFile)
                                } else {
                                    0 to null
                                }
                                val actualVideoMime = exportResult.videoMimeType ?: probedVideoMime
                                val actualAudioMime = exportResult.audioMimeType
                                val encodedW = exportResult.width
                                val encodedH = exportResult.height
                                val (displayW, displayH) = if (rotationDegrees == 90 || rotationDegrees == 270) {
                                    encodedH to encodedW
                                } else {
                                    encodedW to encodedH
                                }
                                val finalWarnings = ArrayList<String>((preflightWarnings + built.warnings).distinct())
                                val codecFallback = fallbacks.length() > 0 ||
                                    (requestedVideoMime != null && actualVideoMime != null && !actualVideoMime.equals(requestedVideoMime, ignoreCase = true))
                                if (requestedVideoMime != null && actualVideoMime != null && !actualVideoMime.equals(requestedVideoMime, ignoreCase = true)) {
                                    finalWarnings.add(
                                        "请求的视频编码为 $requestedVideoMime，实际编码回退为 $actualVideoMime（详见 fallbacks）。",
                                    )
                                }
                                val result = JSONObject().apply {
                                    put("path", MediaPathResolver.toGuestPath(appContext, outFile))
                                    put("hostPath", outFile.absolutePath)
                                    put("container", container.id)
                                    put("bytes", outFile.length())
                                    put("durationMs", safeDurationMs)
                                    put("width", displayW)
                                    put("height", displayH)
                                    put("actualWidth", displayW)
                                    put("actualHeight", displayH)
                                    put("quality", finalQualityPlan.tier)
                                    put("bitrateReason", finalQualityPlan.bitrateReason)
                                    put("codecFallback", codecFallback)
                                    if (rotationDegrees != 0) {
                                        put("rotationDegrees", rotationDegrees)
                                        put("encodedWidth", encodedW)
                                        put("encodedHeight", encodedH)
                                    }
                                    put("videoFrameCount", exportResult.videoFrameCount)
                                    actualVideoMime?.let {
                                        put("videoMime", it)
                                        put("actualVideoMime", it)
                                    }
                                    actualAudioMime?.let {
                                        put("audioMime", it)
                                        put("actualAudioMime", it)
                                    }
                                    if (exportResult.averageVideoBitrate > 0) {
                                        put("averageVideoBitrate", exportResult.averageVideoBitrate)
                                        put("actualBitrate", exportResult.averageVideoBitrate)
                                    }
                                    if (exportResult.averageAudioBitrate > 0) {
                                        put("averageAudioBitrate", exportResult.averageAudioBitrate)
                                        put("actualAudioBitrate", exportResult.averageAudioBitrate)
                                    }
                                    put("videoConversionProcess", conversionProcessName(exportResult.videoConversionProcess))
                                    put("audioConversionProcess", conversionProcessName(exportResult.audioConversionProcess))
                                    put("isHdrOutput", ColorInfo.isTransferHdr(exportResult.colorInfo))
                                    put("hdrMode", hdrModeName(built.hdrMode))
                                    exportResult.videoEncoderName?.let { put("videoEncoder", it) }
                                    exportResult.audioEncoderName?.let { put("audioEncoder", it) }
                                    measuredLufs?.let { put("measuredInputLufs", (it * 100.0).roundToInt() / 100.0) }
                                    appliedLufsGainDb?.let { put("appliedLufsGainDb", (it * 100.0).roundToInt() / 100.0) }
                                    if (speechRanges.isNotEmpty()) {
                                        put("autoDuckSpeechSegments", speechRanges.size)
                                    }
                                    if (ambienceDuckRanges.isNotEmpty()) {
                                        put("ambienceDuckSegments", ambienceDuckRanges.size)
                                    }
                                    preparedAssetsReport?.let { put("preparedAssets", it.toJson()) }
                                    beatSyncReport?.let { put("beatSync", it) }
                                    savedProjectGuestPath?.let { put("savedProjectPath", it) }
                                    draftScaledFrom?.let { put("draftScaledFrom", it) }
                                    put("targetFps", finalQualityPlan.fps.toDouble())
                                    if (resumeFile != null) {
                                        put("resumedFrom", MediaPathResolver.toGuestPath(appContext, resumeFile))
                                    }
                                    if (fallbacks.length() > 0) {
                                        put("fallbacks", fallbacks)
                                    }
                                    put("timeline", built.timelinePlan.toJson())
                                    if (finalWarnings.isNotEmpty()) {
                                        put("warnings", JSONArray(finalWarnings))
                                    }
                                }

                                val needsPostWork = saveToGallery ||
                                    measureOutputLoudness ||
                                    exportAudioCfg != null ||
                                    sampleFramesCfg != null ||
                                    (resolvedProject.projectFile != null && resolvedProject.isPiDocProject)

                                if (needsPostWork) {
                                    ioExecutor.execute {
                                        if (job.isCancelled) return@execute
                                        MediaPathResolver.withRequestCwd(appContext, capturedRequestCwd) {
                                            if (measureOutputLoudness && outFile.isFile) {
                                                job.updateProgress(96, "measuring_loudness")
                                                runCatching {
                                                    val outAudio = MediaAnalyzerEngine.analyzeAudio(appContext, outFile.absolutePath, computeBeats = false)
                                                    if (outAudio.integratedLufs > AudioDspMath.MIN_DB + 1.0) {
                                                        result.put("outputLufs", (outAudio.integratedLufs * 100.0).roundToInt() / 100.0)
                                                        result.put("outputTruePeakDbtp", (outAudio.truePeakDbtp * 100.0).roundToInt() / 100.0)
                                                        result.put("outputLra", (outAudio.loudnessRangeLu * 100.0).roundToInt() / 100.0)
                                                    }
                                                }.onFailure { err ->
                                                    finalWarnings.add("输出响度测量失败：${err.message}")
                                                }
                                            }
                                            if (exportAudioCfg != null && outFile.isFile && !job.isCancelled) {
                                                job.updateProgress(97, "exporting_audio")
                                                runCatching {
                                                    val stem = exportCompanionAudioStem(appContext, outFile, exportAudioCfg)
                                                    result.put("exportedAudio", stem)
                                                }.onFailure { err ->
                                                    finalWarnings.add("伴随母带音频导出失败：${err.message}")
                                                }
                                            }
                                            if (sampleFramesCfg != null && !container.isAudioOnly && outFile.isFile && !job.isCancelled) {
                                                job.updateProgress(98, "sampling_frames")
                                                runCatching {
                                                    val targetTimes = sampleFramesCfg.timestampsMs.ifEmpty {
                                                        deriveDefaultVerifyTimestamps(
                                                            built.timelinePlan,
                                                            result.optLong("durationMs", built.timelinePlan.totalDurationMs),
                                                        )
                                                    }
                                                    val verified = StudioWorkflowTools.extractSampleAndVerifyFrames(
                                                        context = appContext,
                                                        videoFile = outFile,
                                                        timestampsMs = targetTimes,
                                                        cropSpec = sampleFramesCfg.cropSpec,
                                                        buildStrip = sampleFramesCfg.buildStrip,
                                                        measureLuma = sampleFramesCfg.measureLuma,
                                                        maxWidth = sampleFramesCfg.maxWidth,
                                                        outputDirRaw = sampleFramesCfg.outputDir,
                                                        regionSpec = sampleFramesCfg.regionSpec,
                                                        compareMode = sampleFramesCfg.compareMode,
                                                        nativeRes = sampleFramesCfg.nativeRes,
                                                    )
                                                    val sampledFramesArr = verified.optJSONArray("frames") ?: JSONArray()
                                                    result.put("sampleFrames", sampledFramesArr)
                                                    val verifySummary = JSONObject(verified.toString()).apply { remove("frames") }
                                                    result.put("verifyFrames", verifySummary)
                                                }.onFailure { err ->
                                                    finalWarnings.add("取样帧提取失败：${err.message}")
                                                }
                                            }
                                            if (saveToGallery && !job.isCancelled) {
                                                job.updateProgress(99, "saving_to_gallery")
                                                runCatching {
                                                    val saved = MediaLibraryEngine.saveToGallery(
                                                        context = appContext,
                                                        sourcePath = outFile.absolutePath,
                                                        displayName = outFile.name,
                                                        album = album,
                                                    )
                                                    result.put("gallery", saved)
                                                }.onFailure { err ->
                                                    result.put("galleryError", err.message ?: "save failed")
                                                }
                                            }
                                            if (finalWarnings.isNotEmpty()) {
                                                result.put("warnings", JSONArray(finalWarnings.distinct()))
                                            }
                                            resolvedProject.projectFile?.let {
                                                CompositionProjectStore.appendRenderHistory(it, result)
                                            }
                                        }
                                        job.complete(result)
                                    }
                                } else {
                                    job.complete(result)
                                }
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                activeTransformer.set(null)
                                cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                                val diag = CompositionProjectStore.classifyThrowable(exportException)
                                job.fail(formatDiagnosticError("", exportException), diag.toJson())
                            }

                            override fun onFallbackApplied(
                                composition: Composition,
                                originalTransformationRequest: TransformationRequest,
                                fallbackTransformationRequest: TransformationRequest,
                            ) {
                                val entry = JSONObject().apply {
                                    originalTransformationRequest.videoMimeType?.let { put("originalVideoMime", it) }
                                    fallbackTransformationRequest.videoMimeType?.let { put("fallbackVideoMime", it) }
                                    originalTransformationRequest.audioMimeType?.let { put("originalAudioMime", it) }
                                    fallbackTransformationRequest.audioMimeType?.let { put("fallbackAudioMime", it) }
                                    if (originalTransformationRequest.outputHeight != C.LENGTH_UNSET) {
                                        put("originalOutputHeight", originalTransformationRequest.outputHeight)
                                    }
                                    if (fallbackTransformationRequest.outputHeight != C.LENGTH_UNSET) {
                                        put("fallbackOutputHeight", fallbackTransformationRequest.outputHeight)
                                    }
                                    put("originalHdrMode", originalTransformationRequest.hdrMode)
                                    put("fallbackHdrMode", fallbackTransformationRequest.hdrMode)
                                }
                                fallbacks.put(entry)
                            }
                        },
                    )
                    .build()

                activeTransformer.set(transformer)

                if (job.isCancelled) {
                    activeTransformer.set(null)
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    return@post
                }

                try {
                    job.updateProgress(4, "encoding")
                    if (resumeFile != null && resumeFile.exists() && resumeFile.length() > 0L) {
                        transformer.resume(built.composition, outFile.absolutePath, resumeFile.absolutePath)
                    } else {
                        transformer.start(built.composition, outFile.absolutePath)
                    }
                    val holder = ProgressHolder()
                    val poll = object : Runnable {
                        override fun run() {
                            if (job.isCancelled || job.finishedAtMs != null) return
                            val state = runCatching { transformer.getProgress(holder) }
                                .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                            if (state == Transformer.PROGRESS_STATE_NOT_STARTED) {
                                return
                            }
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                job.updateProgress(holder.progress.coerceAtMost(95), "encoding")
                            }
                            transformerHandler.postDelayed(this, PROGRESS_POLL_INTERVAL_MS)
                        }
                    }
                    activePoll.set(poll)
                    transformerHandler.postDelayed(poll, PROGRESS_POLL_INTERVAL_MS)
                } catch (error: Exception) {
                    activeTransformer.set(null)
                    cleanupResources(deleteOutput = true, safeToRecycleBitmaps = true)
                    val diag = CompositionProjectStore.classifyThrowable(error)
                    job.fail(formatDiagnosticError("Transformer 启动失败", error), diag.toJson())
                }
            }
        }

        return job.toJson().apply {
            put("estimatedDurationMs", initialBuilt.estimatedDurationMs)
            put("width", initialBuilt.outputWidth)
            put("height", initialBuilt.outputHeight)
            put("quality", finalQualityPlan.tier)
            put("bitrateReason", finalQualityPlan.bitrateReason)
            put("portraitEncoding", resolvePortraitEncoding(outputSpec, initialBuilt.outputWidth, initialBuilt.outputHeight, container.isAudioOnly))
            put("hdrMode", hdrModeName(initialBuilt.hdrMode))
            put("timeline", initialBuilt.timelinePlan.toJson())
            beatSyncReport?.let { put("beatSync", it) }
            savedProjectGuestPath?.let { put("savedProjectPath", it) }
            draftScaledFrom?.let { put("draftScaledFrom", it) }
            put("targetFps", finalQualityPlan.fps.toDouble())
            val allInitWarnings = (preflightWarnings + initialBuilt.warnings).distinct()
            if (allInitWarnings.isNotEmpty()) {
                put("warnings", JSONArray(allInitWarnings))
            }
        }
    }

    internal fun buildTransformerBuilder(
        appContext: Context,
        outputSpec: JSONObject,
        built: CompositionBuildResult,
        container: PiMuxerFactory.OutputContainer,
        effectiveVideoMime: String?,
        effectiveAudioMime: String?,
        hasTwoPassAudio: Boolean,
        qualityPlan: StudioWorkflowTools.QualityPlan? = null,
    ): Transformer.Builder {
        val muxerTimeoutMs = outputSpec.optLong("muxerTimeoutMs", 30_000L).coerceIn(10_000L, 120_000L)
        val transformerBuilder = Transformer.Builder(appContext)
            .setLooper(transformerThread.looper)
            .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(container))
            .setMaxDelayBetweenMuxerSamplesMs(muxerTimeoutMs)

        built.imageDecodeMaxDim?.let { maxDim ->
            val bitmapOptions = BitmapFactory.Options().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                }
            }
            val bitmapLoader = DataSourceBitmapLoader.Builder(appContext)
                .setBitmapFactoryOptions(bitmapOptions)
                .setMaximumOutputDimension(maxDim)
                .build()
            transformerBuilder.setAssetLoaderFactory(
                DefaultAssetLoaderFactory(appContext, bitmapLoader),
            )
        }

        if (effectiveVideoMime != null && !container.isAudioOnly) {
            transformerBuilder.setVideoMimeType(effectiveVideoMime)
        }
        if (effectiveAudioMime != null) {
            transformerBuilder.setAudioMimeType(effectiveAudioMime)
        }

        val portraitEncoding = resolvePortraitEncoding(
            outputSpec = outputSpec,
            outputWidth = built.outputWidth,
            outputHeight = built.outputHeight,
            isAudioOnly = container.isAudioOnly,
        )

        val explicitBitrate = outputSpec.optInt("bitrate", 0)
        val bitrateMode = normalizeBitrateMode(outputSpec.optString("bitrateMode"))
        val rawIFrame = outputSpec.optDouble("iFrameIntervalSec", -1.0).toFloat()
        val explicitIFrameSec = if (rawIFrame.isNaN()) -1f else rawIFrame
        val explicitMaxBFrames = outputSpec.optInt("maxBFrames", -1)
        val audioBitrate = outputSpec.optInt("audioBitrate", 0)
        val hasSemanticQuality = (outputSpec.has("quality") && !outputSpec.isNull("quality")) ||
            (outputSpec.has("targetSizeMb") && !outputSpec.isNull("targetSizeMb"))
        val useCodecDbLite = outputSpec.optBoolean("codecDbLite", false)
        val transmuxVideo = !container.isAudioOnly && outputSpec.optBoolean("transmuxVideo", false)

        val explicitPortraitEncoding = outputSpec.has("portraitEncoding") &&
            !outputSpec.isNull("portraitEncoding") &&
            outputSpec.optBoolean("portraitEncoding", false)
        val userRequestedVideoEncoder = !container.isAudioOnly &&
            (explicitBitrate > 0 || bitrateMode != null || explicitIFrameSec > 0f || explicitMaxBFrames >= 0 || hasSemanticQuality)
        val resolvedAudioBitrate = when {
            audioBitrate > 0 -> audioBitrate.coerceIn(32_000, 512_000)
            qualityPlan != null && hasSemanticQuality -> qualityPlan.targetAudioBitrate
            else -> 0
        }
        val hasCustomAudioEncoder = resolvedAudioBitrate > 0
        val canFastTrim = built.canTrimOptimize &&
            container == PiMuxerFactory.OutputContainer.MP4 &&
            effectiveVideoMime == null &&
            effectiveAudioMime == null &&
            !userRequestedVideoEncoder &&
            !hasCustomAudioEncoder &&
            !explicitPortraitEncoding &&
            !hasTwoPassAudio

        val applyDefaultVideoEncoder = !container.isAudioOnly && !transmuxVideo && !canFastTrim
        val hasCustomVideoEncoder = userRequestedVideoEncoder || applyDefaultVideoEncoder
        if (hasCustomVideoEncoder || hasCustomAudioEncoder || useCodecDbLite) {
            val encBuilder = DefaultEncoderFactory.Builder(appContext)
                .setEnableFallback(true)
                .setEnableCodecDbLite(useCodecDbLite)
            if (hasCustomVideoEncoder) {
                val vBuilder = VideoEncoderSettings.Builder()
                val targetBitrate = when {
                    explicitBitrate > 0 -> explicitBitrate.coerceIn(200_000, 100_000_000)
                    qualityPlan != null -> qualityPlan.targetVideoBitrate
                    else -> computeDefaultVideoBitrate(
                        width = built.outputWidth,
                        height = built.outputHeight,
                        fps = outputSpec.optDouble("frameRate", 30.0).toFloat(),
                    )
                }
                vBuilder.setBitrate(targetBitrate)
                val hasTargetSizeMb = outputSpec.has("targetSizeMb") && !outputSpec.isNull("targetSizeMb")
                val effectiveBitrateMode = bitrateMode ?: if (hasTargetSizeMb) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else null
                if (effectiveBitrateMode != null) {
                    vBuilder.setBitrateMode(effectiveBitrateMode)
                }
                val targetIFrame = when {
                    explicitIFrameSec > 0f -> explicitIFrameSec.coerceIn(0.25f, 30f)
                    qualityPlan != null -> qualityPlan.iFrameIntervalSec
                    else -> 2.0f
                }
                vBuilder.setiFrameIntervalSeconds(targetIFrame)
                when {
                    explicitMaxBFrames >= 0 -> vBuilder.setMaxBFrames(explicitMaxBFrames.coerceIn(0, 8))
                    effectiveBitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR -> vBuilder.setMaxBFrames(0)
                    qualityPlan?.maxBFrames != null -> vBuilder.setMaxBFrames(qualityPlan.maxBFrames)
                }
                encBuilder.setRequestedVideoEncoderSettings(vBuilder.build())
            }
            if (hasCustomAudioEncoder) {
                val aSettings = AudioEncoderSettings.Builder()
                    .setBitrate(resolvedAudioBitrate)
                    .build()
                encBuilder.setRequestedAudioEncoderSettings(aSettings)
            }
            transformerBuilder.setEncoderFactory(encBuilder.build())
        }

        transformerBuilder.setAudioMixerFactory(
            DefaultAudioMixer.Factory(
                /* outputSilenceWithNoSources= */ false,
                /* clipFloatOutput= */ false,
                /* useConstantPowerMixingMatrices= */ true,
            ),
        )
        if (!container.isAudioOnly && !canFastTrim) {
            transformerBuilder.setEnsureFileStartsOnVideoFrameEnabled(true)
        }
        if (portraitEncoding && !container.isAudioOnly && !canFastTrim) {
            transformerBuilder.setPortraitEncodingEnabled(true)
        }
        val mp4EditListTrim = outputSpec.optBoolean("mp4EditListTrim", false)
        if (mp4EditListTrim && (canFastTrim || (transmuxVideo && container == PiMuxerFactory.OutputContainer.MP4))) {
            transformerBuilder.experimentalSetMp4EditListTrimEnabled(true)
        } else if (transmuxVideo && container == PiMuxerFactory.OutputContainer.MP4) {
            transformerBuilder.experimentalSetMp4EditListTrimEnabled(true)
        } else if (canFastTrim) {
            transformerBuilder.experimentalSetTrimOptimizationEnabled(true)
        }
        return transformerBuilder
    }

    // ----------------------------------------- Phase 2 Studio Helpers ----

    internal data class AmbienceDuckConfig(
        val db: Double,
        val onTrackIndex: Int,
        val thresholdDb: Double,
        val attackMs: Long,
        val releaseMs: Long,
    )

    internal data class ExportAudioConfig(
        val container: PiMuxerFactory.OutputContainer,
        val format: String,
        val outFile: File,
    )

    internal val KNOWN_TOP_LEVEL_KEYS = setOf(
        "project", "saveProject", "dumpProject", "dumpOnly", "patch", "patchFile",
        "dryRun", "validate", "snapshot", "snapshotMs", "sampleFrames", "verifyFrames",
        "prepareAssets", "beatSync", "safeArea", "safeAreaGuide", "ambienceDuck", "ambienceDuckTo",
        "ambienceGain", "clips", "clipsFile", "primaryLayout", "primaryLayoutFile",
        "videoTracks", "videoTracksFile", "audioTracks", "audioTracksFile",
        "overlays", "overlaysFile", "subtitles", "background", "blurBackground", "blurBackgroundFile",
        "lut", "colorGrade", "colorGradeFile", "shaderPreset", "glsl", "glslFile",
        "chromaKey", "lumaKey", "mask", "audio", "audioFile", "output", "outputFile",
        "inlineImage", "cwd", "metadata", "title", "version", "assets", "renderHistory", "composition",
    )

    internal val KNOWN_OUTPUT_KEYS = setOf(
        "path", "dryRun", "validate", "quality", "targetSizeMb", "exportAudio", "exportAudioPath",
        "container", "width", "height", "layout", "frameRate", "fps", "cfr", "resampling",
        "videoMime", "audioMime", "bitrate", "audioBitrate", "bitrateMode", "iFrameIntervalSec",
        "maxBFrames", "codecDbLite", "hdrMode", "retainUltraHdr", "transmuxVideo", "transmuxAudio",
        "mp4EditListTrim", "portraitEncoding", "resumeFromPath", "previewOnly", "saveToGallery",
        "album", "safeArea", "safeAreaGuide", "snapshot", "snapshotMs", "sampleFrames",
        "verifyFrames", "format",
    )

    internal val KNOWN_COLOR_GRADE_KEYS = setOf(
        "exposure", "contrast", "saturation", "temperature", "tint", "highlights", "shadows",
        "vibrance", "gamma", "fade", "lift", "gain", "acesFilmic", "vignette", "grain",
        "sharpen", "chromaticAberration", "halation", "brightness", "hue", "warmth",
    )

    internal val KNOWN_CLIP_KEYS = setOf(
        "source", "id", "name", "label", "isImage", "freezeAtMs", "startMs", "endMs",
        "trimStartMs", "trimEndMs", "durationMs", "atMs", "timelineStartMs", "gapMs",
        "fit", "scaleMode", "crop", "rotate", "rotation", "scale", "scaleX", "scaleY",
        "flipH", "flipV", "speed", "speedSegments", "maintainPitch", "flattenForSlowMotion",
        "mute", "removeAudio", "removeVideo", "gain", "volume", "ambienceGain",
        "fadeInMs", "fadeOutMs", "fadeCurve", "gainKeyframes", "transition", "transitionOut",
        "motion", "kenBurns", "ramp", "fade", "lut", "colorGrade", "shaderPreset", "glsl",
        "chromaKey", "lumaKey", "mask", "blur", "blurBackground", "brightness", "contrast",
        "saturation", "lightness", "hue", "rgb", "rgbFilter", "grayscale", "invert", "alpha",
        "audio", "soundscape", "audioSaturation", "eq", "compressor", "limiter", "denoise",
        "reverb", "noiseGate", "deesser", "multibandCompressor", "delay", "stereoWidth",
        "midGainDb", "sideGainDb", "pitch", "sampleRate", "channels", "channelBalance", "pan",
        "skipSilence", "loop", "frameRate", "fps", "layout", "background",
    )

    internal fun collectUnknownParamWarnings(
        spec: JSONObject,
        outputSpec: JSONObject,
        clipsJson: JSONArray,
    ): List<String> = collectUnknownParamWarningsImpl(spec, outputSpec, clipsJson)

    internal data class SampleAndVerifyConfig(
        val timestampsMs: List<Long>,
        val cropSpec: Any?,
        val buildStrip: Boolean,
        val measureLuma: Boolean,
        val maxWidth: Int,
        val outputDir: String?,
        val regionSpec: Any? = null,
        val compareMode: String? = null,
        val nativeRes: Boolean = false,
    )


    internal fun parseAmbienceDuckRaw(raw: Any?): AmbienceDuckConfig? = parseAmbienceDuckRawImpl(raw)


    internal fun resolveExportAudioFormatAndPath(raw: Any?, explicitPath: String?): Pair<String, String?> = resolveExportAudioFormatAndPathImpl(raw, explicitPath)

    internal fun deriveDefaultVerifyTimestamps(
        plan: TransitionTimelinePlanner.TimelinePlan,
        durationMs: Long,
    ): List<Long> = deriveDefaultVerifyTimestampsImpl(plan, durationMs)

    internal fun buildComposition(
        context: Context,
        spec: JSONObject,
        clipsJson: JSONArray,
        outputSpec: JSONObject,
        overlayBitmaps: MutableList<Bitmap>,
        tempFiles: MutableList<File> = ArrayList(),
        forceRemoveVideo: Boolean = false,
        detectedPrimarySpeech: List<AudioDspMath.TimeIntervalMs> = emptyList(),
        ambienceDuckTriggerRanges: List<AudioDspMath.TimeIntervalMs> = emptyList(),
        lufsGainDb: Double? = null,
        lufsTruePeakDb: Double? = null,
        effectiveVideoMime: String? = null,
    ): CompositionBuildResult {
        val warnings = ArrayList<String>()
        val explicitOutW = outputSpec.optInt("width", 0)
        val explicitOutH = outputSpec.optInt("height", 0)
        val coverOutputLayout = isCoverOutputLayout(outputSpec)
        val outputLayoutInt = parsePresentationLayout(outputSpec)
        val ambienceGain = resolveAmbienceGain(spec)
        val ambienceDuckCfg = resolveAmbienceDuckConfig(spec)
        val extraVideoTracks = if (forceRemoveVideo) null else spec.optJSONArray("videoTracks")
        val hasValidExtraVideoTrack = extraVideoTracks != null && (0 until extraVideoTracks.length()).any { idx ->
            val t = extraVideoTracks.optJSONObject(idx) ?: return@any false
            val tc = t.optJSONArray("clips")
            (tc != null && tc.length() > 0) || t.optString("source").isNotBlank()
        }

        // Parse optional clip-to-clip transitions (supports `clips[i].transition` or `clips[i-1].transitionOut`) & `atMs`
        val clipTimingInputs = ArrayList<TransitionTimelinePlanner.ClipTimingInput>(clipsJson.length())
        for (i in 0 until clipsJson.length()) {
            val clip = clipsJson.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i] 必须是对象。", stage = "validation"))
            val gapMs = clip.optLong("gapMs", 0L)
            if (gapMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i].gapMs 不能为负数。", stage = "validation"))
            }
            val atMs = if (clip.has("atMs") && !clip.isNull("atMs")) {
                val v = clip.optLong("atMs", -1L)
                if (v < 0L) throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "clips[$i].atMs 不能为负数。", stage = "validation"))
                v
            } else {
                null
            }
            if (i == 0 && !forceRemoveVideo) {
                val ignoredFirst = TransitionTimelinePlanner.parseTransition(clip.opt("transition"), "clips[0].transition")
                if (ignoredFirst != null) {
                    warnings.add("clips[0].transition（${ignoredFirst.type.wire}）已忽略：首片段没有前序片段。")
                }
            }
            if (i == clipsJson.length() - 1 && !forceRemoveVideo) {
                val ignoredLast = TransitionTimelinePlanner.parseTransition(clip.opt("transitionOut"), "clips[$i].transitionOut")
                if (ignoredLast != null) {
                    warnings.add("clips[$i].transitionOut（${ignoredLast.type.wire}）已忽略：末片段没有后续片段。")
                }
            }
            val transSpec = if (i > 0 && !forceRemoveVideo) {
                val prevClip = clipsJson.optJSONObject(i - 1)
                val incomingT = TransitionTimelinePlanner.parseTransition(clip.opt("transition"), "clips[$i].transition")
                val outgoingT = TransitionTimelinePlanner.parseTransition(prevClip?.opt("transitionOut"), "clips[${i - 1}].transitionOut")
                if (incomingT != null && outgoingT != null) {
                    warnings.add(
                        "clips[${i - 1}].transitionOut（${outgoingT.type.wire}）与 clips[$i].transition（${incomingT.type.wire}）同时设置，已优先使用 clips[$i].transition。",
                    )
                }
                val chosen = incomingT ?: outgoingT
                if (chosen != null && gapMs > 0L && atMs == null) {
                    warnings.add("clips[$i] 同时设置了 gapMs=${gapMs}ms 与转场 ${chosen.type.wire}，因存在间隙已忽略该转场。")
                    null
                } else {
                    chosen
                }
            } else {
                null
            }
            val source = clip.optString("source").trim()
            val uri = MediaPathResolver.resolveInputUri(context, source)
            val isImage = isImageSource(context, uri, source, clip) || clip.has("freezeAtMs")
            val speedSegs = parseSpeedSegments(clip.optJSONArray("speedSegments"), "clips[$i]")
            val rawSpeed = clip.optDouble("speed", 1.0).toFloat()
            val speed = if (speedSegs.isEmpty() && !rawSpeed.isNaN() && !rawSpeed.isInfinite() && rawSpeed > 0f) {
                rawSpeed.coerceIn(0.1f, 16f)
            } else {
                1f
            }
            val sMs = if (isImage) 0L else readOptionalMs(clip, "trimStartMs", "clipStartMs", "sourceStartMs", "startMs").coerceAtLeast(0L)
            val eMs = if (isImage) {
                -1L
            } else {
                readOptionalMs(clip, "trimEndMs", "clipEndMs", "sourceEndMs", "endMs").let { explicitEnd ->
                    when {
                        explicitEnd > 0L -> explicitEnd
                        clip.has("durationMs") && !clip.isNull("durationMs") -> sMs + clip.optLong("durationMs", 0L)
                        else -> -1L
                    }
                }
            }
            val estDurMs = if (isImage) {
                clip.optLong("durationMs", DEFAULT_IMAGE_DURATION_MS).coerceAtLeast(100L)
            } else {
                resolveEffectiveDurationMs(context, uri, clip, sMs, eMs, speed, speedSegs).coerceAtLeast(100L)
            }
            val resolvedSrcOut = if (eMs > sMs) eMs else sMs + (estDurMs * speed.toDouble()).toLong()
            clipTimingInputs.add(
                TransitionTimelinePlanner.ClipTimingInput(
                    index = i,
                    durationMs = estDurMs,
                    gapMs = gapMs,
                    incomingTransition = transSpec,
                    srcInMs = sMs,
                    srcOutMs = resolvedSrcOut,
                    atMs = atMs,
                    motionVelocity = estimateClipMotionVelocity(clip),
                ),
            )
        }
        val timelinePlan = TransitionTimelinePlanner.plan(clipTimingInputs)
        warnings.addAll(timelinePlan.warnings)

        val hasMultiTrackVideoCompositor =
            !forceRemoveVideo && (spec.optJSONObject("primaryLayout") != null || hasValidExtraVideoTrack || timelinePlan.usesDualLane)
        val firstRawSource = clipsJson.optJSONObject(0)?.optString("source")?.trim().orEmpty()
        val firstRawUri = firstRawSource.takeIf { it.isNotEmpty() }?.let {
            runCatching { MediaPathResolver.resolveInputUri(context, it) }.getOrNull()
        }
        val explicitTargetOutSize: Size? = if (forceRemoveVideo) {
            null
        } else {
            when {
                explicitOutW > 0 && explicitOutH > 0 -> Size(roundToEven(explicitOutW), roundToEven(explicitOutH))
                explicitOutW > 0 || explicitOutH > 0 -> firstRawUri?.let {
                    resolveTargetOutputSize(
                        context = context,
                        outputSpec = outputSpec,
                        firstClipUri = it,
                        fallbackToSourceSize = false,
                    )
                }
                else -> null
            }
        }
        val globalBlurBg = if (forceRemoveVideo) {
            null
        } else {
            PiGlEffects.parseBlurBackground(spec.opt("blurBackground"), "blurBackground")
        }
        val anyClipBlurBgOrFit = !forceRemoveVideo && (0 until clipsJson.length()).any { idx ->
            val c = clipsJson.optJSONObject(idx) ?: return@any false
            val raw = c.opt("blurBackground")
            val hasFit = c.optString("fit").trim().isNotEmpty()
            (raw != null && raw !== JSONObject.NULL && raw != false) || hasFit
        }
        val clipCanvasTargetSize: Size? = if (forceRemoveVideo) {
            null
        } else {
            explicitTargetOutSize ?: if (hasMultiTrackVideoCompositor || globalBlurBg != null || anyClipBlurBgOrFit) {
                firstRawUri?.let {
                    resolveTargetOutputSize(
                        context = context,
                        outputSpec = outputSpec,
                        firstClipUri = it,
                        fallbackToSourceSize = true,
                    )
                }
            } else {
                null
            }
        }
        val clipPreBlurTargetSize = if (!hasMultiTrackVideoCompositor) explicitTargetOutSize else null

        val primaryClips = ArrayList<Pair<Long, ClipBuildResult>>(clipsJson.length())
        var pendingAudioOnlyGapMs = 0L
        for (i in 0 until clipsJson.length()) {
            val clip = clipsJson.optJSONObject(i)!!
            val slot = timelinePlan.slots[i]
            if (forceRemoveVideo) {
                val rawSrc = clip.optString("source").trim()
                val clipUri = MediaPathResolver.resolveInputUri(context, rawSrc)
                val clipIsImage = isImageSource(context, clipUri, rawSrc, clip) || clip.has("freezeAtMs")
                val clipRemovesAudio = clip.optBoolean("removeAudio", false)
                val clipHasAudio = !clipIsImage && !clipRemovesAudio && probeHasAudioTrack(context, clipUri)
                if (clipIsImage || clipRemovesAudio || !clipHasAudio) {
                    pendingAudioOnlyGapMs += slot.leadingGapMs + slot.durationMs
                    continue
                }
            }
            val transitionVideoEffects = slot.shaderAttachments.map { att ->
                PiGlEffects.TransitionMaskGlEffect(
                    kind = att.kind,
                    startUs = att.windowStartUs,
                    endUs = att.windowEndUs,
                    easing = att.easing,
                    feather = att.feather,
                    isOutgoing = att.isOutgoing,
                    customFragment = att.customFragment,
                    fadeColor = att.fadeColor,
                )
            }
            // Optional ambience bus ducking relative to this clip's timelineStartMs
            val clipAmbienceDuckKfs = if (ambienceDuckCfg != null && ambienceDuckTriggerRanges.isNotEmpty()) {
                AudioMasteringChainBuilder.buildAutoDuckGainKeyframes(
                    speechRanges = ambienceDuckTriggerRanges,
                    duckDb = ambienceDuckCfg.db,
                    attackMs = ambienceDuckCfg.attackMs,
                    releaseMs = ambienceDuckCfg.releaseMs,
                    trackOffsetMs = slot.timelineStartMs,
                ).map { GainKeyframe(it.first, it.second) }
            } else {
                emptyList()
            }
            val builtClip = buildClip(
                context = context,
                clip = clip,
                applyTransform = true,
                label = "clips[$i]",
                trackedBitmaps = overlayBitmaps,
                trackedTempFiles = tempFiles,
                preBlurTargetOutSize = clipPreBlurTargetSize,
                blurFillTargetOutSize = clipCanvasTargetSize,
                globalBlurBg = globalBlurBg,
                forceNormalizeToSize = if (hasMultiTrackVideoCompositor) clipCanvasTargetSize else null,
                outputLayout = outputLayoutInt,
                coverOutputLayout = coverOutputLayout,
                forceRemoveVideo = forceRemoveVideo,
                clipTimelineStartUs = slot.timelineStartMs * 1000L,
                premultiplyAlphaToRgb = !hasMultiTrackVideoCompositor,
                maxDurationMs = slot.trimmedDurationMs,
                extraVideoEffects = transitionVideoEffects,
                extraAudioFadeInMs = slot.audioFadeInMs,
                extraAudioFadeOutMs = slot.audioFadeOutMs,
                forceEqualPowerFade = slot.audioFadeInMs > 0L || slot.audioFadeOutMs > 0L,
                extraAudioGainScale = ambienceGain,
                extraAudioGainKeyframes = clipAmbienceDuckKfs,
            )
            val effectiveLeadingGapMs = slot.leadingGapMs + pendingAudioOnlyGapMs
            pendingAudioOnlyGapMs = 0L
            primaryClips.add(effectiveLeadingGapMs to builtClip)
        }
        val estimatedPrimaryDurationMs = timelinePlan.totalDurationMs
        val gapFps = outputSpec.optInt("frameRate", DEFAULT_IMAGE_FRAME_RATE).coerceIn(1, 120)

        val allRemoveVideo = forceRemoveVideo || primaryClips.all { it.second.removeVideo }
        val allRemoveAudio = primaryClips.all { it.second.removeAudio || it.second.isImage }
        val usesDualLaneVideo = timelinePlan.usesDualLane && !allRemoveVideo

        val allVideoClips = ArrayList<ClipBuildResult>()
        for ((_, clipRes) in primaryClips) {
            if (!clipRes.removeVideo) allVideoClips.add(clipRes)
        }

        // Media3 `DefaultCompositorGlProgram.drawFrame` iterates `size - 1 downTo 0`, so LOWER
        // `inputId` (`Composition.sequences` index) renders ON TOP, and `sequences[0]` drives the
        // master clock (must span the full timeline and must never be looping).
        // Therefore we place ALL video sequences FIRST in top-to-bottom Z-order:
        //   1. `videoTracks[K-1 .. 0]` (PiP / overlays on top, capped/unrolled/padded to timeline)
        //   2. `primary` (Lane 0 then Lane 1 if dual-lane transitions, else single primary sequence)
        //   3. optional transparent backdrop (only when standalone `primaryLayout` needs >= 2 video inputs)
        //   4. `audioTracks` LAST (zero interference with video compositor inputIds).
        val sequences = ArrayList<EditedMediaItemSequence>()
        val trackOverlayMap = LinkedHashMap<Int, (Long) -> OverlaySettings>()
        val hiddenOverlaySettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()

        data class BuiltVideoTrack(
            val sequence: EditedMediaItemSequence,
            val evaluator: (Long) -> OverlaySettings,
            val endMs: Long,
        )
        val builtVideoTracks = ArrayList<BuiltVideoTrack>()
        if (extraVideoTracks != null && !allRemoveVideo) {
            for (i in 0 until extraVideoTracks.length()) {
                val track = extraVideoTracks.optJSONObject(i) ?: continue
                val trackClips = track.optJSONArray("clips")
                val isShorthand = (trackClips == null || trackClips.length() == 0) && track.optString("source").isNotBlank()
                if ((trackClips == null || trackClips.length() == 0) && !isShorthand) continue

                val trackGapMs = readOptionalMs(track, "timelineStartMs", "insertAtMs", "gapMs").let {
                    if (it == -1L) 0L else it
                }
                if (trackGapMs < 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "videoTracks[$i].gapMs 不能为负数。"))
                }
                val isLooping = track.optBoolean("loop", false)
                val extendVideo = track.optBoolean("extendVideo", false)
                val targetTimelineMs = estimatedPrimaryDurationMs.coerceAtLeast(0L)
                if (!extendVideo && targetTimelineMs > 0L && trackGapMs >= targetTimelineMs) {
                    warnings.add("videoTracks[$i] 起点（${trackGapMs}ms）超出主轨总时长（${targetTimelineMs}ms），已自动跳过。")
                    continue
                }

                val seqItems = ArrayList<EditedMediaItem>()
                val activeRangesUs = ArrayList<Pair<Long, Long>>()
                var hasInternalGaps = false
                var trackHasAudio = false
                var cursorMs = 0L

                if (trackGapMs > 0L) {
                    seqItems.add(
                        buildTransparentVideoGapItem(
                            context = context,
                            durationMs = trackGapMs,
                            trackedTempFiles = tempFiles,
                            targetSize = clipCanvasTargetSize,
                            gapFps = gapFps,
                        ),
                    )
                    cursorMs = trackGapMs
                }

                val maxPasses = if (isLooping && targetTimelineMs > 0L) 128 else 1
                var pass = 0
                while (pass < maxPasses) {
                    val passStartCursorMs = cursorMs
                    if (!isShorthand && trackClips != null) {
                        for (j in 0 until trackClips.length()) {
                            val c = trackClips.optJSONObject(j) ?: continue
                            val g = c.optLong("gapMs", 0L)
                            if (g < 0L) {
                                throw DeviceActionException(
                                    DeviceDenial(DeviceDenial.BAD_REQUEST, "videoTracks[$i].clips[$j].gapMs 不能为负数。"),
                                )
                            }
                            if (!extendVideo && targetTimelineMs > 0L && cursorMs >= targetTimelineMs) break
                            if (g > 0L) {
                                val cappedGap = if (!extendVideo && targetTimelineMs > 0L) {
                                    minOf(g, (targetTimelineMs - cursorMs).coerceAtLeast(0L))
                                } else {
                                    g
                                }
                                if (cappedGap > 0L) {
                                    hasInternalGaps = true
                                    seqItems.add(
                                        buildTransparentVideoGapItem(
                                            context = context,
                                            durationMs = cappedGap,
                                            trackedTempFiles = tempFiles,
                                            targetSize = clipCanvasTargetSize,
                                            gapFps = gapFps,
                                        ),
                                    )
                                    cursorMs += cappedGap
                                }
                            }
                            val remainingMs = if ((!extendVideo || isLooping) && targetTimelineMs > 0L) {
                                (targetTimelineMs - cursorMs).coerceAtLeast(0L)
                            } else {
                                null
                            }
                            if (remainingMs != null && remainingMs <= 0L) break
                            val builtTrackClip = buildClip(
                                context = context,
                                clip = c,
                                applyTransform = true,
                                label = "videoTracks[$i].clips[$j]",
                                trackedBitmaps = overlayBitmaps,
                                trackedTempFiles = tempFiles,
                                aspectFitToCanvasSize = clipCanvasTargetSize,
                                clipTimelineStartUs = cursorMs * 1000L,
                                premultiplyAlphaToRgb = false,
                                maxDurationMs = remainingMs,
                            )
                            val durMs = builtTrackClip.estimatedDurationMs.coerceAtLeast(33L)
                            val startUs = cursorMs * 1000L
                            cursorMs += durMs
                            activeRangesUs.add(startUs to (cursorMs * 1000L))
                            seqItems.add(builtTrackClip.item)
                            if (!builtTrackClip.removeAudio && !builtTrackClip.isImage) trackHasAudio = true
                            if (pass == 0 && !builtTrackClip.removeVideo) allVideoClips.add(builtTrackClip)
                        }
                    } else {
                        val remainingMs = if ((!extendVideo || isLooping) && targetTimelineMs > 0L) {
                            (targetTimelineMs - cursorMs).coerceAtLeast(0L)
                        } else {
                            null
                        }
                        if (remainingMs == null || remainingMs > 0L) {
                            val builtTrackClip = buildClip(
                                context = context,
                                clip = track,
                                applyTransform = false,
                                isVideoTrackShorthand = true,
                                label = "videoTracks[$i]",
                                trackedBitmaps = overlayBitmaps,
                                trackedTempFiles = tempFiles,
                                aspectFitToCanvasSize = clipCanvasTargetSize,
                                clipTimelineStartUs = cursorMs * 1000L,
                                premultiplyAlphaToRgb = false,
                                maxDurationMs = remainingMs,
                            )
                            val durMs = builtTrackClip.estimatedDurationMs.coerceAtLeast(33L)
                            val startUs = cursorMs * 1000L
                            cursorMs += durMs
                            activeRangesUs.add(startUs to (cursorMs * 1000L))
                            seqItems.add(builtTrackClip.item)
                            if (!builtTrackClip.removeAudio && !builtTrackClip.isImage) trackHasAudio = true
                            if (pass == 0 && !builtTrackClip.removeVideo) allVideoClips.add(builtTrackClip)
                        }
                    }
                    pass++
                    if (!isLooping || targetTimelineMs <= 0L || cursorMs >= targetTimelineMs || cursorMs <= passStartCursorMs) {
                        break
                    }
                }

                if (activeRangesUs.isEmpty()) continue

                val trailingGapMs = if (targetTimelineMs > 0L && cursorMs < targetTimelineMs) {
                    targetTimelineMs - cursorMs
                } else {
                    0L
                }
                if (trailingGapMs > 0L) {
                    seqItems.add(
                        buildTransparentVideoGapItem(
                            context = context,
                            durationMs = trailingGapMs,
                            trackedTempFiles = tempFiles,
                            targetSize = clipCanvasTargetSize,
                            gapFps = gapFps,
                        ),
                    )
                    cursorMs += trailingGapMs
                }

                val trackTypes = if (trackHasAudio) {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO)
                }
                val trackSeqBuilder = EditedMediaItemSequence.Builder(trackTypes)
                for (item in seqItems) {
                    trackSeqBuilder.addItem(item)
                }

                val baseTrackEval = buildTrackOverlayEvaluator(track, defaultScale = 0.5, label = "videoTracks[$i]")
                val needsGapGating = trackGapMs > 0L || hasInternalGaps || trailingGapMs > 0L
                val gatedTrackEval: (Long) -> OverlaySettings = if (!needsGapGating) {
                    baseTrackEval
                } else {
                    val rangesSnapshot = activeRangesUs.toList()
                    val lastExtendsToEnd = trailingGapMs == 0L
                    { timeUs ->
                        var active = false
                        for (idx in rangesSnapshot.indices) {
                            val (sUs, eUs) = rangesSnapshot[idx]
                            val effectiveEnd = if (lastExtendsToEnd && idx == rangesSnapshot.lastIndex) Long.MAX_VALUE else eUs
                            if (timeUs in sUs..effectiveEnd) {
                                active = true
                                break
                            }
                        }
                        if (active) baseTrackEval(timeUs) else hiddenOverlaySettings
                    }
                }
                builtVideoTracks.add(BuiltVideoTrack(trackSeqBuilder.build(), gatedTrackEval, cursorMs))
            }
        }

        // 1. Add videoTracks in REVERSE order so later videoTracks draw on top of earlier ones,
        //    and ALL videoTracks draw on top of primary!
        for (bt in builtVideoTracks.asReversed()) {
            val inputId = sequences.size
            sequences.add(bt.sequence)
            trackOverlayMap[inputId] = bt.evaluator
        }

        // Optional primaryLayout allows static or keyframed split-screen positioning of primary lane(s).
        val basePrimaryEval = if (!allRemoveVideo) {
            spec.optJSONObject("primaryLayout")?.let { primaryLayout ->
                buildTrackOverlayEvaluator(primaryLayout, defaultScale = 1.0, label = "primaryLayout")
            }
        } else {
            null
        }

        // 2. Add primary sequence(s) below videoTracks.
        //    In dual-lane mode, ALWAYS decouple video sequences (TRACK_TYPE_VIDEO only) from
        //    audio sequences (TRACK_TYPE_AUDIO only with pure addGap silence) to avoid Media3 1.11.1's
        //    SequenceAssetLoader.onOutputFormat() NPE when an audio-enabled sequence starts with an image gap.
        val deferredDualLaneAudioSequences = ArrayList<EditedMediaItemSequence>()
        if (usesDualLaneVideo) {
            val lane0Slots = timelinePlan.slots.filter { it.lane == 0 }
            val lane1Slots = timelinePlan.slots.filter { it.lane == 1 }
            fun appendTransparentGap(builder: EditedMediaItemSequence.Builder, gapMs: Long) {
                if (gapMs <= 0L) return
                builder.addItem(
                    buildTransparentVideoGapItem(
                        context = context,
                        durationMs = gapMs,
                        trackedTempFiles = tempFiles,
                        targetSize = clipCanvasTargetSize,
                        gapFps = gapFps,
                    ),
                )
            }
            fun videoOnlyCopy(built: ClipBuildResult): EditedMediaItem =
                built.item.buildUpon()
                    .setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), built.item.effects.videoEffects))
                    .build()

            fun buildLaneAudioSequence(slots: List<TransitionTimelinePlanner.PlannedClipSlot>): EditedMediaItemSequence? {
                val audioSlots = slots.filter { slot ->
                    val c = primaryClips[slot.clipIndex].second
                    !c.removeAudio && !c.isImage && probeHasAudioTrack(context, c.uri)
                }
                if (audioSlots.isEmpty()) return null
                val audioSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                var cursorMs = 0L
                for (slot in audioSlots) {
                    val gapMs = (slot.timelineStartMs - cursorMs).coerceAtLeast(0L)
                    if (gapMs > 0L) audioSeq.addGap(gapMs * 1000L)
                    val c = primaryClips[slot.clipIndex].second
                    audioSeq.addItem(
                        c.item.buildUpon()
                            .setRemoveVideo(true)
                            .setRemoveAudio(false)
                            .setEffects(Effects(c.item.effects.audioProcessors, emptyList()))
                            .build(),
                    )
                    cursorMs = slot.timelineEndMs
                }
                return audioSeq.build()
            }

            val seq0 = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            for (slot in lane0Slots) {
                appendTransparentGap(seq0, slot.leadingGapMs)
                seq0.addItem(videoOnlyCopy(primaryClips[slot.clipIndex].second))
            }
            // Pad Lane 0 to totalDurationMs so Media3's master clock NEVER terminates early
            // and discards the trailing clip on Lane 1!
            appendTransparentGap(seq0, timelinePlan.lane0TrailingGapMs)
            val seq1 = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            for (slot in lane1Slots) {
                appendTransparentGap(seq1, slot.leadingGapMs)
                seq1.addItem(videoOnlyCopy(primaryClips[slot.clipIndex].second))
            }
            appendTransparentGap(seq1, timelinePlan.lane1TrailingGapMs)

            val lane0InputId = sequences.size
            sequences.add(seq0.build())
            val lane1InputId = sequences.size
            sequences.add(seq1.build())
            trackOverlayMap[lane0InputId] = TransitionTimelinePlanner.buildLaneOverlayEvaluator(
                lane = 0,
                windows = timelinePlan.windows,
                slots = timelinePlan.slots,
                baseEvaluator = basePrimaryEval,
            )
            trackOverlayMap[lane1InputId] = TransitionTimelinePlanner.buildLaneOverlayEvaluator(
                lane = 1,
                windows = timelinePlan.windows,
                slots = timelinePlan.slots,
                baseEvaluator = basePrimaryEval,
            )
            buildLaneAudioSequence(lane0Slots)?.let { deferredDualLaneAudioSequences.add(it) }
            buildLaneAudioSequence(lane1Slots)?.let { deferredDualLaneAudioSequences.add(it) }
        } else {
            val primaryTrackTypes = when {
                allRemoveVideo -> setOf(C.TRACK_TYPE_AUDIO)
                allRemoveAudio -> setOf(C.TRACK_TYPE_VIDEO)
                else -> setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
            }
            if (primaryClips.isNotEmpty()) {
                val primarySeqBuilder = EditedMediaItemSequence.Builder(primaryTrackTypes)
                for ((gapMs, builtClip) in primaryClips) {
                    if (gapMs > 0L) {
                        if (!allRemoveVideo) {
                            primarySeqBuilder.addItem(
                                buildTransparentVideoGapItem(
                                    context = context,
                                    durationMs = gapMs,
                                    trackedTempFiles = tempFiles,
                                    targetSize = clipCanvasTargetSize,
                                    gapFps = gapFps,
                                ),
                            )
                        } else {
                            primarySeqBuilder.addGap(gapMs * 1000L)
                        }
                    }
                    primarySeqBuilder.addItem(builtClip.item)
                }
                val primaryInputId = sequences.size
                sequences.add(primarySeqBuilder.build())
                if (basePrimaryEval != null) {
                    trackOverlayMap[primaryInputId] = basePrimaryEval
                    // 3. Standalone primaryLayout without extra videoTracks/transitions needs a
                    //    2nd video sequence so Media3 uses MultipleInputVideoGraph instead of
                    //    SingleInputVideoGraph (which rejects non-DEFAULT VideoCompositorSettings).
                    if (builtVideoTracks.isEmpty() && !allRemoveVideo) {
                        val backdropDurationMs = estimatedPrimaryDurationMs.coerceAtLeast(100L)
                        val backdropSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                            .addItem(
                                buildTransparentVideoGapItem(
                                    context = context,
                                    durationMs = backdropDurationMs,
                                    trackedTempFiles = tempFiles,
                                    targetSize = clipCanvasTargetSize,
                                    gapFps = gapFps,
                                ),
                            )
                            .build()
                        val backdropInputId = sequences.size
                        sequences.add(backdropSeq)
                        trackOverlayMap[backdropInputId] = { hiddenOverlaySettings }
                    }
                }
            }
        }

        // 4. Append decoupled dual-lane primary audio & extra audioTracks LAST so video compositor inputIds stay aligned.
        sequences.addAll(deferredDualLaneAudioSequences)
        var hasExtraAudioTracks = false
        var hasAudioTrackEffects = false
        val audioTracks = spec.optJSONArray("audioTracks")
        if (audioTracks != null) {
            for (i in 0 until audioTracks.length()) {
                val track = audioTracks.optJSONObject(i) ?: continue
                val source = track.optString("source").trim()
                if (source.isEmpty()) continue
                val uri = MediaPathResolver.resolveInputUri(context, source)
                val hasExplicitAudioTrim = (track.has("trimStartMs") && !track.isNull("trimStartMs")) ||
                    (track.has("trimEndMs") && !track.isNull("trimEndMs"))
                val gapMs = if (hasExplicitAudioTrim) {
                    readOptionalMs(track, "timelineStartMs", "insertAtMs", "gapMs", "startMs").let { if (it < -1L) it else if (it == -1L) 0L else it }
                } else {
                    readOptionalMs(track, "timelineStartMs", "insertAtMs", "gapMs").let { if (it < -1L) it else if (it == -1L) 0L else it }
                }
                if (gapMs < 0L) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audioTracks[$i].gapMs/timelineStartMs 不能为负数。", stage = "validation"))
                }
                val isLooping = track.optBoolean("loop", false)
                val extendVideo = track.optBoolean("extendVideo", false)
                val trimToVideo = if (track.has("trimToVideo") && !track.isNull("trimToVideo")) {
                    track.optBoolean("trimToVideo", true)
                } else {
                    !extendVideo
                }
                val timelineEndMs = readOptionalMs(track, "timelineEndMs")
                if (timelineEndMs >= 0L && timelineEndMs <= gapMs) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "audioTracks[$i].timelineEndMs($timelineEndMs) 必须大于起点($gapMs)。", stage = "validation"),
                    )
                }

                // Compute optional max playable duration so BGM tracks do not silently extend the video timeline.
                var maxPlayableMs: Long? = null
                if (timelineEndMs > 0L) {
                    maxPlayableMs = (timelineEndMs - gapMs).coerceAtLeast(0L)
                }
                if (trimToVideo && !allRemoveVideo && estimatedPrimaryDurationMs > 0L) {
                    val videoRemaining = (estimatedPrimaryDurationMs - gapMs).coerceAtLeast(0L)
                    maxPlayableMs = if (maxPlayableMs != null) minOf(maxPlayableMs, videoRemaining) else videoRemaining
                }
                if (!isLooping && maxPlayableMs != null && maxPlayableMs <= 0L) {
                    warnings.add("audioTracks[$i] 起点（${gapMs}ms）超出视频总时长（${estimatedPrimaryDurationMs}ms），已自动跳过。")
                    continue
                }

                val itemBuilder = MediaItem.Builder().setUri(uri)
                val (startMs, rawEndMs) = validateAndApplyClipping(
                    itemBuilder = itemBuilder,
                    obj = track,
                    label = "audioTracks[$i]",
                    rejectForImage = false,
                    allowDurationAsEnd = true,
                    maxClipDurationMs = if (!isLooping) maxPlayableMs else null,
                    onlyExplicitSourceKeys = hasExplicitAudioTrim,
                )
                val effectiveAudioDurMs = run {
                    val clipDur = resolveEffectiveDurationMs(context, uri, track, startMs, rawEndMs, 1f)
                    when {
                        isLooping && maxPlayableMs != null -> maxPlayableMs
                        clipDur > 0L && maxPlayableMs != null -> minOf(clipDur, maxPlayableMs)
                        clipDur > 0L -> clipDur
                        else -> maxPlayableMs ?: -1L
                    }
                }

                // Parse optional autoDuck (broadband GainProcessor keyframes or pro Dynamic EQ mid-carve)
                var autoDuckGainKfs: List<GainKeyframe> = emptyList()
                var dynamicEqDuckProcessor: AudioProcessor? = null
                val rawDuck = track.opt("autoDuck")
                val duckEnabled = when (rawDuck) {
                    is Boolean -> rawDuck
                    is JSONObject -> true
                    is String -> rawDuck.trim().isNotEmpty() && !rawDuck.equals("false", true) && !rawDuck.equals("none", true)
                    else -> false
                }
                if (duckEnabled && detectedPrimarySpeech.isNotEmpty()) {
                    val duckObj = rawDuck as? JSONObject ?: JSONObject()
                    val duckMode = when {
                        rawDuck is String -> rawDuck.trim().lowercase(Locale.US)
                        else -> duckObj.optString("mode", "dynamic_eq").trim().lowercase(Locale.US)
                    }
                    when (duckMode) {
                        "gain", "broadband", "true" -> {
                            val pairs = AudioMasteringChainBuilder.buildAutoDuckGainKeyframes(
                                speechRanges = detectedPrimarySpeech,
                                duckDb = duckObj.optDouble("duckDb", -12.0),
                                attackMs = duckObj.optLong("attackMs", 80L),
                                releaseMs = duckObj.optLong("releaseMs", 320L),
                                trackOffsetMs = gapMs,
                            )
                            autoDuckGainKfs = pairs.map { GainKeyframe(it.first, it.second) }
                        }
                        else -> {
                            dynamicEqDuckProcessor = DynamicEqDuckingAudioProcessor(
                                speechRanges = detectedPrimarySpeech,
                                duckDb = duckObj.optDouble("duckDb", -6.5),
                                centerFreqHz = duckObj.optDouble("centerFreqHz", 1200.0),
                                q = duckObj.optDouble("q", 0.72),
                                attackMs = duckObj.optDouble("attackMs", 40.0),
                                releaseMs = duckObj.optDouble("releaseMs", 280.0),
                                trackOffsetMs = gapMs,
                            )
                        }
                    }
                }

                val audioProcessors = buildAudioProcessors(
                    context = context,
                    uri = uri,
                    spec = track,
                    startMs = startMs,
                    endMs = rawEndMs,
                    speed = 1f,
                    label = "audioTracks[$i]",
                    overrideTotalDurationMs = effectiveAudioDurMs.takeIf { it > 0L },
                    extraGainKeyframes = autoDuckGainKfs,
                    extraMasteringProcessors = listOfNotNull(dynamicEqDuckProcessor),
                )
                if (audioProcessors.isNotEmpty()) hasAudioTrackEffects = true

                val edited = EditedMediaItem.Builder(itemBuilder.build())
                    .setRemoveVideo(true)
                    .setEffects(Effects(audioProcessors, emptyList()))
                    .build()
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                if (gapMs > 0L) seqBuilder.addGap(gapMs * 1000L)
                seqBuilder.addItem(edited)
                if (isLooping) {
                    seqBuilder.setIsLooping(true)
                }
                sequences.add(seqBuilder.build())
                hasExtraAudioTracks = true
            }
        }

        val compositionVideoEffects = ArrayList<Effect>()
        val compositionAudioProcessors = ArrayList<AudioProcessor>()

        val transmuxVideo = !allRemoveVideo && outputSpec.optBoolean("transmuxVideo", false)
        val transmuxAudio = outputSpec.optBoolean("transmuxAudio", false)

        val firstClipUri = allVideoClips.firstOrNull()?.uri
            ?: primaryClips.firstOrNull()?.second?.uri
            ?: MediaPathResolver.resolveInputUri(context, clipsJson.optJSONObject(0)!!.optString("source").trim())
        val isMultiClipVideo = allVideoClips.size > 1 || trackOverlayMap.isNotEmpty()
        val enforceUniformCanvas = isMultiClipVideo && !transmuxVideo && !allRemoveVideo

        val targetOutSize = if (allRemoveVideo) {
            null
        } else {
            resolveTargetOutputSize(
                context = context,
                outputSpec = outputSpec,
                firstClipUri = firstClipUri,
                fallbackToSourceSize = enforceUniformCanvas,
            )
        }

        val overlaysJson = if (allRemoveVideo) null else spec.optJSONArray("overlays")
        val globalSafeAreaRaw = spec.opt("safeArea")?.takeIf { it !== JSONObject.NULL }
            ?: outputSpec.opt("safeArea")?.takeIf { it !== JSONObject.NULL }
        val showSafeAreaGuide = !allRemoveVideo && (spec.optBoolean("safeAreaGuide", false) || outputSpec.optBoolean("safeAreaGuide", false))
        val hasAnySdrOverlay = (overlaysJson != null && overlaysJson.length() > 0) || showSafeAreaGuide

        if (!allRemoveVideo) {
            val resampling = outputSpec.optString("resampling").trim().lowercase()
            if (resampling == "lanczos" && targetOutSize != null && !hasMultiTrackVideoCompositor && globalBlurBg == null) {
                compositionVideoEffects.add(LanczosResample.scaleToFit(targetOutSize.width, targetOutSize.height))
            }
            buildPresentation(
                context = context,
                outputSpec = outputSpec,
                firstClipUri = firstClipUri,
                enforceUniformCanvas = enforceUniformCanvas,
            )?.let { compositionVideoEffects.add(it) }

            val outputFps = outputSpec.optDouble("frameRate", 0.0).toFloat()
            val forceCfr = outputSpec.optBoolean("cfr", false)
            if (forceCfr) {
                val cfrFps = if (!outputFps.isNaN() && outputFps > 0f) outputFps.coerceIn(1f, 120f) else 30f
                compositionVideoEffects.add(CfrFrameRateEffect(cfrFps))
            } else if (!outputFps.isNaN() && outputFps > 0f) {
                compositionVideoEffects.add(SafeFrameDropEffect(outputFps.coerceIn(1f, 120f)))
            }
            spec.optString("lut").trim().takeIf { it.isNotEmpty() }?.let { lutPath ->
                compositionVideoEffects.add(loadColorLutEffect(context, lutPath, overlayBitmaps))
            }
            PiGlEffects.parseCinemaColorGrade(spec.optJSONObject("colorGrade"), "colorGrade")?.let {
                compositionVideoEffects.add(it)
            }
            StudioEffectsEngine.parsePresetConfig(spec.opt("shaderPreset"), "shaderPreset")?.let { presetCfg ->
                compositionVideoEffects.add(StudioEffectsEngine.BlendPresetGlEffect(presetCfg))
            }
            PiGlEffects.parseChromaKey(spec.opt("chromaKey"), "chromaKey", premultiplyRgb = true)?.let {
                compositionVideoEffects.add(it)
            }
            PiGlEffects.parseLumaKey(spec.opt("lumaKey"), "lumaKey", premultiplyRgb = true)?.let {
                compositionVideoEffects.add(it)
            }
            PiGlEffects.parseShapeMask(spec.optJSONObject("mask"), "mask", premultiplyRgb = true)?.let {
                compositionVideoEffects.add(it)
            }
            compositionVideoEffects.addAll(
                buildOverlayEffects(
                    context = context,
                    overlaysJson = overlaysJson,
                    trackedBitmaps = overlayBitmaps,
                    totalDurationMs = estimatedPrimaryDurationMs,
                    targetOutSize = targetOutSize,
                    timelineSlots = timelinePlan.slots,
                    globalSafeAreaRaw = globalSafeAreaRaw,
                    showSafeAreaGuide = showSafeAreaGuide,
                    timeOffsetUs = spec.optLong("__snapshotTimeOffsetMs", 0L).coerceAtLeast(0L) * 1000L,
                    outputFps = if (!outputFps.isNaN() && outputFps > 0f) outputFps else 30f,
                ),
            )
            spec.optJSONObject("glsl")?.let { glsl ->
                compositionVideoEffects.add(parseGlslEffect(glsl, "glsl", baseTimelineUs = 0L))
            }
        }

        // Optional composition-level audio mastering & 2-pass ITU-R BS.1770-5 LUFS normalization.
        spec.optJSONObject("audio")?.let { masterAudio ->
            compositionAudioProcessors.addAll(
                buildAudioProcessors(
                    context = context,
                    uri = firstClipUri,
                    spec = masterAudio,
                    startMs = -1L,
                    endMs = -1L,
                    speed = 1f,
                    label = "audio",
                    overrideTotalDurationMs = estimatedPrimaryDurationMs.takeIf { it > 0L },
                ),
            )
        }
        // Apply 2-pass LUFS makeup gain (or standalone truePeakLimitDb) in 64-bit Double inside
        // LookaheadTruePeakLimiterProcessor so positive gain NEVER hits 16-bit integer wrap-around!
        if (lufsTruePeakDb != null) {
            val effectivePreGainDb = lufsGainDb?.takeIf { abs(it) > 0.05 } ?: 0.0
            compositionAudioProcessors.add(
                LookaheadTruePeakLimiterProcessor(
                    ceilingDb = lufsTruePeakDb,
                    preGainDb = effectivePreGainDb,
                ),
            )
        } else if (lufsGainDb != null && abs(lufsGainDb) > 0.05) {
            compositionAudioProcessors.add(
                LookaheadTruePeakLimiterProcessor(
                    ceilingDb = -1.0,
                    preGainDb = lufsGainDb,
                ),
            )
        }

        val anyClipVideoEffect = primaryClips.any { it.second.hasVideoEffect }
        val anyClipAudioEffect = primaryClips.any { it.second.hasAudioEffect }
        val anyClipSpeedChange = primaryClips.any { it.second.hasSpeedChange }
        val anyClipImage = primaryClips.any { it.second.isImage }

        if (transmuxVideo && (
                anyClipVideoEffect ||
                    anyClipSpeedChange ||
                    anyClipImage ||
                    compositionVideoEffects.isNotEmpty() ||
                    trackOverlayMap.isNotEmpty()
                )
        ) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "transmuxVideo 不能与视频特效、变速、分辨率/帧率调整、叠加层、多视频轨或静态图片同时使用。",
                ),
            )
        }
        if (transmuxAudio && (
                anyClipAudioEffect ||
                    anyClipSpeedChange ||
                    hasExtraAudioTracks ||
                    hasAudioTrackEffects ||
                    compositionAudioProcessors.isNotEmpty() ||
                    timelinePlan.usesDualLane
                )
        ) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "transmuxAudio 不能与音频滤镜、母带处理、变速、转场或多音轨混音同时使用。",
                ),
            )
        }

        if (sequences.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "当前时间线不包含任何可分析或导出的有效音轨。"),
            )
        }
        // Media3 Composition requires at least one non-looping sequence; in forceRemoveVideo=true
        // (2-pass LUFS pre-analysis on silent video + looping BGM), append a non-looping silent anchor.
        if (allRemoveVideo && sequences.all { it.isLooping }) {
            val anchorDurMs = estimatedPrimaryDurationMs.coerceAtLeast(1000L)
            sequences.add(
                EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                    .addGap(anchorDurMs * 1000L)
                    .build(),
            )
        }
        val compBuilder = Composition.Builder(sequences)
        if (trackOverlayMap.isNotEmpty()) {
            val defaultSettings = StaticOverlaySettings.Builder().build()
            compBuilder.setVideoCompositorSettings(
                object : VideoCompositorSettings {
                    override fun getOutputSize(inputSizes: List<Size>): Size =
                        targetOutSize ?: inputSizes.maxByOrNull { it.width * it.height } ?: Size(1080, 1920)
                    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings =
                        trackOverlayMap[inputId]?.invoke(presentationTimeUs) ?: defaultSettings
                },
            )
        }
        if (compositionVideoEffects.isNotEmpty() || compositionAudioProcessors.isNotEmpty()) {
            compBuilder.setEffects(Effects(compositionAudioProcessors, compositionVideoEffects))
        }
        if (transmuxVideo) compBuilder.setTransmuxVideo(true)
        if (transmuxAudio) compBuilder.setTransmuxAudio(true)

        val rawHdrMode = outputSpec.optString("hdrMode").trim()
        val hasMixedHdrAndSdr = if (rawHdrMode.isEmpty() && allVideoClips.size > 1 && !transmuxVideo && !allRemoveVideo) {
            var sawHdr = false
            var sawSdr = false
            for (clipRes in allVideoClips) {
                val probe = probeClipVideoInfo(context, clipRes.uri, clipRes.isImage)
                if (probe.isHdr) sawHdr = true else sawSdr = true
                if (sawHdr && sawSdr) break
            }
            sawHdr && sawSdr
        } else {
            false
        }
        val requestedSdrCodec = effectiveVideoMime == MimeTypes.VIDEO_H264 || effectiveVideoMime == MimeTypes.VIDEO_VP8
        val autoToneMapToSdr = !transmuxVideo && !allRemoveVideo && (
            hasMixedHdrAndSdr ||
                requestedSdrCodec ||
                hasMultiTrackVideoCompositor ||
                hasAnySdrOverlay
            )
        val hdrMode = resolveHdrMode(
            raw = rawHdrMode,
            autoToneMapToSdr = autoToneMapToSdr,
        )
        if (rawHdrMode.lowercase(Locale.US) in setOf("keep", "keep_hdr", "hdr") &&
            (requestedSdrCodec || hasMultiTrackVideoCompositor || hasAnySdrOverlay)
        ) {
            warnings.add(
                "已显式指定 hdrMode=keep_hdr：若输入包含 HDR 素材，H.264 会自动回退为 HEVC，且多轨转场/Canvas 字幕在 HDR 模式下可能不兼容；建议改为 tone_map_opengl 或留空自动处理。",
            )
        }
        compBuilder.setHdrMode(hdrMode)
        val retainUltraHdr = outputSpec.optBoolean("retainUltraHdr", false)
        if (retainUltraHdr) {
            compBuilder.experimentalSetRetainHdrFromUltraHdrImage(true)
        }

        val canTrimOptimize = !allRemoveVideo &&
            primaryClips.size == 1 &&
            primaryClips[0].first == 0L &&
            primaryClips[0].second.hasClipping &&
            !anyClipImage &&
            !anyClipVideoEffect &&
            !anyClipAudioEffect &&
            !anyClipSpeedChange &&
            !hasExtraAudioTracks &&
            trackOverlayMap.isEmpty() &&
            compositionVideoEffects.isEmpty() &&
            compositionAudioProcessors.isEmpty() &&
            hdrMode == Composition.HDR_MODE_KEEP_HDR &&
            !transmuxVideo &&
            !transmuxAudio

        val anyVideoImage = allVideoClips.any { it.isImage }
        val maxImageSourceZoom = allVideoClips
            .asSequence()
            .filter { it.isImage }
            .maxOfOrNull { it.maxSourceZoom }
            ?: 1f
        val imageDecodeMaxDim = if (!hasValidExtraVideoTrack && anyVideoImage && !retainUltraHdr && explicitTargetOutSize != null) {
            computeImageDecodeMaxDimension(
                targetOutWidth = explicitTargetOutSize.width,
                targetOutHeight = explicitTargetOutSize.height,
                maxSourceZoom = maxImageSourceZoom,
                coverOutput = coverOutputLayout,
            )
        } else {
            null
        }

        val finalSize = targetOutSize ?: run {
            val (w, h) = probeMediaDimensions(context, firstClipUri)
            Size(if (w > 0) w else 1080, if (h > 0) h else 1920)
        }

        return CompositionBuildResult(
            composition = compBuilder.build(),
            sequences = sequences,
            compositionAudioProcessors = compositionAudioProcessors,
            canTrimOptimize = canTrimOptimize,
            imageDecodeMaxDim = imageDecodeMaxDim,
            estimatedDurationMs = estimatedPrimaryDurationMs,
            outputWidth = finalSize.width,
            outputHeight = finalSize.height,
            isAudioOnly = allRemoveVideo,
            primarySpeechRanges = detectedPrimarySpeech,
            appliedLufsGainDb = lufsGainDb,
            timelinePlan = timelinePlan,
            warnings = warnings,
            hdrMode = hdrMode,
        )
    }

    internal fun buildClip(
        context: Context,
        clip: JSONObject,
        applyTransform: Boolean,
        label: String,
        trackedBitmaps: MutableList<Bitmap>,
        trackedTempFiles: MutableList<File> = ArrayList(),
        preBlurTargetOutSize: Size? = null,
        blurFillTargetOutSize: Size? = null,
        globalBlurBg: PiGlEffects.BlurBackgroundConfig? = null,
        forceNormalizeToSize: Size? = null,
        aspectFitToCanvasSize: Size? = null,
        outputLayout: Int = Presentation.LAYOUT_SCALE_TO_FIT,
        coverOutputLayout: Boolean = false,
        forceRemoveVideo: Boolean = false,
        clipTimelineStartUs: Long = 0L,
        isVideoTrackShorthand: Boolean = false,
        premultiplyAlphaToRgb: Boolean = true,
        maxDurationMs: Long? = null,
        extraVideoEffects: List<Effect> = emptyList(),
        extraAudioFadeInMs: Long = 0L,
        extraAudioFadeOutMs: Long = 0L,
        forceEqualPowerFade: Boolean = false,
        extraAudioGainScale: Float = 1f,
        extraAudioGainKeyframes: List<GainKeyframe> = emptyList(),
    ): ClipBuildResult {
        val source = clip.optString("source").trim()
        val rawUri = MediaPathResolver.resolveInputUri(context, source)
        val hasFreezeAt = clip.has("freezeAtMs") && !clip.isNull("freezeAtMs")
        val uri: Uri
        val isImage: Boolean
        if (hasFreezeAt && !forceRemoveVideo) {
            val freezeAtMs = clip.optLong("freezeAtMs", 0L).coerceAtLeast(0L)
            val frozenFile = extractFreezeFrameToCache(context, rawUri, freezeAtMs, label, trackedTempFiles)
            uri = Uri.fromFile(frozenFile)
            isImage = true
        } else {
            uri = rawUri
            isImage = isImageSource(context, uri, source, clip)
        }
        val removeAudio = clip.optBoolean("removeAudio", false) || isImage
        val removeVideo = forceRemoveVideo || clip.optBoolean("removeVideo", false)

        if (removeAudio && removeVideo) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 不能同时设置 removeVideo=true 和 removeAudio=true。"),
            )
        }

        val itemBuilder = MediaItem.Builder().setUri(uri)
        val (startMs, endMs) = validateAndApplyClipping(
            itemBuilder = itemBuilder,
            obj = clip,
            label = label,
            rejectForImage = isImage && !isVideoTrackShorthand,
            allowDurationAsEnd = !isImage,
            maxClipDurationMs = if (!isImage) maxDurationMs else null,
            onlyExplicitSourceKeys = isVideoTrackShorthand,
        )
        val hasClipping = startMs >= 0L || endMs > 0L

        val resolvedImageDurationMs = if (isImage) {
            val rawImgDur = clip.optLong("durationMs", -1L).takeIf { it > 0L } ?: DEFAULT_IMAGE_DURATION_MS
            val clamped = if (maxDurationMs != null && maxDurationMs > 0L) minOf(rawImgDur, maxDurationMs) else rawImgDur
            clamped.coerceAtLeast(33L)
        } else {
            -1L
        }
        if (isImage) {
            itemBuilder.setImageDurationMs(resolvedImageDurationMs)
        }

        val videoEffects = ArrayList<Effect>()
        var cropWFrac = 1f
        var cropHFrac = 1f
        var appliedScale = 1f
        var appliedRotation = 0f

        // Crop: [left, right, bottom, top] in NDC (-1..1)
        clip.optJSONArray("crop")?.let { c ->
            if (c.length() != 4) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.crop 必须是长度为 4 的数组 [left, right, bottom, top]。"),
                )
            }
            val left = c.optDouble(0, Double.NaN).toFloat()
            val right = c.optDouble(1, Double.NaN).toFloat()
            val bottom = c.optDouble(2, Double.NaN).toFloat()
            val top = c.optDouble(3, Double.NaN).toFloat()
            if (left.isNaN() || right.isNaN() || bottom.isNaN() || top.isNaN() ||
                left < -1f || right > 1f || left >= right ||
                bottom < -1f || top > 1f || bottom >= top
            ) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "$label.crop 参数无效：需满足 -1 <= left < right <= 1 且 -1 <= bottom < top <= 1。",
                    ),
                )
            }
            cropWFrac = ((right - left) * 0.5f).coerceIn(0.01f, 1f)
            cropHFrac = ((top - bottom) * 0.5f).coerceIn(0.01f, 1f)
            videoEffects.add(Crop(left, right, bottom, top))
        }

        if (applyTransform) {
            val rawRot = clip.optDouble("rotation", 0.0).toFloat()
            val rotation = if (rawRot.isNaN() || rawRot.isInfinite()) 0f else rawRot
            val scale = clip.optDouble("scale", 1.0).toFloat()
            if (scale.isNaN() || scale.isInfinite() || scale == 0f) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.scale 不能为 0 或 NaN（推荐 0.05..4，负值可镜像翻转）。"),
                )
            }
            if (rotation != 0f || scale != 1f) {
                appliedRotation = rotation
                appliedScale = kotlin.math.abs(scale)
                val isQuarterTurnOnly = abs(scale - 1f) < 1e-4f &&
                    abs(rotation % 90f) < 1e-3f &&
                    abs(rotation % 180f) > 1e-3f
                if (isQuarterTurnOnly) {
                    // Exact ±90°/±270° orientation flip: swap output WxH via ScaleAndRotateTransformation.
                    videoEffects.add(
                        ScaleAndRotateTransformation.Builder()
                            .setRotationDegrees(rotation)
                            .build(),
                    )
                } else {
                    // Canvas-preserving scale + aspect-compensated rotation: never undone by downstream Presentation!
                    videoEffects.add(ClipTransformMatrixTransformation(scale, scale, rotation))
                }
            }
            if (clip.has("alpha") && !clip.isNull("alpha")) {
                val rawAlpha = clip.optDouble("alpha", 1.0).toFloat()
                if (!rawAlpha.isNaN() && !rawAlpha.isInfinite()) {
                    val alpha = rawAlpha.coerceIn(0f, 1f)
                    if (alpha < 1f) {
                        videoEffects.add(
                            if (premultiplyAlphaToRgb) {
                                PiGlEffects.PremultiplyAlphaGlEffect(alpha)
                            } else {
                                AlphaScale(alpha)
                            },
                        )
                    }
                }
            }
        }

        if (clip.has("contrast") && !clip.isNull("contrast")) {
            val rawContrast = clip.optDouble("contrast", 0.0).toFloat()
            if (!rawContrast.isNaN() && !rawContrast.isInfinite()) {
                val contrast = rawContrast.coerceIn(-1f, 1f)
                if (contrast != 0f) videoEffects.add(Contrast(contrast))
            }
        }

        if (clip.has("brightness") && !clip.isNull("brightness")) {
            val rawBrightness = clip.optDouble("brightness", 0.0).toFloat()
            if (!rawBrightness.isNaN() && !rawBrightness.isInfinite()) {
                val brightness = rawBrightness.coerceIn(-1f, 1f)
                if (brightness != 0f) videoEffects.add(Brightness(brightness))
            }
        }

        val clipBlurSigma = if (clip.has("blur") && !clip.isNull("blur")) {
            val sigma = clip.optDouble("blur", 0.0).toFloat()
            if (sigma.isNaN() || sigma.isInfinite() || sigma < 0f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.blur sigma 不能为负数或 NaN。"))
            }
            sigma
        } else {
            0f
        }
        val effectiveBlurBg = if (clip.has("blurBackground")) {
            PiGlEffects.parseBlurBackground(clip.opt("blurBackground"), "$label.blurBackground")
        } else {
            globalBlurBg
        }

        val motionObj = clip.optJSONObject("motion") ?: clip.optJSONObject("kenBurns")
        val motionMaxScale = motionObj?.let { m ->
            val fromS = m.optDouble("fromScale", 1.0).toFloat().takeIf { !it.isNaN() && it > 0f } ?: 1f
            val toS = m.optDouble("toScale", fromS.toDouble()).toFloat().takeIf { !it.isNaN() && it > 0f } ?: fromS
            maxOf(fromS, toS, 1f).coerceIn(1f, 4f)
        } ?: 1f

        if (clipBlurSigma > 0f && preBlurTargetOutSize != null) {
            val (srcW, srcH) = probeMediaDimensions(context, uri)
            if (srcW > 0 && srcH > 0) {
                var effW = (srcW * cropWFrac * appliedScale).roundToInt().coerceAtLeast(1)
                var effH = (srcH * cropHFrac * appliedScale).roundToInt().coerceAtLeast(1)
                if (appliedRotation != 0f && !appliedRotation.isNaN()) {
                    val rad = Math.toRadians(appliedRotation.toDouble())
                    val c = abs(cos(rad))
                    val s = abs(sin(rad))
                    val rotW = (effW * c + effH * s).roundToInt().coerceAtLeast(1)
                    val rotH = (effW * s + effH * c).roundToInt().coerceAtLeast(1)
                    effW = rotW
                    effH = rotH
                }
                computePreBlurShortSide(
                    inputWidth = effW,
                    inputHeight = effH,
                    targetOutWidth = preBlurTargetOutSize.width,
                    targetOutHeight = preBlurTargetOutSize.height,
                    coverOutput = coverOutputLayout,
                    postBlurZoom = 1f,
                )?.let { preShort ->
                    videoEffects.add(Presentation.createForShortSide(preShort))
                }
            }
        }

        if (clipBlurSigma > 0f) {
            videoEffects.add(GaussianBlur(clipBlurSigma.coerceAtMost(50f)))
        }

        clip.optJSONObject("rgb")?.let { rgb ->
            val r = (if (rgb.has("r")) rgb.optDouble("r", 1.0) else rgb.optDouble("red", 1.0)).toFloat()
            val g = (if (rgb.has("g")) rgb.optDouble("g", 1.0) else rgb.optDouble("green", 1.0)).toFloat()
            val b = (if (rgb.has("b")) rgb.optDouble("b", 1.0) else rgb.optDouble("blue", 1.0)).toFloat()
            if (r.isNaN() || g.isNaN() || b.isNaN() || r < 0f || g < 0f || b < 0f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.rgb 增益值不能为负数或 NaN。"))
            }
            if (r != 1f || g != 1f || b != 1f) {
                videoEffects.add(
                    RgbAdjustment.Builder()
                        .setRedScale(r.coerceAtMost(4f))
                        .setGreenScale(g.coerceAtMost(4f))
                        .setBlueScale(b.coerceAtMost(4f))
                        .build(),
                )
            }
        }

        // Video HSL: only treat `saturation` as HSL when it is a Number (Boolean/Object means audio mastering saturation!).
        val hasNumericSaturation = clip.has("saturation") && clip.opt("saturation") is Number
        val hasHue = clip.has("hue") && clip.opt("hue") is Number
        val hasLightness = clip.has("lightness") && clip.opt("lightness") is Number
        if (hasHue || hasNumericSaturation || hasLightness) {
            val hueVal = if (hasHue) clip.optDouble("hue", 0.0).toFloat().let { if (it.isNaN() || it.isInfinite()) 0f else it } else 0f
            val satVal = if (hasNumericSaturation) normalizeHslPercent(clip.optDouble("saturation", 0.0).toFloat()) else 0f
            val lightVal = if (hasLightness) normalizeHslPercent(clip.optDouble("lightness", 0.0).toFloat()) else 0f
            if (hueVal != 0f || satVal != 0f || lightVal != 0f) {
                val hsl = HslAdjustment.Builder()
                    .adjustHue(hueVal)
                    .adjustSaturation(satVal)
                    .adjustLightness(lightVal)
                    .build()
                videoEffects.add(hsl)
            }
        }

        if (clip.optBoolean("grayscale", false)) {
            videoEffects.add(RgbFilter.createGrayscaleFilter())
        }
        if (clip.optBoolean("invert", false)) {
            videoEffects.add(RgbFilter.createInvertedFilter())
        }

        clip.optString("lut").trim().takeIf { it.isNotEmpty() }?.let { lutPath ->
            videoEffects.add(loadColorLutEffect(context, lutPath, trackedBitmaps))
        }

        PiGlEffects.parseCinemaColorGrade(clip.optJSONObject("colorGrade"), "$label.colorGrade")?.let {
            videoEffects.add(it)
        }
        StudioEffectsEngine.parsePresetConfig(clip.opt("shaderPreset"), "$label.shaderPreset")?.let { presetCfg ->
            videoEffects.add(StudioEffectsEngine.BlendPresetGlEffect(presetCfg))
        }
        PiGlEffects.parseChromaKey(clip.opt("chromaKey"), "$label.chromaKey", premultiplyRgb = premultiplyAlphaToRgb)?.let {
            videoEffects.add(it)
        }
        PiGlEffects.parseLumaKey(clip.opt("lumaKey"), "$label.lumaKey", premultiplyRgb = premultiplyAlphaToRgb)?.let {
            videoEffects.add(it)
        }
        PiGlEffects.parseShapeMask(clip.optJSONObject("mask"), "$label.mask", premultiplyRgb = premultiplyAlphaToRgb)?.let {
            videoEffects.add(it)
        }

        clip.optJSONObject("glsl")?.let { glsl ->
            videoEffects.add(parseGlslEffect(glsl, "$label.glsl", baseTimelineUs = clipTimelineStartUs))
        }

        // Speed: either piecewise speedSegments[] or constant speed
        val rawSpeedSegments = parseSpeedSegments(clip.optJSONArray("speedSegments"), label)
        val rawSpeed = clip.optDouble("speed", 1.0).toFloat()
        if (clip.has("speed") && !clip.isNull("speed") && (rawSpeed.isNaN() || rawSpeed.isInfinite() || rawSpeed <= 0f)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.speed 必须大于 0（推荐 0.1..16.0）。", stage = "validation"))
        }
        val constantSpeed = if (rawSpeed.isNaN() || rawSpeed.isInfinite()) 1f else rawSpeed
        val hasConstantSpeed = rawSpeedSegments.isEmpty() && constantSpeed > 0f && constantSpeed != 1f
        val effectiveSpeed = if (hasConstantSpeed) constantSpeed.coerceIn(0.1f, 16f) else 1f

        val rawClipDurMs = if (isImage) {
            resolvedImageDurationMs
        } else {
            when {
                endMs > 0L -> (endMs - startMs.coerceAtLeast(0L)).coerceAtLeast(0L)
                clip.optLong("durationMs", -1L) > 0L -> clip.optLong("durationMs", -1L)
                else -> {
                    val probed = probeMediaDurationMs(context, uri)
                    if (probed > 0L) (probed - startMs.coerceAtLeast(0L)).coerceAtLeast(0L) else -1L
                }
            }
        }
        val normalizedSpeedSegments = if (!isImage && rawSpeedSegments.isNotEmpty()) {
            normalizeSpeedSegmentsForClip(
                segments = rawSpeedSegments,
                clipStartMs = startMs.coerceAtLeast(0L),
                clipRawDurationMs = rawClipDurMs,
            )
        } else {
            rawSpeedSegments
        }
        val hasSpeedChange = normalizedSpeedSegments.isNotEmpty() || hasConstantSpeed

        val estDurMs = if (isImage) {
            resolvedImageDurationMs
        } else {
            resolveEffectiveDurationMs(context, uri, clip, startMs, endMs, effectiveSpeed, normalizedSpeedSegments).coerceAtLeast(0L)
        }

        // Official Media3 fused RgbMatrix time-varying ramps (brightness/contrast/saturation/exposure/alpha)
        // + custom-color dip fades (`clip.fade: { in, out, color, curve }`) AND SeparableConvolution blur ramp!
        if (!removeVideo) {
            val parsedRamps = StudioEffectsEngine.parseClipRampsAndFade(clip, label)
            parsedRamps.colorConfig?.let { rampCfg ->
                videoEffects.add(
                    StudioEffectsEngine.RampedRgbMatrixEffect(
                        config = rampCfg,
                        clipTimelineStartUs = clipTimelineStartUs,
                        clipDurationMs = estDurMs.coerceAtLeast(100L),
                    ),
                )
            }
            parsedRamps.blurRamp?.let { blurRamp ->
                videoEffects.add(
                    StudioEffectsEngine.RampedBlurEffect(
                        ramp = blurRamp,
                        clipTimelineStartUs = clipTimelineStartUs,
                        clipDurationMs = estDurMs.coerceAtLeast(100L),
                    ),
                )
            }
        }

        motionObj?.let { mObj ->
            val motionSpec = parseClipMotionSpec(mObj, defaultDurationMs = estDurMs, label = "$label.motion")
            videoEffects.add(MotionMatrixTransformation(motionSpec, timelineStartUs = clipTimelineStartUs))
        }

        // Explicit per-clip `fit: "fill" | "blur_pad" | "letterbox" | "fit_width"` OR aspect-aware
        // blurred background fill OR per-clip canvas normalization BEFORE DefaultVideoCompositor.
        if (!removeVideo) {
            val rawFitObj = clip.optJSONObject("fit")
            val explicitFit = (rawFitObj?.optString("mode") ?: clip.optString("fit")).trim().lowercase(Locale.US)
            val focusArr = rawFitObj?.optJSONArray("focus")
            val focusX = focusArr?.optDouble(0, 0.5)?.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 1.0)
            val focusY = focusArr?.optDouble(1, 0.5)?.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(0.0, 1.0)
            val canvasTarget = blurFillTargetOutSize ?: forceNormalizeToSize ?: aspectFitToCanvasSize
            when {
                explicitFit == "blur_pad" && canvasTarget != null -> {
                    val padCfg = effectiveBlurBg ?: PiGlEffects.BlurBackgroundConfig()
                    videoEffects.add(
                        PiGlEffects.AspectBlurFillGlEffect(
                            targetWidth = canvasTarget.width,
                            targetHeight = canvasTarget.height,
                            cfg = padCfg,
                        ),
                    )
                }
                explicitFit == "fill" && canvasTarget != null -> {
                    val focalCrop = if (focusX != null && focusY != null) {
                        val probe = probeClipVideoInfo(context, uri, isImage)
                        if (probe.width > 0 && probe.height > 0) {
                            computeFocalFillCrop(
                                srcW = probe.width,
                                srcH = probe.height,
                                dstW = canvasTarget.width,
                                dstH = canvasTarget.height,
                                focusX = focusX,
                                focusY = focusY,
                            )
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                    if (focalCrop != null) {
                        videoEffects.add(focalCrop)
                        videoEffects.add(
                            Presentation.createForWidthAndHeight(
                                canvasTarget.width,
                                canvasTarget.height,
                                Presentation.LAYOUT_SCALE_TO_FIT,
                            ),
                        )
                    } else {
                        videoEffects.add(
                            Presentation.createForWidthAndHeight(
                                canvasTarget.width,
                                canvasTarget.height,
                                Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP,
                            ),
                        )
                    }
                }
                explicitFit == "letterbox" && canvasTarget != null -> {
                    videoEffects.add(
                        Presentation.createForWidthAndHeight(
                            canvasTarget.width,
                            canvasTarget.height,
                            Presentation.LAYOUT_SCALE_TO_FIT,
                        ),
                    )
                }
                explicitFit == "fit_width" && canvasTarget != null -> {
                    videoEffects.add(
                        StudioEffectsEngine.AspectFitWidthGlEffect(
                            targetWidth = canvasTarget.width,
                            targetHeight = canvasTarget.height,
                        ),
                    )
                }
                explicitFit.isNotEmpty() && explicitFit !in setOf("fill", "blur_pad", "letterbox", "fit_width") -> {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.BAD_REQUEST,
                            "$label.fit 不支持：'$explicitFit'（支持 fill / blur_pad / letterbox / fit_width）。",
                            stage = "validation",
                        ),
                    )
                }
                effectiveBlurBg != null && blurFillTargetOutSize != null -> {
                    videoEffects.add(
                        PiGlEffects.AspectBlurFillGlEffect(
                            targetWidth = blurFillTargetOutSize.width,
                            targetHeight = blurFillTargetOutSize.height,
                            cfg = effectiveBlurBg,
                        ),
                    )
                }
                forceNormalizeToSize != null -> {
                    videoEffects.add(
                        Presentation.createForWidthAndHeight(
                            forceNormalizeToSize.width,
                            forceNormalizeToSize.height,
                            outputLayout,
                        ),
                    )
                }
                aspectFitToCanvasSize != null -> {
                    val (srcW, srcH) = probeMediaDimensions(context, uri)
                    val fitSize = computeAspectFitSize(
                        srcW = (srcW * cropWFrac).roundToInt().coerceAtLeast(1),
                        srcH = (srcH * cropHFrac).roundToInt().coerceAtLeast(1),
                        targetW = aspectFitToCanvasSize.width,
                        targetH = aspectFitToCanvasSize.height,
                    )
                    videoEffects.add(
                        Presentation.createForWidthAndHeight(
                            fitSize.width,
                            fitSize.height,
                            Presentation.LAYOUT_SCALE_TO_FIT,
                        ),
                    )
                }
            }
        }

        val audioProcessors = if (removeAudio) {
            ArrayList()
        } else {
            buildAudioProcessors(
                context = context,
                uri = uri,
                spec = clip,
                startMs = startMs,
                endMs = endMs,
                speed = effectiveSpeed,
                label = label,
                overrideTotalDurationMs = estDurMs.takeIf { it > 0L },
                extraFadeInMs = extraAudioFadeInMs,
                extraFadeOutMs = extraAudioFadeOutMs,
                forceEqualPowerFade = forceEqualPowerFade,
                extraGainKeyframes = extraAudioGainKeyframes,
                extraGainScale = extraAudioGainScale,
                useExplicitAudioFadeKeysOnly = isVideoTrackShorthand,
            )
        }

        val clipVideoFps = clip.optDouble("frameRate", 0.0).toFloat()
        if (!isImage && !clipVideoFps.isNaN() && clipVideoFps > 0f) {
            videoEffects.add(SafeFrameDropEffect(clipVideoFps.coerceIn(1f, 120f)))
        }
        if (extraVideoEffects.isNotEmpty()) {
            videoEffects.addAll(extraVideoEffects)
        }

        val editedBuilder = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveAudio(removeAudio)
            .setRemoveVideo(removeVideo)
            .setFlattenForSlowMotion(clip.optBoolean("flattenForSlowMotion", false))
            .setEffects(Effects(audioProcessors, videoEffects))

        if (hasSpeedChange) {
            val maintainPitch = clip.optBoolean("maintainPitch", true)
            val provider: SpeedProvider = if (normalizedSpeedSegments.isNotEmpty()) {
                PiecewiseSpeedProvider(normalizedSpeedSegments)
            } else {
                object : SpeedProvider {
                    override fun getSpeed(timeUs: Long): Float = effectiveSpeed
                    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
                }
            }
            editedBuilder.setSpeed(SpeedParameters(provider, maintainPitch))
        }

        val frameRate = clip.optInt("frameRate", -1)
        if (isImage) {
            val targetFps = if (frameRate > 0) frameRate.coerceIn(1, 120) else DEFAULT_IMAGE_FRAME_RATE
            editedBuilder.setFrameRate(targetFps)
        }

        val cropZoom = maxOf(1f / cropWFrac, 1f / cropHFrac)
        val maxSourceZoom = (cropZoom * appliedScale.coerceAtLeast(1f) * motionMaxScale).coerceIn(1f, 4f)

        return ClipBuildResult(
            item = editedBuilder.build(),
            uri = uri,
            isImage = isImage,
            hasClipping = hasClipping,
            hasVideoEffect = videoEffects.isNotEmpty(),
            hasAudioEffect = audioProcessors.isNotEmpty(),
            hasSpeedChange = hasSpeedChange,
            removeAudio = removeAudio,
            removeVideo = removeVideo,
            estimatedDurationMs = estDurMs,
            maxSourceZoom = maxSourceZoom,
        )
    }

    internal fun extractFreezeFrameToCache(
        context: Context,
        uri: Uri,
        freezeAtMs: Long,
        label: String,
        trackedTempFiles: MutableList<File>,
    ): File {
        val mmr = MediaMetadataRetriever()
        val bmp = try {
            mmr.setDataSource(context, uri)
            mmr.getFrameAtTime(freezeAtMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: mmr.getFrameAtTime(freezeAtMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (err: Throwable) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.freezeAtMs 定格帧提取失败：${err.message}"))
        } finally {
            runCatching { mmr.release() }
        } ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.freezeAtMs 未能提取到有效视频帧。"))

        val outFile = File(context.cacheDir, "pi-freeze-${System.nanoTime()}.png")
        try {
            outFile.outputStream().buffered().use { stream ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            synchronized(trackedTempFiles) { trackedTempFiles.add(outFile) }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }
        return outFile
    }

    /**
     * Replaces Media3's `EditedMediaItemSequence.Builder.addGap()` on multi-track / dual-lane
     * video sequences. Media3's `SequenceAssetLoader.getBlankImageBitmap()` emits a 16x16 **opaque
     * black** (`0xFF000000`) bitmap; in `DefaultVideoCompositor`, `OverlayMatrixProvider` renders
     * that 16x16 bitmap at its native aspect ratio centered at `(W/2, H/2)` whenever a lane
     * boundary overlaps by even 1 frame (VFR / frame-rate rounding), causing a 14-22px solid black
     * square in the exact center of the frame.
     *
     * A cached 16x16 fully transparent ARGB_8888 PNG normalized to [targetSize] and paired with
     * `AlphaScale(0f)` makes any boundary overlap 100% invisible AND prevents `TexturePool`
     * resize thrashing between 16x16 and full canvas resolution.
     */
    internal fun buildTransparentVideoGapItem(
        context: Context,
        durationMs: Long,
        @Suppress("UNUSED_PARAMETER") trackedTempFiles: MutableList<File>? = null,
        targetSize: Size? = null,
        gapFps: Int = DEFAULT_IMAGE_FRAME_RATE,
    ): EditedMediaItem {
        val gapFile = ensureTransparentGapPng(context)
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(gapFile))
            .setImageDurationMs(durationMs.coerceAtLeast(1L))
            .build()
        val gapEffects = ArrayList<Effect>(2)
        if (targetSize != null && targetSize.width > 0 && targetSize.height > 0) {
            gapEffects.add(
                Presentation.createForWidthAndHeight(
                    targetSize.width,
                    targetSize.height,
                    Presentation.LAYOUT_SCALE_TO_FIT,
                ),
            )
        }
        gapEffects.add(AlphaScale(0f))
        return EditedMediaItem.Builder(mediaItem)
            .setRemoveAudio(true)
            .setFrameRate(gapFps.coerceIn(1, 120))
            .setEffects(Effects(emptyList(), gapEffects))
            .build()
    }

    internal fun ensureTransparentGapPng(context: Context): File {
        val target = File(context.cacheDir, "pi-transparent-gap-16.png")
        if (target.isFile && target.length() > 32L) return target
        synchronized(this) {
            if (target.isFile && target.length() > 32L) return target
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val tmp = File(context.cacheDir, "pi-transparent-gap-16-${System.nanoTime()}.tmp")
            try {
                bmp.eraseColor(Color.TRANSPARENT)
                tmp.outputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } finally {
                bmp.recycle()
                if (tmp.exists() && tmp != target) tmp.delete()
            }
            return target
        }
    }

    /**
     * Builds official Media3 audio processors:
     *  - `SilenceSkippingAudioProcessor`, `SonicAudioProcessor`, `ChannelMixingAudioProcessor`
     *  - 32-bit float internal bus (`Pcm16ToFloatAudioProcessor` -> mastering chain -> `GainProcessor`
     *    -> final `LookaheadTruePeakLimiterProcessor` -> official `ToInt16PcmAudioProcessor`) so
     *    positive gain/EQ boosts preserve +24 dB headroom and NEVER trigger 16-bit integer wrap-around.
     */
    internal fun buildAudioProcessors(
        context: Context,
        uri: Uri,
        spec: JSONObject,
        startMs: Long,
        endMs: Long,
        speed: Float,
        label: String,
        overrideTotalDurationMs: Long? = null,
        extraFadeInMs: Long = 0L,
        extraFadeOutMs: Long = 0L,
        forceEqualPowerFade: Boolean = false,
        extraGainKeyframes: List<GainKeyframe> = emptyList(),
        extraMasteringProcessors: List<AudioProcessor> = emptyList(),
        extraGainScale: Float = 1f,
        useExplicitAudioFadeKeysOnly: Boolean = false,
    ): ArrayList<AudioProcessor> {
        val processors = ArrayList<AudioProcessor>()

        if (spec.optBoolean("skipSilence", false)) {
            val silenceProcessor = SilenceSkippingAudioProcessor().apply { setEnabled(true) }
            processors.add(silenceProcessor)
        }

        val hasPitch = spec.has("pitch")
        val pitch = if (hasPitch) spec.optDouble("pitch", 1.0).toFloat() else 1f
        if (hasPitch && (pitch.isNaN() || pitch <= 0f)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.pitch 必须大于 0（推荐 0.25..4.0）。"))
        }
        val hasSampleRate = spec.has("sampleRate")
        val sampleRate = if (hasSampleRate) spec.optInt("sampleRate", -1) else -1
        if (hasSampleRate && sampleRate !in 8_000..192_000) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.sampleRate 需在 8000..192000 Hz 范围内。"))
        }
        if ((hasPitch && abs(pitch - 1f) > 1e-4f) || sampleRate > 0) {
            val sonic = SonicAudioProcessor()
            if (hasPitch && abs(pitch - 1f) > 1e-4f) {
                sonic.setPitch(pitch.coerceIn(0.25f, 4f))
            }
            if (sampleRate > 0) {
                sonic.setOutputSampleRateHz(sampleRate)
            }
            processors.add(sonic)
        }

        val channelsMode = spec.optString("channels").trim().lowercase().takeIf { it.isNotEmpty() }
        val hasBalance = spec.has("channelBalance") || spec.has("pan")
        val rawBalance = if (spec.has("channelBalance")) {
            spec.optDouble("channelBalance", 0.0).toFloat()
        } else {
            spec.optDouble("pan", 0.0).toFloat()
        }
        if (hasBalance && (rawBalance.isNaN() || rawBalance < -1f || rawBalance > 1f)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.channelBalance 必须在 -1.0..1.0 范围内。"))
        }
        if (channelsMode != null || (hasBalance && abs(rawBalance) > 1e-4f)) {
            val matrices = buildChannelMixingMatrices(
                channelsMode = channelsMode,
                balance = if (hasBalance) rawBalance else null,
                label = label,
            )
            if (matrices.isNotEmpty()) {
                val mixer = ChannelMixingAudioProcessor()
                for (matrix in matrices) {
                    mixer.putChannelMixingMatrix(matrix)
                }
                processors.add(mixer)
            }
        }

        // Split mastering chain so final brickwall True-Peak limiter ALWAYS runs AFTER GainProcessor!
        val (preGainMastering, postGainLimiters) = AudioMasteringChainBuilder.buildSplitFromSpec(spec, label)

        val safeExtraScale = if (extraGainScale.isNaN() || extraGainScale.isInfinite()) 1f else extraGainScale.coerceIn(0f, 4f)
        val hasDirectGain = spec.has("gain") && !spec.isNull("gain")
        val hasClipAmbienceGain = label != "audio" && spec.has("ambienceGain") && !spec.isNull("ambienceGain")
        val hasGain = hasDirectGain || hasClipAmbienceGain || abs(safeExtraScale - 1f) > 1e-4f
        val rawBaseGain = when {
            hasDirectGain -> spec.optDouble("gain", 1.0).toFloat()
            hasClipAmbienceGain -> spec.optDouble("ambienceGain", 1.0).toFloat()
            else -> 1f
        }
        val baseGain = ((if (rawBaseGain.isNaN() || rawBaseGain.isInfinite()) 1f else rawBaseGain.coerceIn(0f, 4f)) * safeExtraScale)
            .coerceIn(0f, 4f)
        val specFadeInMs = if (useExplicitAudioFadeKeysOnly) {
            spec.optLong("audioFadeInMs", 0L).coerceAtLeast(0L)
        } else {
            val explicit = spec.optLong("audioFadeInMs", 0L).coerceAtLeast(0L)
            if (explicit > 0L) explicit else spec.optLong("fadeInMs", 0L).coerceAtLeast(0L)
        }
        val specFadeOutMs = if (useExplicitAudioFadeKeysOnly) {
            spec.optLong("audioFadeOutMs", 0L).coerceAtLeast(0L)
        } else {
            val explicit = spec.optLong("audioFadeOutMs", 0L).coerceAtLeast(0L)
            if (explicit > 0L) explicit else spec.optLong("fadeOutMs", 0L).coerceAtLeast(0L)
        }
        val fadeInMs = maxOf(specFadeInMs, extraFadeInMs)
        val fadeOutMs = maxOf(specFadeOutMs, extraFadeOutMs)
        val equalPower = forceEqualPowerFade ||
            spec.optString("fadeCurve").trim().lowercase() in setOf("equal_power", "log", "smooth")
        val explicitKeyframes = parseGainKeyframes(spec.optJSONArray("gainKeyframes"), label)
        val keyframes = if (explicitKeyframes.isNotEmpty()) explicitKeyframes else extraGainKeyframes

        var gainProcessor: GainProcessor? = null
        var hasGainBoost = baseGain > 1.0001f || keyframes.any { it.gain * baseGain > 1.0001f }

        if (keyframes.isNotEmpty()) {
            val totalDurMs = if (fadeOutMs > 0L) {
                overrideTotalDurationMs ?: resolveEffectiveDurationMs(context, uri, spec, startMs, endMs, speed)
            } else {
                -1L
            }
            gainProcessor = GainProcessor(
                KeyframedGainProvider(
                    baseGain = baseGain,
                    fadeInUs = fadeInMs * 1000L,
                    fadeOutUs = fadeOutMs * 1000L,
                    totalDurationUs = if (totalDurMs > 0L) totalDurMs * 1000L else -1L,
                    equalPower = equalPower,
                    keyframes = keyframes,
                ),
            )
        } else if ((hasGain && abs(baseGain - 1f) > 1e-4f) || fadeInMs > 0L || fadeOutMs > 0L) {
            val resolvedTotalDurMs = if (fadeOutMs > 0L) {
                overrideTotalDurationMs ?: resolveEffectiveDurationMs(context, uri, spec, startMs, endMs, speed)
            } else {
                0L
            }
            if (fadeInMs > 0L && fadeOutMs > 0L && resolvedTotalDurMs > 0L && (fadeInMs + fadeOutMs) > resolvedTotalDurMs) {
                gainProcessor = GainProcessor(
                    KeyframedGainProvider(
                        baseGain = baseGain,
                        fadeInUs = fadeInMs * 1000L,
                        fadeOutUs = fadeOutMs * 1000L,
                        totalDurationUs = resolvedTotalDurMs * 1000L,
                        equalPower = equalPower,
                        keyframes = emptyList(),
                    ),
                )
            } else {
            val builder = DefaultGainProvider.Builder(baseGain)
            if (fadeInMs > 0L) {
                val baseFadeIn = if (equalPower) {
                    DefaultGainProvider.FADE_IN_EQUAL_POWER
                } else {
                    DefaultGainProvider.FADE_IN_LINEAR
                }
                val scaledFadeIn = if (abs(baseGain - 1f) > 1e-4f) {
                    DefaultGainProvider.FadeProvider { idx, dur -> baseGain * baseFadeIn.getGainFactorAt(idx, dur) }
                } else {
                    baseFadeIn
                }
                builder.addFadeAt(0L, fadeInMs * 1000L, scaledFadeIn)
            }
            if (fadeOutMs > 0L) {
                val totalDurMs = overrideTotalDurationMs
                    ?: resolveEffectiveDurationMs(context, uri, spec, startMs, endMs, speed)
                if (totalDurMs > 0L) {
                    val totalUs = totalDurMs * 1000L
                    val effectiveFadeOutUs = (fadeOutMs * 1000L).coerceAtMost(totalUs)
                    val fadeOutStartUs = (totalUs - effectiveFadeOutUs).coerceAtLeast(0L)
                    if (effectiveFadeOutUs > 1L) {
                        val baseFadeOut = if (equalPower) {
                            DefaultGainProvider.FADE_OUT_EQUAL_POWER
                        } else {
                            DefaultGainProvider.FADE_OUT_LINEAR
                        }
                        val scaledFadeOut = if (abs(baseGain - 1f) > 1e-4f) {
                            DefaultGainProvider.FadeProvider { idx, dur -> baseGain * baseFadeOut.getGainFactorAt(idx, dur) }
                        } else {
                            baseFadeOut
                        }
                        builder.addFadeAt(fadeOutStartUs, effectiveFadeOutUs, scaledFadeOut)
                    }
                }
            }
            gainProcessor = GainProcessor(builder.build())
            }
        }

        val floatBus = ArrayList<AudioProcessor>().apply {
            addAll(preGainMastering)
            addAll(extraMasteringProcessors)
            gainProcessor?.let { add(it) }
            addAll(postGainLimiters)
        }
        if (floatBus.isNotEmpty()) {
            // Promote to 32-bit float whenever mastering stages or positive GainProcessor boost are present:
            // eliminates mid-chain 16-bit clipping AND avoids Media3 GainProcessor's unclamped 16-bit wrap-around!
            val needsFloatBus = preGainMastering.isNotEmpty() ||
                extraMasteringProcessors.isNotEmpty() ||
                postGainLimiters.isNotEmpty() ||
                hasGainBoost
            if (needsFloatBus) {
                processors.add(Pcm16ToFloatAudioProcessor())
                processors.addAll(floatBus)
                processors.add(ToInt16PcmAudioProcessor())
            } else {
                processors.addAll(floatBus)
            }
        }

        return processors
    }

    internal fun parseGainKeyframes(arr: JSONArray?, label: String): List<GainKeyframe> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<GainKeyframe>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.gainKeyframes[$i] 必须是对象。"))
            val t = obj.optLong("timeMs", -1L)
            if (t < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.gainKeyframes[$i].timeMs 不能小于 0。"))
            }
            val g = obj.optDouble("gain", 1.0).toFloat().let { if (it.isNaN() || it.isInfinite()) 1f else it.coerceIn(0f, 4f) }
            list.add(GainKeyframe(t, g))
        }
        return list.sortedBy { it.timeMs }
    }

    internal fun parseSpeedSegments(arr: JSONArray?, label: String): List<SpeedSegment> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<SpeedSegment>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.speedSegments[$i] 必须是对象。"))
            val startMs = readOptionalMs(obj, "startMs", "fromMs")
            val endMs = readOptionalMs(obj, "endMs", "toMs")
            val spd = obj.optDouble("speed", 1.0).toFloat()
            if (startMs < 0L || endMs <= startMs || spd.isNaN() || spd.isInfinite() || spd <= 0f) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "$label.speedSegments[$i] 无效：需满足 0 <= startMs < endMs 且 speed > 0。",
                    ),
                )
            }
            list.add(SpeedSegment(startMs * 1000L, endMs * 1000L, spd.coerceIn(0.1f, 16f)))
        }
        return list.sortedBy { it.startUs }
    }

    /**
     * Media3's `SpeedChangingMediaSource` subtracts `clipStartUs` before querying [SpeedProvider],
     * so [PiecewiseSpeedProvider] operates in clip-relative `[0, clipRawDurationMs]` coordinates.
     * When a clip is trimmed (`clipStartMs > 0`) and callers supply source-relative `speedSegments`
     * (all overlapping `[clipStartMs, clipStartMs + clipRawDurationMs]` with zero overlap in
     * `[0, clipRawDurationMs]`), automatically shift them into clip-relative space.
     */
    internal fun normalizeSpeedSegmentsForClip(
        segments: List<SpeedSegment>,
        clipStartMs: Long,
        clipRawDurationMs: Long,
    ): List<SpeedSegment> {
        if (segments.isEmpty()) return emptyList()
        val safeStartMs = clipStartMs.coerceAtLeast(0L)
        if (safeStartMs <= 0L || clipRawDurationMs <= 0L) return segments
        val clipDurUs = clipRawDurationMs * 1000L
        val clipStartUs = safeStartMs * 1000L
        val clipEndUs = clipStartUs + clipDurUs
        val overlapsClipRelative = segments.any { it.startUs < clipDurUs && it.endUs > 0L }
        val overlapsSourceRelative = segments.any { it.startUs < clipEndUs && it.endUs > clipStartUs }
        if (overlapsClipRelative || !overlapsSourceRelative) return segments
        return segments.mapNotNull { seg ->
            val shiftedStart = (seg.startUs - clipStartUs).coerceIn(0L, clipDurUs)
            val shiftedEnd = (seg.endUs - clipStartUs).coerceIn(0L, clipDurUs)
            if (shiftedEnd > shiftedStart) SpeedSegment(shiftedStart, shiftedEnd, seg.speed) else null
        }
    }

    /**
     * Normalizes HSL `saturation` / `lightness` values for Media3's `HslAdjustment` (`-100..100`).
     * Supports both fractional `-1.0..1.0` (consistent with `brightness`/`contrast`) and direct
     * percentage `-100..100` (e.g. `0.35 -> 35.0`, `-0.5 -> -50.0`, `35 -> 35.0`).
     */
    internal fun normalizeHslPercent(raw: Float): Float {
        if (raw.isNaN() || raw.isInfinite() || raw == 0f) return 0f
        return if (abs(raw) <= 1.0f) {
            (raw * 100f).coerceIn(-100f, 100f)
        } else {
            raw.coerceIn(-100f, 100f)
        }
    }

    /**
     * Computes the largest even-dimension `(w, h)` preserving `(srcW, srcH)` aspect ratio inside
     * `(targetW, targetH)`, so multi-track `videoTracks` clips enter `DefaultVideoCompositor` at
     * canvas-proportional size (making `scale: 0.5` consistently 50% of the canvas with no bars).
     */
    internal fun computeAspectFitSize(srcW: Int, srcH: Int, targetW: Int, targetH: Int): Size {
        val safeTargetW = roundToEven(targetW)
        val safeTargetH = roundToEven(targetH)
        if (srcW <= 0 || srcH <= 0) return Size(safeTargetW, safeTargetH)
        val srcAspect = srcW.toDouble() / srcH.toDouble()
        val dstAspect = safeTargetW.toDouble() / safeTargetH.toDouble()
        return if (srcAspect >= dstAspect) {
            val h = roundToEven((safeTargetW.toDouble() / srcAspect).roundToInt()).coerceAtMost(safeTargetH)
            Size(safeTargetW, h)
        } else {
            val w = roundToEven((safeTargetH.toDouble() * srcAspect).roundToInt()).coerceAtMost(safeTargetW)
            Size(w, safeTargetH)
        }
    }

    /**
     * Loads a 3D Color LUT from either a standard Adobe `.cube` file or an `N x N^2` HaldCLUT PNG
     * image into Media3's official [SingleColorLut].
     */
    internal fun loadColorLutEffect(
        context: Context,
        rawPath: String,
        trackedBitmaps: MutableList<Bitmap>,
    ): SingleColorLut {
        val file = MediaPathResolver.resolveExistingFile(context, rawPath)
        if (file.extension.equals("cube", ignoreCase = true)) {
            val cube = parseCubeLut(file)
            return SingleColorLut.createFromCube(cube)
        }
        val bmp = MediaPathResolver.decodeBitmap(context, file.absolutePath, maxSide = 4096)
        var handedOff = false
        try {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || w * w != h) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "LUT 图片尺寸必须为 N x N^2（收到 ${w}x$h），或请直接传入标准 .cube 3D LUT 文件。",
                    ),
                )
            }
            val argb = if (bmp.config == Bitmap.Config.ARGB_8888) {
                bmp
            } else {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "LUT 图片转换为 ARGB_8888 失败。"))
            }
            // SingleColorLut.createFromBitmap retains the Bitmap until the GL thread uploads it during
            // Transformer execution; keep it alive in trackedBitmaps and recycle after export completes.
            val lut = SingleColorLut.createFromBitmap(argb)
            synchronized(trackedBitmaps) { trackedBitmaps.add(argb) }
            if (argb !== bmp) {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
            handedOff = true
            return lut
        } finally {
            if (!handedOff) {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }
    }

    internal fun parseCubeLut(file: File): Array<Array<IntArray>> {
        val lines = file.readLines(Charsets.UTF_8)
        var size = -1
        var domainMinR = 0f
        var domainMinG = 0f
        var domainMinB = 0f
        var domainMaxR = 1f
        var domainMaxG = 1f
        var domainMaxB = 1f
        val triples = ArrayList<Int>(33 * 33 * 33)

        for (rawLine in lines) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0].uppercase()) {
                "TITLE", "LUT_1D_SIZE" -> continue
                "LUT_3D_SIZE" -> {
                    size = parts.getOrNull(1)?.toIntOrNull() ?: -1
                    if (size < 2 || size > 65) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "无效的 LUT_3D_SIZE=$size（支持 2..65）。"),
                        )
                    }
                }
                "DOMAIN_MIN" -> {
                    if (parts.size >= 4) {
                        domainMinR = parts[1].toFloatOrNull() ?: 0f
                        domainMinG = parts[2].toFloatOrNull() ?: 0f
                        domainMinB = parts[3].toFloatOrNull() ?: 0f
                    }
                }
                "DOMAIN_MAX" -> {
                    if (parts.size >= 4) {
                        domainMaxR = parts[1].toFloatOrNull() ?: 1f
                        domainMaxG = parts[2].toFloatOrNull() ?: 1f
                        domainMaxB = parts[3].toFloatOrNull() ?: 1f
                    }
                }
                else -> {
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull() ?: continue
                        val g = parts[1].toFloatOrNull() ?: continue
                        val b = parts[2].toFloatOrNull() ?: continue
                        val spanR = (domainMaxR - domainMinR).takeIf { it > 0f } ?: 1f
                        val spanG = (domainMaxG - domainMinG).takeIf { it > 0f } ?: 1f
                        val spanB = (domainMaxB - domainMinB).takeIf { it > 0f } ?: 1f
                        val nr = ((r - domainMinR) / spanR).coerceIn(0f, 1f)
                        val ng = ((g - domainMinG) / spanG).coerceIn(0f, 1f)
                        val nb = ((b - domainMinB) / spanB).coerceIn(0f, 1f)
                        val ri = (nr * 255f).roundToInt().coerceIn(0, 255)
                        val gi = (ng * 255f).roundToInt().coerceIn(0, 255)
                        val bi = (nb * 255f).roundToInt().coerceIn(0, 255)
                        triples.add((0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi)
                    }
                }
            }
        }
        val expected = if (size > 0) size * size * size else -1
        if (size < 2 || triples.size != expected) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    ".cube LUT 解析失败：期望 ${expected.coerceAtLeast(0)} 个采样点（size=$size），实际 ${triples.size} 个。",
                ),
            )
        }
        // Media3 SingleColorLut.createFromCube(lut) indexes lut[r][g][b], while standard
        // Adobe .cube files iterate R fastest, G middle, and B slowest.
        val cube = Array(size) { Array(size) { IntArray(size) } }
        var idx = 0
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    cube[r][g][b] = triples[idx++]
                }
            }
        }
        return cube
    }

    internal fun readOptionalMs(obj: JSONObject, vararg keys: String): Long {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                return obj.optLong(k, -1L)
            }
        }
        return -1L
    }

    internal fun validateAndApplyClipping(
        itemBuilder: MediaItem.Builder,
        obj: JSONObject,
        label: String,
        rejectForImage: Boolean = false,
        allowDurationAsEnd: Boolean = false,
        maxClipDurationMs: Long? = null,
        onlyExplicitSourceKeys: Boolean = false,
    ): Pair<Long, Long> {
        val startKeys = if (onlyExplicitSourceKeys) arrayOf("trimStartMs", "clipStartMs", "sourceStartMs") else arrayOf("trimStartMs", "clipStartMs", "sourceStartMs", "startMs")
        val endKeys = if (onlyExplicitSourceKeys) arrayOf("trimEndMs", "clipEndMs", "sourceEndMs") else arrayOf("trimEndMs", "clipEndMs", "sourceEndMs", "endMs")
        val hasStart = startKeys.any { obj.has(it) && !obj.isNull(it) }
        val hasEnd = endKeys.any { obj.has(it) && !obj.isNull(it) }
        val startMs = if (hasStart) readOptionalMs(obj, *startKeys) else -1L
        val rawEndMs = if (hasEnd) readOptionalMs(obj, *endKeys) else -1L
        val durationMs = if (allowDurationAsEnd && !hasEnd && obj.has("durationMs") && !obj.isNull("durationMs")) {
            obj.optLong("durationMs", -1L)
        } else {
            -1L
        }
        var endMs = when {
            hasEnd -> rawEndMs
            durationMs > 0L -> startMs.coerceAtLeast(0L) + durationMs
            else -> -1L
        }

        if (rejectForImage && (hasStart || hasEnd)) {
            val reason = if (obj.has("freezeAtMs") && !obj.isNull("freezeAtMs")) {
                "$label 使用了 freezeAtMs（已定格为静态帧），不能同时设置 startMs/endMs 裁剪区间；请改用 durationMs 指定定格时长。"
            } else {
                "$label 是静态图片，不能设置 startMs/endMs 裁剪区间；请使用 durationMs 指定展示时长。"
            }
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, reason))
        }
        if (hasStart && startMs < 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.startMs 不能小于 0。"))
        }
        if (hasEnd && endMs <= 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.endMs 必须大于 0。"))
        }
        if (hasStart && hasEnd && endMs <= startMs) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 的裁剪区间无效：endMs($endMs) 必须大于 startMs($startMs)。"),
            )
        }

        if (maxClipDurationMs != null && maxClipDurationMs > 0L) {
            val baseStart = startMs.coerceAtLeast(0L)
            val speedScale = obj.optDouble("speed", 1.0).let { s ->
                if (!s.isNaN() && !s.isInfinite() && s > 0.0) s.coerceIn(0.05, 16.0) else 1.0
            }
            val maxSourceDurMs = (maxClipDurationMs.toDouble() * speedScale).roundToLong().coerceAtLeast(1L)
            val maxSourceEnd = baseStart + maxSourceDurMs
            endMs = if (endMs > 0L) minOf(endMs, maxSourceEnd) else maxSourceEnd
        }

        if (startMs >= 0L || endMs > 0L) {
            val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                if (startMs >= 0L) setStartPositionMs(startMs)
                if (endMs > 0L) setEndPositionMs(endMs)
            }.build()
            itemBuilder.setClippingConfiguration(clipCfg)
        }
        return startMs to endMs
    }

    internal fun resolveTargetOutputSize(
        context: Context,
        outputSpec: JSONObject,
        firstClipUri: Uri,
        fallbackToSourceSize: Boolean = false,
    ): Size? {
        val width = outputSpec.optInt("width", 0)
        val height = outputSpec.optInt("height", 0)
        if (width <= 0 && height <= 0) {
            if (!fallbackToSourceSize) return null
            val (srcW, srcH) = probeMediaDimensions(context, firstClipUri)
            return if (srcW > 0 && srcH > 0) Size(roundToEven(srcW), roundToEven(srcH)) else null
        }
        return when {
            width > 0 && height > 0 -> Size(roundToEven(width), roundToEven(height))
            height > 0 -> {
                val safeH = roundToEven(height)
                val (srcW, srcH) = probeMediaDimensions(context, firstClipUri)
                val computedW = if (srcW > 0 && srcH > 0) {
                    roundToEven(((safeH.toLong() * srcW.toLong()) / srcH.toLong()).toInt())
                } else {
                    roundToEven((safeH * 16) / 9)
                }
                Size(computedW, safeH)
            }
            else -> {
                val safeW = roundToEven(width)
                val (srcW, srcH) = probeMediaDimensions(context, firstClipUri)
                val computedH = if (srcW > 0 && srcH > 0) {
                    roundToEven(((safeW.toLong() * srcH.toLong()) / srcW.toLong()).toInt())
                } else {
                    roundToEven((safeW * 9) / 16)
                }
                Size(safeW, computedH)
            }
        }
    }

    internal fun parsePresentationLayout(outputSpec: JSONObject): Int =
        when (outputSpec.optString("layout").trim().lowercase()) {
            "crop", "scale_to_fit_with_crop" -> Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
            "stretch", "stretch_to_fit" -> Presentation.LAYOUT_STRETCH_TO_FIT
            else -> Presentation.LAYOUT_SCALE_TO_FIT
        }

    internal fun buildPresentation(
        context: Context,
        outputSpec: JSONObject,
        firstClipUri: Uri,
        enforceUniformCanvas: Boolean = false,
    ): Presentation? {
        val width = outputSpec.optInt("width", 0)
        val height = outputSpec.optInt("height", 0)
        if (width <= 0 && height <= 0 && !enforceUniformCanvas) return null
        val layout = parsePresentationLayout(outputSpec)
        return when {
            width > 0 && height > 0 ->
                Presentation.createForWidthAndHeight(roundToEven(width), roundToEven(height), layout)
            enforceUniformCanvas -> {
                val size = resolveTargetOutputSize(
                    context = context,
                    outputSpec = outputSpec,
                    firstClipUri = firstClipUri,
                    fallbackToSourceSize = true,
                ) ?: return null
                Presentation.createForWidthAndHeight(size.width, size.height, layout)
            }
            height > 0 ->
                Presentation.createForHeight(roundToEven(height))
            else -> {
                val size = resolveTargetOutputSize(context, outputSpec, firstClipUri) ?: return null
                Presentation.createForWidthAndHeight(size.width, size.height, layout)
            }
        }
    }

    internal fun probeClipVideoInfo(context: Context, uri: Uri, isImage: Boolean): ClipVideoProbe {
        if (!isImage) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
                val transfer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
                } else {
                    null
                }
                // MediaFormat.COLOR_TRANSFER_ST2084 = 6 (HDR10/PQ), COLOR_TRANSFER_HLG = 7.
                val isHdr = transfer == 6 || transfer == 7
                if (w > 0 && h > 0) {
                    return ClipVideoProbe(width = w, height = h, isHdr = isHdr)
                }
            } catch (_: Exception) {
                // Fall through to dimension probe.
            } finally {
                runCatching { retriever.release() }
            }
        }
        val (w, h) = probeMediaDimensions(context, uri)
        return ClipVideoProbe(width = w, height = h, isHdr = false)
    }

    internal fun roundToEven(value: Int): Int {
        val clamped = value.coerceAtLeast(16)
        return if (clamped % 2 == 0) clamped else clamped + 1
    }

    internal fun isCoverOutputLayout(outputSpec: JSONObject): Boolean =
        outputSpec.optString("layout").trim().lowercase() in setOf(
            "crop",
            "scale_to_fit_with_crop",
            "stretch",
            "stretch_to_fit",
        )

    /**
     * Computes an aspect-preserving short-side target for official [Presentation.createForShortSide]
     * inserted right before [GaussianBlur], so separable blur runs near output resolution instead of
     * raw 12MP/4K input resolution.
     *
     * Returns `null` when the input is already at or below the required resolution (never upscales).
     */
    internal fun computePreBlurShortSide(
        inputWidth: Int,
        inputHeight: Int,
        targetOutWidth: Int,
        targetOutHeight: Int,
        coverOutput: Boolean = false,
        postBlurZoom: Float = 1f,
    ): Int? {
        if (inputWidth <= 0 || inputHeight <= 0 || targetOutWidth <= 0 || targetOutHeight <= 0) return null
        val inShort = minOf(inputWidth, inputHeight)
        val scaleToOut = if (coverOutput) {
            maxOf(
                targetOutWidth.toFloat() / inputWidth.toFloat(),
                targetOutHeight.toFloat() / inputHeight.toFloat(),
            )
        } else {
            minOf(
                targetOutWidth.toFloat() / inputWidth.toFloat(),
                targetOutHeight.toFloat() / inputHeight.toFloat(),
            )
        }
        val zoom = postBlurZoom.coerceIn(1f, 2f)
        val desiredShort = roundToEven((inShort * scaleToOut * zoom).roundToInt())
        return if (inShort > desiredShort + 16) desiredShort else null
    }

    /**
     * Computes the maximum image decode dimension passed to official
     * [DataSourceBitmapLoader.Builder.setMaximumOutputDimension] when composing static photos into
     * an explicitly sized output, preventing Media3's 4096px default from decoding full 12MP–50MP
     * photos for 720p/1080p renders while preserving >=1.25x oversampling headroom.
     *
     * Returns `null` when Media3's default 4096px decode cap is already appropriate.
     */
    internal fun computeImageDecodeMaxDimension(
        targetOutWidth: Int,
        targetOutHeight: Int,
        maxSourceZoom: Float = 1f,
        coverOutput: Boolean = false,
    ): Int? {
        if (targetOutWidth <= 0 || targetOutHeight <= 0) return null
        val outLong = maxOf(targetOutWidth, targetOutHeight).toFloat()
        val outShort = minOf(targetOutWidth, targetOutHeight).toFloat().coerceAtLeast(1f)
        val aspectAllowance = if (coverOutput) (outLong / outShort).coerceIn(1f, 2.5f) else 1f
        val zoom = maxSourceZoom.coerceIn(1f, 4f)
        val desired = roundToEven((outLong * aspectAllowance * zoom * 1.25f).roundToInt()).coerceAtLeast(1280)
        return if (desired < 4096) desired else null
    }

    internal fun probeMediaDimensions(context: Context, uri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (w > 0 && h > 0) {
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                return if (rot == 90 || rot == 270) h to w else w to h
            }
        } catch (_: Exception) {
            // Fall through to image bounds probe.
        } finally {
            runCatching { retriever.release() }
        }

        return runCatching {
            fun open() = if (uri.scheme == "file") {
                File(requireNotNull(uri.path)).inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@runCatching 0 to 0
            val orientation = runCatching {
                open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE,
                -> h to w
                else -> w to h
            }
        }.getOrDefault(0 to 0)
    }

    internal fun resolveEffectiveDurationMs(
        context: Context,
        uri: Uri,
        obj: JSONObject,
        startMs: Long,
        endMs: Long,
        speed: Float,
        speedSegments: List<SpeedSegment> = emptyList(),
    ): Long {
        val explicitDuration = obj.optLong("durationMs", -1L)
        val rawMs = when {
            endMs > 0L -> endMs - startMs.coerceAtLeast(0L)
            explicitDuration > 0L -> explicitDuration
            else -> {
                val probed = probeMediaDurationMs(context, uri)
                if (probed > 0L) (probed - startMs.coerceAtLeast(0L)).coerceAtLeast(0L) else -1L
            }
        }
        if (rawMs <= 0L) return -1L
        if (speedSegments.isNotEmpty()) {
            val normalizedSegs = normalizeSpeedSegmentsForClip(
                segments = speedSegments,
                clipStartMs = startMs.coerceAtLeast(0L),
                clipRawDurationMs = rawMs,
            )
            return computeSpeedSegmentedDurationMs(rawMs, normalizedSegs)
        }
        return if (speed > 0f && speed != 1f) (rawMs / speed).toLong().coerceAtLeast(1L) else rawMs
    }

    internal fun computeSpeedSegmentedDurationMs(rawMs: Long, normalizedSegments: List<SpeedSegment>): Long {
        if (rawMs <= 0L) return -1L
        if (normalizedSegments.isEmpty()) return rawMs
        val totalUs = rawMs * 1000L
        var cursorUs = 0L
        var outUs = 0.0
        for (seg in normalizedSegments) {
            val s = seg.startUs.coerceIn(cursorUs, totalUs)
            val e = seg.endUs.coerceIn(s, totalUs)
            if (s > cursorUs) outUs += (s - cursorUs).toDouble()
            if (e > s) outUs += (e - s).toDouble() / seg.speed.toDouble()
            cursorUs = e
            if (cursorUs >= totalUs) break
        }
        if (totalUs > cursorUs) outUs += (totalUs - cursorUs).toDouble()
        return (outUs / 1000.0).toLong().coerceAtLeast(1L)
    }

    internal fun probeMediaDurationMs(context: Context, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } catch (_: Exception) {
            -1L
        } finally {
            runCatching { retriever.release() }
        }
    }

    internal fun isImageSource(context: Context, uri: Uri, rawSource: String, clip: JSONObject): Boolean {
        if (clip.optBoolean("isImage", false)) return true
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            if (mime != null && mime.startsWith("image/", ignoreCase = true)) return true
        }
        val pathForExt = uri.path ?: rawSource
        val dot = pathForExt.lastIndexOf('.')
        if (dot >= 0 && dot < pathForExt.length - 1) {
            val ext = pathForExt.substring(dot + 1).lowercase()
            if (ext in IMAGE_EXTENSIONS) return true
        }
        return false
    }

    internal fun resolveHdrMode(
        raw: String?,
        autoToneMapToSdr: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Int {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when (clean) {
            "", "auto" -> if (autoToneMapToSdr && sdkInt >= Build.VERSION_CODES.Q) {
                Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            } else {
                Composition.HDR_MODE_KEEP_HDR
            }
            "mediacodec", "tone_map_mediacodec" -> when {
                sdkInt >= Build.VERSION_CODES.S ->
                    Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
                sdkInt >= Build.VERSION_CODES.Q ->
                    Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                else -> Composition.HDR_MODE_KEEP_HDR
            }
            "tone_map_sdr", "sdr", "opengl", "tone_map_opengl" ->
                if (sdkInt >= Build.VERSION_CODES.Q) {
                    Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                } else {
                    Composition.HDR_MODE_KEEP_HDR
                }
            "force_sdr", "interpret_as_sdr", "experimental_force_sdr" ->
                Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR
            "keep", "keep_hdr", "hdr" -> Composition.HDR_MODE_KEEP_HDR
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "output.hdrMode 不支持：'$raw'（支持 auto / keep / keep_hdr / tone_map_sdr / tone_map_opengl / tone_map_mediacodec / force_sdr）。",
                ),
            )
        }
    }

    internal fun loadOptionalTypeface(context: Context, spec: JSONObject, label: String): Typeface? = loadOptionalTypefaceImpl(context, spec, label)

    internal data class ClipMotionKeyframe(
        val timeUs: Long,
        val scale: Float = 1f,
        val tx: Float = 0f,
        val ty: Float = 0f,
        val rotationDeg: Float = 0f,
        val easing: String = "ease_in_out",
    )

    internal data class ClipMotionSpec(
        val fromScale: Float = 1f,
        val toScale: Float = 1f,
        val fromX: Float = 0f,
        val toX: Float = 0f,
        val fromY: Float = 0f,
        val toY: Float = 0f,
        val fromRotation: Float = 0f,
        val toRotation: Float = 0f,
        val durationUs: Long,
        val easing: String = "ease_in_out",
        val keyframes: List<ClipMotionKeyframe> = emptyList(),
    )

    internal data class MotionFrame(
        val scale: Float,
        val tx: Float,
        val ty: Float,
        val rotationDeg: Float,
    )

    internal fun evaluateMotionFraction(presentationTimeUs: Long, durationUs: Long, easing: String): Float = evaluateMotionFractionImpl(presentationTimeUs, durationUs, easing)

    internal fun evaluateMotionParams(presentationTimeUs: Long, spec: ClipMotionSpec): MotionFrame = evaluateMotionParamsImpl(presentationTimeUs, spec)


    internal fun buildChannelMixingMatrices(
        channelsMode: String?,
        balance: Float?,
        label: String = "audio",
    ): List<ChannelMixingMatrix> = buildChannelMixingMatricesImpl(channelsMode, balance, label)

    internal const val MAX_OVERLAYS_PER_EFFECT = 15

    internal fun defaultOverlayMaxWidthPx(targetOutWidth: Int?): Int = defaultOverlayMaxWidthPxImpl(targetOutWidth)

    internal fun defaultSubtitleFontSizePx(targetOutWidth: Int?, targetOutHeight: Int?): Int = defaultSubtitleFontSizePxImpl(targetOutWidth, targetOutHeight)

    internal fun recycleBitmaps(bitmaps: MutableList<Bitmap>) {
        synchronized(bitmaps) {
            for (bmp in bitmaps) {
                runCatching {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            bitmaps.clear()
        }
    }

    internal fun deleteTempFiles(files: MutableList<File>) {
        synchronized(files) {
            for (f in files) {
                runCatching { if (f.exists()) f.delete() }
            }
            files.clear()
        }
    }

    internal data class SubtitleWord(
        val startUs: Long,
        val endUs: Long,
        val text: String,
        val charStart: Int,
        val charEnd: Int,
    )

    internal data class SubtitleCue(
        val startUs: Long,
        val endUs: Long,
        val text: String,
        val words: List<SubtitleWord> = emptyList(),
    )

    internal fun distributeKaraokeWords(text: String, startUs: Long, endUs: Long): List<SubtitleWord> = distributeKaraokeWordsImpl(text, startUs, endUs)

    internal fun decodeSubtitleBytes(bytes: ByteArray): String = decodeSubtitleBytesImpl(bytes)

    internal fun computeSubtitleCanvasHeight(
        maxLayoutHeightPx: Int,
        paddingPx: Int,
        extraStrokePx: Int,
    ): Int = computeSubtitleCanvasHeightImpl(maxLayoutHeightPx, paddingPx, extraStrokePx)

    internal fun parseSubtitleCues(rawText: String): List<SubtitleCue> = parseSubtitleCuesImpl(rawText)

    internal class SubtitleCanvasOverlay(
        private val cues: List<SubtitleCue>,
        private val baseSizePx: Float,
        fgColor: Int,
        strokeColor: Int,
        private val strokeWidth: Float,
        private val bgColor: Int,
        private val cornerRadius: Float,
        private val paddingPx: Int,
        maxWidthPx: Int,
        bold: Boolean,
        italic: Boolean = false,
        shadow: Boolean = false,
        align: String = "center",
        private val letterSpacing: Float = 0f,
        private val lineSpacingMult: Float = 1.15f,
        private val autoShrink: Boolean = true,
        private val maxLines: Int = 2,
        customTypeface: Typeface? = null,
        private val karaokeEnabled: Boolean = false,
        private val highlightColor: Int = Color.rgb(255, 224, 71),
        private val highlightBgColor: Int = Color.TRANSPARENT,
        private val animation: String = "none",
        private val visibleSettings: StaticOverlaySettings,
        private val hiddenSettings: StaticOverlaySettings,
        private val startUs: Long,
        private val endUs: Long,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
        private val keyframes: List<OverlayKeyframe>,
    ) : CanvasOverlay(false) {
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = baseSizePx
            color = fgColor
            if (letterSpacing != 0f) this.letterSpacing = letterSpacing
            if (customTypeface != null) {
                typeface = customTypeface
                isFakeBoldText = bold
            } else {
                typeface = if (bold) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else Typeface.SANS_SERIF
                if (bold) isFakeBoldText = true
            }
            if (italic) textSkewX = -0.22f
            if (shadow) setShadowLayer(6f, 0f, 3f, Color.argb(190, 0, 0, 0))
        }
        private val strokePaint = if (strokeWidth > 0f) {
            TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                this.strokeWidth = this@SubtitleCanvasOverlay.strokeWidth * 2f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = strokeColor
                clearShadowLayer()
            }
        } else {
            null
        }
        private val bgPaint = if (Color.alpha(bgColor) > 0) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = bgColor
            }
        } else {
            null
        }
        private val alignment = when (align.trim().lowercase(Locale.US)) {
            "left", "start" -> Layout.Alignment.ALIGN_NORMAL
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        private val contentMaxW = maxWidthPx.coerceIn(80, 3600)
        private val extraStroke = (strokeWidth * 2f).roundToInt() + 10
        private val canvasW = (contentMaxW + paddingPx * 2 + extraStroke).coerceIn(80, 3840)
        private val fm = textPaint.fontMetrics
        private val lineHeight = ((fm.descent - fm.ascent) * lineSpacingMult.coerceIn(1.0f, 2.5f)).roundToInt().coerceAtLeast(24)
        private val animPadPx = if (animation == "pop" || animation == "slide_up") 24 else 0
        private val canvasH: Int

        private var lastCueIndex = -1
        private var lastActiveWordIndex = -2
        private var cachedTextLayout: StaticLayout? = null
        private var cachedStrokeLayout: StaticLayout? = null
        private var cachedTextWidth = 0f

        private fun buildCueLayout(seq: CharSequence, paint: TextPaint, width: Int): StaticLayout {
            val builder = StaticLayout.Builder.obtain(seq, 0, seq.length, paint, width.coerceIn(32, contentMaxW))
                .setAlignment(alignment)
                .setIncludePad(true)
            RichTextTypography.applyCjkLineBreakConfig(builder, lineSpacingMult)
            return builder.build()
        }

        private fun resolveCueFontSize(cueText: String): Float {
            if (!autoShrink || maxLines <= 0) return baseSizePx
            return RichTextTypography.chooseReadableFontSize(
                requestedSizePx = baseSizePx,
                maxLines = maxLines,
                minSizePx = maxOf(16f, baseSizePx * 0.62f),
            ) { sz ->
                textPaint.textSize = sz
                val measured = cueText.lines().maxOfOrNull { textPaint.measureText(it) } ?: 64f
                val w = kotlin.math.ceil(measured).toInt().coerceIn(32, contentMaxW)
                buildCueLayout(cueText, textPaint, w).lineCount
            }
        }

        init {
            var maxLayoutHeight = lineHeight
            for (cue in cues) {
                if (cue.text.isBlank()) continue
                val fitSize = resolveCueFontSize(cue.text)
                textPaint.textSize = fitSize
                val measured = cue.text.lines().maxOfOrNull { textPaint.measureText(it) } ?: 64f
                val w = kotlin.math.ceil(measured).toInt().coerceIn(32, contentMaxW)
                val layout = buildCueLayout(cue.text, textPaint, w)
                if (layout.height > maxLayoutHeight) {
                    maxLayoutHeight = layout.height
                }
            }
            textPaint.textSize = baseSizePx
            canvasH = (computeSubtitleCanvasHeight(
                maxLayoutHeightPx = maxLayoutHeight,
                paddingPx = paddingPx,
                extraStrokePx = extraStroke,
            ) + animPadPx).coerceIn(64, 1440)
            setCanvasSize(canvasW, canvasH)
        }

        private fun findCueIndex(presentationTimeUs: Long): Int {
            if (lastCueIndex in cues.indices) {
                val cur = cues[lastCueIndex]
                if (presentationTimeUs in cur.startUs..cur.endUs) return lastCueIndex
                val next = lastCueIndex + 1
                if (next in cues.indices && presentationTimeUs in cues[next].startUs..cues[next].endUs) {
                    return next
                }
            }
            for (idx in cues.indices) {
                val c = cues[idx]
                if (presentationTimeUs < c.startUs) break
                if (presentationTimeUs <= c.endUs) return idx
            }
            return -1
        }

        private fun findActiveWordIndex(cue: SubtitleCue, presentationTimeUs: Long): Int {
            if (!karaokeEnabled || cue.words.isEmpty()) return -1
            var active = -1
            for (i in cue.words.indices) {
                val w = cue.words[i]
                if (presentationTimeUs >= w.startUs) active = i else break
            }
            return active
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val idx = findCueIndex(presentationTimeUs)
            if (idx < 0) return
            val cue = cues[idx]
            if (cue.text.isBlank()) return
            val activeWordIdx = findActiveWordIndex(cue, presentationTimeUs)

            if (idx != lastCueIndex || activeWordIdx != lastActiveWordIndex || cachedTextLayout == null) {
                val text = cue.text
                val fitSize = resolveCueFontSize(text)
                textPaint.textSize = fitSize
                strokePaint?.textSize = fitSize
                val measured = text.lines().maxOfOrNull { textPaint.measureText(it) } ?: 64f
                val initialW = kotlin.math.ceil(measured).toInt().coerceIn(32, contentMaxW)

                val styled: CharSequence = if (karaokeEnabled && activeWordIdx in cue.words.indices) {
                    val sp = SpannableString(text)
                    val isFill = animation == "karaoke_fill"
                    if (isFill) {
                        val endChar = cue.words[activeWordIdx].charEnd.coerceIn(0, text.length)
                        if (endChar > 0) {
                            sp.setSpan(ForegroundColorSpan(highlightColor), 0, endChar, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    } else {
                        val aw = cue.words[activeWordIdx]
                        val cs = aw.charStart.coerceIn(0, text.length)
                        val ce = aw.charEnd.coerceIn(cs, text.length)
                        if (ce > cs) {
                            sp.setSpan(ForegroundColorSpan(highlightColor), cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            if (highlightBgColor != Color.TRANSPARENT) {
                                sp.setSpan(BackgroundColorSpan(highlightBgColor), cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                    }
                    sp
                } else {
                    text
                }

                var layout = buildCueLayout(styled, textPaint, initialW)
                var maxLineW = 0f
                for (line in 0 until layout.lineCount) {
                    maxLineW = maxOf(maxLineW, layout.getLineWidth(line))
                }
                val tightW = kotlin.math.ceil(maxLineW).toInt().coerceIn(32, initialW)
                if (tightW < initialW - 4) {
                    layout = buildCueLayout(styled, textPaint, tightW)
                }
                cachedTextLayout = layout
                cachedTextWidth = maxOf(maxLineW, layout.width.toFloat()).coerceAtMost(contentMaxW.toFloat())
                if (idx != lastCueIndex || cachedStrokeLayout == null) {
                    cachedStrokeLayout = strokePaint?.let { sp ->
                        buildCueLayout(text, sp, layout.width)
                    }
                }
                lastCueIndex = idx
                lastActiveWordIndex = activeWordIdx
            }
            val layout = cachedTextLayout ?: return
            val inset = strokeWidth + 5f
            val boxW = (cachedTextWidth + paddingPx * 2f + inset * 2f).coerceAtMost(canvasW.toFloat())
            val maxBoxH = (canvasH - animPadPx).coerceAtLeast(32).toFloat()
            val boxH = (layout.height + paddingPx * 2f + inset * 2f).coerceAtMost(maxBoxH)
            val left = when (alignment) {
                Layout.Alignment.ALIGN_NORMAL -> 0f
                Layout.Alignment.ALIGN_OPPOSITE -> (canvasW - boxW).coerceAtLeast(0f)
                else -> (canvasW - boxW) / 2f
            }
            val top = (canvasH - boxH - animPadPx * 0.5f).coerceAtLeast(0f)
            val boxRect = RectF(left, top, left + boxW, top + boxH)

            // Optional crisp cue entrance animation (first 160ms of each cue)
            val cueElapsedUs = (presentationTimeUs - cue.startUs).coerceAtLeast(0L)
            val animFrac = (cueElapsedUs.toDouble() / 160_000.0).coerceIn(0.0, 1.0)
            canvas.save()
            when (animation) {
                "pop" -> {
                    val s = (0.88 + 0.12 * AudioDspMath.evaluateEasing(animFrac, "spring")).toFloat().coerceIn(0.85f, 1.08f)
                    canvas.scale(s, s, boxRect.centerX(), boxRect.centerY())
                }
                "slide_up" -> {
                    val dy = ((1.0 - AudioDspMath.evaluateEasing(animFrac, "ease_out")) * 16.0).toFloat()
                    canvas.translate(0f, dy)
                }
            }
            val savedAlpha = if (animation == "fade" && animFrac < 1.0) {
                val a = (animFrac * 255.0).roundToInt().coerceIn(0, 255)
                canvas.saveLayerAlpha(boxRect, a)
            } else {
                -1
            }

            if (bgPaint != null) {
                canvas.drawRoundRect(boxRect, cornerRadius, cornerRadius, bgPaint)
            }
            canvas.save()
            canvas.clipRect(boxRect)
            canvas.translate(left + paddingPx + inset, top + paddingPx + inset)
            cachedStrokeLayout?.draw(canvas)
            layout.draw(canvas)
            canvas.restore()

            if (savedAlpha >= 0) canvas.restoreToCount(savedAlpha)
            canvas.restore()
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            evaluateDynamicOverlaySettings(
                presentationTimeUs, visibleSettings, hiddenSettings,
                startUs, endUs, fadeInUs, fadeOutUs, keyframes,
            )
    }

    internal fun parseColorOrDefault(raw: String?, fallback: Int): Int = parseColorOrDefaultImpl(raw, fallback)


    internal fun normalizeVideoMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "keep") return null
        return when (clean) {
            "h264", "avc", "avc1", "video/avc" -> MimeTypes.VIDEO_H264
            "h265", "hevc", "hvc1", "hev1", "video/hevc" -> MimeTypes.VIDEO_H265
            "av1", "av01", "video/av01" -> MimeTypes.VIDEO_AV1
            "vp9", "video/x-vnd.on2.vp9" -> MimeTypes.VIDEO_VP9
            "vp8", "video/x-vnd.on2.vp8" -> MimeTypes.VIDEO_VP8
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "output.videoMime 不支持：'$raw'（支持 auto / keep / h264 / h265 / hevc / av1 / vp9 / vp8）。",
                ),
            )
        }
    }

    internal fun normalizeAudioMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "keep") return null
        return when (clean) {
            "aac", "mp4a", "audio/mp4a-latm" -> MimeTypes.AUDIO_AAC
            "opus", "audio/opus" -> MimeTypes.AUDIO_OPUS
            "vorbis", "audio/vorbis" -> MimeTypes.AUDIO_VORBIS
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "output.audioMime 不支持：'$raw'（支持 auto / keep / aac / opus / vorbis）。",
                ),
            )
        }
    }

    /**
     * Synchronously validates an `audio` mux spec (path existence, clipping, mastering parameters)
     * BEFORE starting a long WebView/AGSL video render so typos fail fast in <1ms.
     */
    internal fun validateAudioMuxSpec(context: Context, audioSpecRaw: Any?) {
        val appContext = context.applicationContext
        val audioObj = when (audioSpecRaw) {
            is String -> JSONObject().put("source", audioSpecRaw)
            is JSONObject -> audioSpecRaw
            else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audio 参数必须是音频路径字符串或配置对象。"))
        }
        val source = audioObj.optString("source").trim().ifEmpty { audioObj.optString("path").trim() }
        if (source.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audio.source 不能为空。"))
        }
        val audioUri = MediaPathResolver.resolveInputUri(appContext, source)
        val itemBuilder = MediaItem.Builder().setUri(audioUri)
        val (aStartMs, aEndMs) = validateAndApplyClipping(itemBuilder, audioObj, "audio")
        buildAudioProcessors(
            context = appContext,
            uri = audioUri,
            spec = audioObj,
            startMs = aStartMs,
            endMs = aEndMs,
            speed = 1f,
            label = "audio",
            overrideTotalDurationMs = null,
        )
    }

    /**
     * Zero-video-reencode Media3 mux pass combining a rendered video-only MP4 (from `web_render` /
     * `shader_render`) with an audio track (`source` + optional `startMs`/`endMs`/`gain`/`fadeInMs`/
     * `fadeOutMs`/`loop`/mastering), trimming audio cleanly to the rendered video's exact duration.
     */
    internal fun muxAudioIntoRenderedVideo(
        context: Context,
        rawVideoFile: File,
        audioSpecRaw: Any?,
        videoDurationMs: Long,
        outFile: File,
        job: MediaJobManager.JobHandle? = null,
    ) {
        val appContext = context.applicationContext
        val audioObj = when (audioSpecRaw) {
            is String -> JSONObject().put("source", audioSpecRaw)
            is JSONObject -> audioSpecRaw
            else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audio 参数必须是音频路径字符串或配置对象。"))
        }
        val source = audioObj.optString("source").trim().ifEmpty { audioObj.optString("path").trim() }
        if (source.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "audio.source 不能为空。"))
        }
        val audioUri = MediaPathResolver.resolveInputUri(appContext, source)
        val audioItemBuilder = MediaItem.Builder().setUri(audioUri)
        val (aStartMs, aEndMs) = validateAndApplyClipping(audioItemBuilder, audioObj, "audio")
        val audioProcs = buildAudioProcessors(
            context = appContext,
            uri = audioUri,
            spec = audioObj,
            startMs = aStartMs,
            endMs = aEndMs,
            speed = 1f,
            label = "audio",
            overrideTotalDurationMs = videoDurationMs.takeIf { it > 0L },
        )
        val videoItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(rawVideoFile)))
            .setRemoveAudio(true)
            .build()
        val videoSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            .addItem(videoItem)
            .build()
        val audioItem = EditedMediaItem.Builder(audioItemBuilder.build())
            .setRemoveVideo(true)
            .setEffects(Effects(audioProcs, emptyList()))
            .build()
        val audioSeqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        val gapMs = audioObj.optLong("gapMs", 0L).coerceAtLeast(0L)
        if (gapMs > 0L) audioSeqBuilder.addGap(gapMs * 1000L)
        audioSeqBuilder.addItem(audioItem)
        if (audioObj.optBoolean("loop", true)) audioSeqBuilder.setIsLooping(true)

        val comp = Composition.Builder(listOf(videoSeq, audioSeqBuilder.build()))
            .setTransmuxVideo(true)
            .build()

        val latch = java.util.concurrent.CountDownLatch(1)
        val errRef = AtomicReference<Throwable?>(null)
        val activeRef = AtomicReference<Transformer?>(null)

        fun cancelMuxTransformer() {
            transformerHandler.post {
                activeRef.getAndSet(null)?.let { runCatching { it.cancel() } }
                latch.countDown()
            }
        }

        job?.setCancelHook { cancelMuxTransformer() }

        transformerHandler.post {
            if (job?.isCancelled == true) {
                latch.countDown()
                return@post
            }
            try {
                if (outFile.exists()) outFile.delete()
                val t = Transformer.Builder(appContext)
                    .setLooper(transformerThread.looper)
                    .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(PiMuxerFactory.OutputContainer.MP4))
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                activeRef.set(null)
                                latch.countDown()
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                activeRef.set(null)
                                errRef.set(exportException)
                                latch.countDown()
                            }
                        },
                    )
                    .build()
                activeRef.set(t)
                if (job?.isCancelled == true) {
                    activeRef.set(null)
                    latch.countDown()
                    return@post
                }
                t.start(comp, outFile.absolutePath)
            } catch (err: Throwable) {
                activeRef.set(null)
                errRef.set(err)
                latch.countDown()
            }
        }
        val ok = latch.await(120L, TimeUnit.SECONDS)
        if (!ok) {
            cancelMuxTransformer()
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "音频合流超时（>120s）。"))
        }
        if (job?.isCancelled == true) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "音频合流已取消。"))
        }
        errRef.get()?.let { err ->
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "音频合流失败：${err.message ?: err::class.java.simpleName}"))
        }
    }

    internal fun normalizeBitrateMode(raw: String?): Int? {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) return null
        return when (clean) {
            "cbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            "vbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            "cq" -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "output.bitrateMode='cq' 不受官方 Media3 VideoEncoderSettings 支持（仅支持 'vbr' 或 'cbr'）。",
                ),
            )
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "output.bitrateMode 不支持：'$clean'（仅支持 'vbr' 或 'cbr'）。",
                ),
            )
        }
    }

    internal fun conversionProcessName(code: Int): String = when (code) {
        ExportResult.CONVERSION_PROCESS_TRANSCODED -> "transcoded"
        ExportResult.CONVERSION_PROCESS_TRANSMUXED -> "transmuxed"
        ExportResult.CONVERSION_PROCESS_TRANSMUXED_AND_TRANSCODED -> "transmuxed_and_transcoded"
        else -> "na"
    }

    // ------------------------------------------------------------- official Media3 providers & overlays ----

    /**
     * Canvas-preserving scale + aspect-compensated rotation matrix transformation.
     *
     * Unlike Media3's [ScaleAndRotateTransformation] (which shrinks/expands the output texture
     * bounding box so downstream `Presentation(W, H, LAYOUT_SCALE_TO_FIT)` undoes `scale < 1`
     * and distorts non-90° rotations), this keeps output size fixed at `Size(inputWidth, inputHeight)`
     * and performs rotation in isotropic (square-pixel) coordinates via `scale(aspect,1) -> rotate -> scale(1/aspect,1)`.
     */
    internal class ClipTransformMatrixTransformation(
        private val scaleX: Float,
        private val scaleY: Float,
        private val rotationDeg: Float,
    ) : MatrixTransformation {
        @Volatile private var aspectRatio: Float = 1f

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            aspectRatio = if (inputWidth > 0 && inputHeight > 0) {
                inputWidth.toFloat() / inputHeight.toFloat()
            } else {
                1f
            }
            return Size(inputWidth, inputHeight)
        }

        override fun getMatrix(presentationTimeUs: Long): Matrix {
            val aspect = aspectRatio
            return Matrix().apply {
                if (scaleX != 1f || scaleY != 1f) {
                    postScale(scaleX, scaleY)
                }
                if (rotationDeg != 0f) {
                    if (aspect > 0f && abs(aspect - 1f) > 1e-4f) {
                        postScale(aspect, 1f)
                        postRotate(rotationDeg)
                        postScale(1f / aspect, 1f)
                    } else {
                        postRotate(rotationDeg)
                    }
                }
            }
        }
    }

    internal class MotionMatrixTransformation(
        private val spec: ClipMotionSpec,
        private val timelineStartUs: Long = 0L,
    ) : MatrixTransformation {
        @Volatile private var aspectRatio: Float = 1f

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            aspectRatio = if (inputWidth > 0 && inputHeight > 0) {
                inputWidth.toFloat() / inputHeight.toFloat()
            } else {
                1f
            }
            return Size(inputWidth, inputHeight)
        }

        override fun getMatrix(presentationTimeUs: Long): Matrix {
            val localTimeUs = (presentationTimeUs - timelineStartUs).coerceAtLeast(0L)
            val frame = evaluateMotionParams(localTimeUs, spec)
            val aspect = aspectRatio
            return Matrix().apply {
                if (frame.scale != 1f) postScale(frame.scale, frame.scale)
                if (frame.rotationDeg != 0f) {
                    if (aspect > 0f && abs(aspect - 1f) > 1e-4f) {
                        postScale(aspect, 1f)
                        postRotate(frame.rotationDeg)
                        postScale(1f / aspect, 1f)
                    } else {
                        postRotate(frame.rotationDeg)
                    }
                }
                if (frame.tx != 0f || frame.ty != 0f) postTranslate(frame.tx, frame.ty)
            }
        }
    }

    internal class PiecewiseSpeedProvider(
        private val segments: List<SpeedSegment>,
    ) : SpeedProvider {
        override fun getSpeed(timeUs: Long): Float {
            for (seg in segments) {
                if (timeUs >= seg.startUs && timeUs < seg.endUs) return seg.speed
            }
            return 1f
        }

        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
            var next = Long.MAX_VALUE
            for (seg in segments) {
                if (seg.startUs > timeUs && seg.startUs < next) next = seg.startUs
                if (seg.endUs > timeUs && seg.endUs < next) next = seg.endUs
            }
            return if (next == Long.MAX_VALUE) C.TIME_UNSET else next
        }
    }

    internal class KeyframedGainProvider(
        private val baseGain: Float,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
        private val totalDurationUs: Long,
        private val equalPower: Boolean,
        private val keyframes: List<GainKeyframe>,
    ) : GainProcessor.GainProvider {
        override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float {
            val timeUs = (samplePosition * 1_000_000L) / sampleRate.coerceAtLeast(1)
            val timeMs = timeUs / 1000L

            var kfGain = 1f
            if (keyframes.isNotEmpty()) {
                val first = keyframes.first()
                val last = keyframes.last()
                kfGain = when {
                    timeMs <= first.timeMs -> first.gain
                    timeMs >= last.timeMs -> last.gain
                    else -> {
                        var v = last.gain
                        for (i in 0 until keyframes.size - 1) {
                            val a = keyframes[i]
                            val b = keyframes[i + 1]
                            if (timeMs in a.timeMs..b.timeMs) {
                                val span = (b.timeMs - a.timeMs).coerceAtLeast(1L).toFloat()
                                val f = ((timeMs - a.timeMs).toFloat() / span).coerceIn(0f, 1f)
                                v = a.gain + (b.gain - a.gain) * f
                                break
                            }
                        }
                        v
                    }
                }
            }

            var fade = 1f
            if (fadeInUs > 0L && timeUs < fadeInUs) {
                val t = (timeUs.coerceAtLeast(0L).toFloat() / fadeInUs.toFloat()).coerceIn(0f, 1f)
                fade *= if (equalPower) kotlin.math.sin(t * (Math.PI / 2.0)).toFloat() else t
            }
            if (fadeOutUs > 0L && totalDurationUs > 0L) {
                val fadeOutStart = (totalDurationUs - fadeOutUs).coerceAtLeast(0L)
                if (timeUs >= fadeOutStart) {
                    val t = ((totalDurationUs - timeUs).coerceAtLeast(0L).toFloat() / fadeOutUs.toFloat()).coerceIn(0f, 1f)
                    fade *= if (equalPower) kotlin.math.sin(t * (Math.PI / 2.0)).toFloat() else t
                }
            }
            return (baseGain * kfGain * fade).coerceIn(0f, 4f)
        }

        override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long {
            // Media3 GainProcessor asserts `unityEnd != C.TIME_UNSET` whenever
            // `getGainFactorAtSamplePosition(samplePosition, sampleRate) == 1f`, and checks
            // `isUnityUntil(0, sr) != C.TIME_END_OF_SOURCE` inside `isActive()`.
            if (getGainFactorAtSamplePosition(samplePosition, sampleRate) != 1f) {
                return C.TIME_UNSET
            }
            val sr = sampleRate.coerceAtLeast(1).toLong()
            val timeUs = (samplePosition * 1_000_000L) / sr
            if (fadeInUs > 0L && timeUs < fadeInUs) {
                return samplePosition + 1L
            }
            val fadeOutStartUs = if (fadeOutUs > 0L && totalDurationUs > 0L) {
                (totalDurationUs - fadeOutUs).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            if (timeUs >= fadeOutStartUs) {
                return samplePosition + 1L
            }
            val nextMsUs = (timeUs / 1000L + 1L) * 1000L
            val boundaryUs = minOf(nextMsUs, fadeOutStartUs)
            val boundarySample = (boundaryUs * sr) / 1_000_000L
            return boundarySample.coerceAtLeast(samplePosition + 1L)
        }
    }

    internal class StyledTextCanvasOverlay(
        private val text: String,
        private val runs: List<RichTextTypography.TextRunSpec> = emptyList(),
        private val sizePx: Float,
        private val fgColor: Int,
        private val strokeColor: Int?,
        private val strokeWidth: Float,
        private val bgColor: Int?,
        private val cornerRadius: Float,
        private val paddingPx: Int,
        private val maxWidthPx: Int,
        private val maxLines: Int = 0,
        private val autoShrink: Boolean = false,
        private val timeOffsetUs: Long = 0L,
        private val bold: Boolean,
        private val italic: Boolean,
        private val shadow: Boolean,
        private val align: String,
        private val letterSpacing: Float = 0f,
        private val lineSpacingMult: Float = 1.0f,
        private val preserveBoxWidth: Boolean = false,
        customTypeface: Typeface? = null,
        private val visibleSettings: StaticOverlaySettings,
        private val hiddenSettings: StaticOverlaySettings,
        private val startUs: Long,
        private val endUs: Long,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
        private val keyframes: List<OverlayKeyframe>,
    ) : CanvasOverlay(false) {

        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            color = fgColor
            if (this@StyledTextCanvasOverlay.letterSpacing != 0f) {
                this.letterSpacing = this@StyledTextCanvasOverlay.letterSpacing
            }
            // Preserve custom typeface without letting Typeface.create(..., BOLD) fall back to system sans;
            // always apply synthetic textSkewX for italic so CJK fonts (NotoSansCJK, no italic file) slant visibly.
            if (customTypeface != null) {
                typeface = customTypeface
                isFakeBoldText = bold
            } else {
                typeface = if (bold) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else Typeface.SANS_SERIF
                if (bold) isFakeBoldText = true
            }
            if (italic) textSkewX = -0.22f
            if (shadow) setShadowLayer(6f, 0f, 3f, Color.argb(180, 0, 0, 0))
        }
        private val strokePaint = if (strokeColor != null && strokeWidth > 0f) {
            TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                // Stroke is centered on glyph outline and half-covered by fill -> double width for true exterior border.
                this.strokeWidth = this@StyledTextCanvasOverlay.strokeWidth * 2f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = strokeColor
                clearShadowLayer()
            }
        } else {
            null
        }
        private val bgPaint = bgColor?.takeIf { Color.alpha(it) > 0 }?.let { bc ->
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = bc
            }
        }
        private val alignment = when (align.trim().lowercase(Locale.US)) {
            "left", "start" -> Layout.Alignment.ALIGN_NORMAL
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        private val layout: StaticLayout
        private val strokeLayout: StaticLayout?
        private val canvasW: Int
        private val canvasH: Int

        init {
            val safeMaxW = maxWidthPx.coerceIn(80, 3600)
            val renderText: CharSequence = if (runs.isNotEmpty()) {
                RichTextTypography.buildSpannableFromRuns(runs, forStroke = false)
            } else {
                text
            }
            val strokeText: CharSequence = if (runs.isNotEmpty()) {
                RichTextTypography.buildSpannableFromRuns(runs, forStroke = true)
            } else {
                text
            }
            if (autoShrink && maxLines > 0 && runs.isEmpty()) {
                val chosenSize = RichTextTypography.chooseReadableFontSize(
                    requestedSizePx = sizePx,
                    maxLines = maxLines,
                    minSizePx = maxOf(14f, sizePx * 0.45f),
                ) { candidatePx ->
                    textPaint.textSize = candidatePx
                    RichTextTypography.applyCjkLineBreakConfig(
                        StaticLayout.Builder.obtain(renderText, 0, renderText.length, textPaint, safeMaxW)
                            .setAlignment(alignment)
                            .setIncludePad(true),
                        lineSpacingMult = lineSpacingMult,
                    ).build().lineCount
                }
                textPaint.textSize = chosenSize
                strokePaint?.textSize = chosenSize
            }
            val measuredLineMax = if (runs.isNotEmpty()) {
                Layout.getDesiredWidth(renderText, textPaint).takeIf { it > 0f } ?: sizePx
            } else {
                text.lines().maxOfOrNull { textPaint.measureText(it) } ?: sizePx
            }
            val initialW = if (preserveBoxWidth && alignment != Layout.Alignment.ALIGN_CENTER) {
                safeMaxW
            } else {
                kotlin.math.ceil(measuredLineMax).toInt().coerceIn(32, safeMaxW)
            }
            val layoutBuilder = RichTextTypography.applyCjkLineBreakConfig(
                StaticLayout.Builder.obtain(renderText, 0, renderText.length, textPaint, initialW)
                    .setAlignment(alignment)
                    .setIncludePad(true),
                lineSpacingMult = lineSpacingMult,
            )
            if (maxLines > 0) {
                layoutBuilder.setMaxLines(maxLines)
            }
            var builtLayout = layoutBuilder.build()
            if (!(preserveBoxWidth && alignment != Layout.Alignment.ALIGN_CENTER)) {
                var maxLineW = 0f
                for (line in 0 until builtLayout.lineCount) {
                    maxLineW = maxOf(maxLineW, builtLayout.getLineWidth(line))
                }
                val tightW = kotlin.math.ceil(maxLineW).toInt().coerceIn(32, initialW)
                if (tightW < initialW - 4) {
                    builtLayout = RichTextTypography.applyCjkLineBreakConfig(
                        StaticLayout.Builder.obtain(renderText, 0, renderText.length, textPaint, tightW)
                            .setAlignment(alignment)
                            .setIncludePad(true),
                        lineSpacingMult = lineSpacingMult,
                    ).build()
                }
            }
            layout = builtLayout
            strokeLayout = strokePaint?.let { sp ->
                RichTextTypography.applyCjkLineBreakConfig(
                    StaticLayout.Builder.obtain(strokeText, 0, strokeText.length, sp, layout.width)
                        .setAlignment(alignment)
                        .setIncludePad(true),
                    lineSpacingMult = lineSpacingMult,
                ).build()
            }
            val extraStroke = (strokeWidth * 2f).roundToInt() + 10
            canvasW = (layout.width + paddingPx * 2 + extraStroke).coerceIn(32, 3840)
            canvasH = (layout.height + paddingPx * 2 + extraStroke).coerceIn(32, 2160)
            setCanvasSize(canvasW, canvasH)
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val inset = strokeWidth + 5f
            if (bgPaint != null) {
                val rect = RectF(inset, inset, canvasW - inset, canvasH - inset)
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
            }
            canvas.save()
            canvas.translate(paddingPx + inset, paddingPx + inset)
            strokeLayout?.draw(canvas)
            layout.draw(canvas)
            canvas.restore()
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            evaluateDynamicOverlaySettings(
                presentationTimeUs + timeOffsetUs, visibleSettings, hiddenSettings,
                startUs, endUs, fadeInUs, fadeOutUs, keyframes,
            )
    }

    internal class ProgressBarCanvasOverlay(
        private val widthPx: Int,
        private val heightPx: Int,
        private val fgColor: Int,
        private val bgColor: Int,
        private val cornerRadius: Float,
        private val totalDurationUs: Long,
        private val visibleSettings: StaticOverlaySettings,
        private val hiddenSettings: StaticOverlaySettings,
        private val startUs: Long,
        private val endUs: Long,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
        private val keyframes: List<OverlayKeyframe>,
    ) : CanvasOverlay(false) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fgColor }

        init {
            setCanvasSize(widthPx, heightPx)
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val frac = (presentationTimeUs.toDouble() / totalDurationUs.coerceAtLeast(1L).toDouble())
                .coerceIn(0.0, 1.0)
                .toFloat()
            val fullRect = RectF(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
            canvas.drawRoundRect(fullRect, cornerRadius, cornerRadius, bgPaint)
            val fillW = (widthPx * frac).coerceAtLeast(0f)
            if (fillW > 0.5f) {
                canvas.drawRoundRect(RectF(0f, 0f, fillW, heightPx.toFloat()), cornerRadius, cornerRadius, fgPaint)
            }
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            evaluateDynamicOverlaySettings(
                presentationTimeUs, visibleSettings, hiddenSettings,
                startUs, endUs, fadeInUs, fadeOutUs, keyframes,
            )
    }

    internal class TimecodeCanvasOverlay(
        private val sizePx: Float,
        private val fgColor: Int,
        private val bgColor: Int,
        private val showCentis: Boolean,
        private val format: String = "",
        private val fps: Float = 30f,
        private val timeOffsetUs: Long = 0L,
        private val prefix: String,
        customTypeface: Typeface? = null,
        private val visibleSettings: StaticOverlaySettings,
        private val hiddenSettings: StaticOverlaySettings,
        private val startUs: Long,
        private val endUs: Long,
        private val fadeInUs: Long,
        private val fadeOutUs: Long,
        private val keyframes: List<OverlayKeyframe>,
    ) : CanvasOverlay(false) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            color = fgColor
            typeface = customTypeface ?: Typeface.MONOSPACE
            isFakeBoldText = true
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        private val padX = (sizePx * 0.45f).roundToInt().coerceAtLeast(10)
        private val padY = (sizePx * 0.25f).roundToInt().coerceAtLeast(6)
        private val sampleText = "${prefix}00:00:00.000"
        private val canvasW = (paint.measureText(sampleText) + padX * 2 + 8).roundToInt().coerceIn(64, 1920)
        private val fm = paint.fontMetrics
        private val canvasH = ((fm.descent - fm.ascent) + padY * 2 + 4).roundToInt().coerceIn(28, 320)

        init {
            setCanvasSize(canvasW, canvasH)
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val globalUs = (presentationTimeUs + timeOffsetUs).coerceAtLeast(0L)
            val totalMs = globalUs / 1000L
            val hours = totalMs / 3_600_000L
            val mins = (totalMs % 3_600_000L) / 60_000L
            val secs = (totalMs % 60_000L) / 1000L
            val millis = totalMs % 1000L
            val centis = millis / 10L
            val safeFps = fps.coerceIn(1f, 240f)
            val frameNum = ((globalUs.toDouble() / 1_000_000.0) * safeFps).toLong()
            val frameInSec = ((millis.toDouble() / 1000.0) * safeFps).toLong().coerceIn(0L, safeFps.toLong() - 1L)
            val formatted = when (format.lowercase(Locale.US)) {
                "hh:mm:ss" -> String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
                "hh:mm:ss.ss", "hh:mm:ss.cc" -> String.format(Locale.US, "%02d:%02d:%02d.%02d", hours, mins, secs, centis)
                "hh:mm:ss.sss" -> String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, mins, secs, millis)
                "hh:mm:ss:ff", "smpte" -> String.format(Locale.US, "%02d:%02d:%02d:%02d", hours, mins, secs, frameInSec)
                "mm:ss" -> String.format(Locale.US, "%02d:%02d", hours * 60L + mins, secs)
                "mm:ss.ss", "mm:ss.cc" -> String.format(Locale.US, "%02d:%02d.%02d", hours * 60L + mins, secs, centis)
                "mm:ss.sss" -> String.format(Locale.US, "%02d:%02d.%03d", hours * 60L + mins, secs, millis)
                "sss", "ms" -> "${totalMs}ms"
                "s", "sec", "seconds" -> String.format(Locale.US, "%.2fs", totalMs / 1000.0)
                "frames", "frame", "f" -> "F$frameNum"
                else -> buildString {
                    if (hours > 0L) append(String.format(Locale.US, "%02d:", hours))
                    append(String.format(Locale.US, "%02d:%02d", mins, secs))
                    if (showCentis) append(String.format(Locale.US, ".%02d", centis))
                }
            }
            val label = if (prefix.isNotEmpty()) "$prefix$formatted" else formatted
            val radius = (canvasH * 0.28f).coerceAtMost(24f)
            canvas.drawRoundRect(RectF(0f, 0f, canvasW.toFloat(), canvasH.toFloat()), radius, radius, bgPaint)
            val textW = paint.measureText(label)
            val baseline = (canvasH - (fm.ascent + fm.descent)) / 2f
            canvas.drawText(label, (canvasW - textW) / 2f, baseline, paint)
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            evaluateDynamicOverlaySettings(
                presentationTimeUs + timeOffsetUs, visibleSettings, hiddenSettings,
                startUs, endUs, fadeInUs, fadeOutUs, keyframes,
            )
    }

    /**
     * Pure frame-pacer decision used by [SafeFrameDropEffect].
     *
     * Returns `(keep, nextExpectedTimestampUs)`. Uses a 10% jitter tolerance so native-rate clips
     * (e.g. 30fps MP4 with 33.0ms/33.3ms PTS jitter) are never accidentally half-dropped, while
     * higher-rate inputs (60->30, 30->24) are cleanly thinned to the exact target frame rate.
     */
    internal fun shouldKeepFrameForTargetFps(
        nextExpectedUs: Long,
        lastKeptUs: Long,
        currentUs: Long,
        targetFps: Float,
    ): Pair<Boolean, Long> {
        if (targetFps <= 0f) return true to C.TIME_UNSET
        val intervalUs = (1_000_000.0 / targetFps.toDouble()).toLong().coerceAtLeast(1L)
        if (lastKeptUs == C.TIME_UNSET || nextExpectedUs == C.TIME_UNSET || currentUs < lastKeptUs) {
            return true to (currentUs + intervalUs)
        }
        val toleranceUs = (intervalUs * 0.10).toLong()
        return if (currentUs + toleranceUs >= nextExpectedUs) {
            val next = if (currentUs - nextExpectedUs > intervalUs) {
                currentUs + intervalUs
            } else {
                nextExpectedUs + intervalUs
            }
            true to next
        } else {
            false to nextExpectedUs
        }
    }

    /**
     * Zero-FBO, sequence-safe frame-rate cap effect extending official [PassthroughShaderProgram].
     *
     * Avoids the upstream Media3 bug in `FrameDropEffect.createDefaultFrameDropEffect()` where
     * `DefaultFrameDroppingShaderProgram.reset()` releases `previousTexture` between clips without
     * nulling the reference, triggering `GL_INVALID_FRAMEBUFFER_OPERATION (0x506)` on clip 2.
     */

    /**
     * Computes an aspect-preserving NDC [Crop] centered around normalized focal point `(focusX, focusY)`
     * where `focusX` is left->right `[0..1]` and `focusY` is top->bottom `[0..1]`.
     */
    internal fun computeFocalFillCrop(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        focusX: Double,
        focusY: Double,
    ): Crop? {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return null
        val srcAspect = srcW.toDouble() / srcH.toDouble()
        val dstAspect = dstW.toDouble() / dstH.toDouble()
        if (abs(srcAspect - dstAspect) < 0.005) return null
        return if (srcAspect > dstAspect) {
            // Source is wider: crop horizontally around focusX
            val keepW = (dstAspect / srcAspect).coerceIn(0.05, 1.0)
            val halfW = keepW / 2.0
            val cx = focusX.coerceIn(halfW, 1.0 - halfW)
            val leftNdc = ((cx - halfW) * 2.0 - 1.0).toFloat().coerceIn(-1f, 0.99f)
            val rightNdc = ((cx + halfW) * 2.0 - 1.0).toFloat().coerceIn(leftNdc + 0.01f, 1f)
            Crop(leftNdc, rightNdc, -1f, 1f)
        } else {
            // Source is taller: crop vertically around focusY (convert top-down focusY to NDC bottom-up)
            val keepH = (srcAspect / dstAspect).coerceIn(0.05, 1.0)
            val halfH = keepH / 2.0
            val cyTopDown = focusY.coerceIn(halfH, 1.0 - halfH)
            val topNdc = (1.0 - (cyTopDown - halfH) * 2.0).toFloat().coerceIn(-0.99f, 1f)
            val bottomNdc = (1.0 - (cyTopDown + halfH) * 2.0).toFloat().coerceIn(-1f, topNdc - 0.01f)
            Crop(-1f, 1f, bottomNdc, topNdc)
        }
    }

    /**
     * True Constant Frame Rate (CFR) Media3 [GlEffect]: drops excess frames AND duplicates frames
     * onto an exact `1_000_000 / targetFrameRate` microsecond grid so slow-motion (`speedSegments` 0.5x)
     * and VFR camera clips export as strict CFR for Premiere / DaVinci Resolve.
     */
    class CfrFrameRateEffect(
        private val targetFrameRate: Float,
    ) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            CfrFrameRateShaderProgram(useHdr, targetFrameRate)

        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
    }

    internal class CfrFrameRateShaderProgram(
        private val useHdr: Boolean,
        targetFrameRate: Float,
    ) : GlShaderProgram {
        private val intervalUs: Long = (1_000_000.0 / targetFrameRate.coerceIn(1f, 120f).toDouble()).roundToLong().coerceAtLeast(1L)
        private val toleranceUs: Long = (intervalUs * 0.15).toLong()
        private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
        private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
        private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener { }
        private var errorExecutor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() }
        private val freeTextures = ArrayDeque<GlTextureInfo>()
        private val inUseTextures = HashSet<GlTextureInfo>()
        private val glProgram: GlProgram
        private var nextOutPtsUs: Long = C.TIME_UNSET
        private var width = 0
        private var height = 0

        init {
            try {
                glProgram = GlProgram(
                    CustomGlslShaderProgram.VERTEX_SHADER_100,
                    CustomGlslShaderProgram.FRAGMENT_PASSTHROUGH_100,
                ).apply {
                    setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
                }
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException("CFR 着色器初始化失败：${error.message}", error)
            }
        }

        private fun ensureTextures(glObjectsProvider: GlObjectsProvider, w: Int, h: Int) {
            if (width == w && height == h && (freeTextures.isNotEmpty() || inUseTextures.isNotEmpty())) return
            deleteAllTextures()
            width = w
            height = h
            repeat(2) {
                val texId = GlUtil.createTexture(w, h, useHdr)
                freeTextures.addLast(glObjectsProvider.createBuffersForTexture(texId, w, h))
            }
        }

        private fun deleteAllTextures() {
            for (t in freeTextures) runCatching { t.release() }
            for (t in inUseTextures) runCatching { t.release() }
            freeTextures.clear()
            inUseTextures.clear()
        }

        override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
            this.inputListener = inputListener
            inputListener.onReadyToAcceptInputFrame()
        }

        override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) {
            this.outputListener = outputListener
        }

        override fun setErrorListener(
            executor: java.util.concurrent.Executor,
            errorListener: GlShaderProgram.ErrorListener,
        ) {
            this.errorExecutor = executor
            this.errorListener = errorListener
        }

        override fun queueInputFrame(
            glObjectsProvider: GlObjectsProvider,
            inputTexture: GlTextureInfo,
            presentationTimeUs: Long,
        ) {
            try {
                ensureTextures(glObjectsProvider, inputTexture.width, inputTexture.height)
                if (nextOutPtsUs == C.TIME_UNSET || presentationTimeUs < nextOutPtsUs - intervalUs * 8L) {
                    nextOutPtsUs = presentationTimeUs.coerceAtLeast(0L)
                }
                if (presentationTimeUs + toleranceUs < nextOutPtsUs) {
                    inputListener.onInputFrameProcessed(inputTexture)
                    inputListener.onReadyToAcceptInputFrame()
                    return
                }
                var emitted = 0
                val maxDupPerFrame = 16
                while (emitted < maxDupPerFrame && (emitted == 0 || nextOutPtsUs <= presentationTimeUs + toleranceUs)) {
                    val outTex = freeTextures.removeFirstOrNull() ?: break
                    inUseTextures.add(outTex)
                    val emitPts = nextOutPtsUs
                    nextOutPtsUs += intervalUs
                    GlUtil.focusFramebufferUsingCurrentContext(outTex.fboId, outTex.width, outTex.height)
                    GlUtil.clearFocusedBuffers()
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexture.texId, 0)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                    outputListener.onOutputFrameAvailable(outTex, emitPts)
                    emitted++
                }
                inputListener.onInputFrameProcessed(inputTexture)
                if (emitted == 0) {
                    inputListener.onReadyToAcceptInputFrame()
                }
            } catch (e: Exception) {
                errorExecutor.execute {
                    errorListener.onError(VideoFrameProcessingException.from(e))
                }
            }
        }

        override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
            if (inUseTextures.remove(outputTexture)) {
                freeTextures.addLast(outputTexture)
                inputListener.onReadyToAcceptInputFrame()
            }
        }

        override fun signalEndOfCurrentInputStream() {
            nextOutPtsUs = C.TIME_UNSET
            outputListener.onCurrentOutputStreamEnded()
        }

        override fun flush() {
            nextOutPtsUs = C.TIME_UNSET
            for (t in inUseTextures) freeTextures.addLast(t)
            inUseTextures.clear()
            inputListener.onFlush()
            repeat(freeTextures.size.coerceAtLeast(1)) {
                inputListener.onReadyToAcceptInputFrame()
            }
        }

        override fun release() {
            deleteAllTextures()
            try {
                glProgram.delete()
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
        }
    }

    class SafeFrameDropEffect(
        private val targetFrameRate: Float,
    ) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            SafeFrameDropShaderProgram(targetFrameRate)

        override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
    }

    internal class SafeFrameDropShaderProgram(
        private val targetFrameRate: Float,
    ) : PassthroughShaderProgram() {
        private var lastKeptTimestampUs: Long = C.TIME_UNSET
        private var nextExpectedTimestampUs: Long = C.TIME_UNSET

        override fun queueInputFrame(
            glObjectsProvider: GlObjectsProvider,
            inputTexture: GlTextureInfo,
            presentationTimeUs: Long,
        ) {
            val (keep, nextExpected) = shouldKeepFrameForTargetFps(
                nextExpectedUs = nextExpectedTimestampUs,
                lastKeptUs = lastKeptTimestampUs,
                currentUs = presentationTimeUs,
                targetFps = targetFrameRate,
            )
            if (keep) {
                lastKeptTimestampUs = presentationTimeUs
                nextExpectedTimestampUs = nextExpected
                super.queueInputFrame(glObjectsProvider, inputTexture, presentationTimeUs)
            } else {
                getInputListener().onInputFrameProcessed(inputTexture)
                getInputListener().onReadyToAcceptInputFrame()
            }
        }

        override fun signalEndOfCurrentInputStream() {
            lastKeptTimestampUs = C.TIME_UNSET
            nextExpectedTimestampUs = C.TIME_UNSET
            super.signalEndOfCurrentInputStream()
        }

        override fun flush() {
            lastKeptTimestampUs = C.TIME_UNSET
            nextExpectedTimestampUs = C.TIME_UNSET
            super.flush()
        }
    }

    internal fun selectVertexShaderForFragment(fragmentShader: String): String =
        if (fragmentShader.trimStart().startsWith("#version 300 es")) {
            CustomGlslShaderProgram.VERTEX_SHADER_300
        } else {
            CustomGlslShaderProgram.VERTEX_SHADER_100
        }

    /**
     * Custom OpenGL ES fragment shader effect running zero-copy inside Media3 Transformer, with
     * native timeline-global `[activeStartUs, activeEndUs]` passthrough gating (no `TimestampWrapper`).
     */
    class CustomGlslEffect(
        private val fragmentShader: String,
        private val floatUniforms: Map<String, FloatArray>,
        private val intUniforms: Map<String, IntArray> = emptyMap(),
        internal val activeStartUs: Long = -1L,
        internal val activeEndUs: Long = -1L,
    ) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            CustomGlslShaderProgram(
                useHdr = useHdr,
                fragmentShader = fragmentShader,
                floatUniforms = floatUniforms,
                intUniforms = intUniforms,
                activeStartUs = activeStartUs,
                activeEndUs = activeEndUs,
            )
    }

    internal class CustomGlslShaderProgram(
        useHdr: Boolean,
        fragmentShader: String,
        floatUniforms: Map<String, FloatArray>,
        intUniforms: Map<String, IntArray>,
        private val activeStartUs: Long = -1L,
        private val activeEndUs: Long = -1L,
    ) : BaseGlShaderProgram(useHdr, 2) {

        private val glProgram: GlProgram
        private val passthroughProgram: GlProgram?
        private val hasTexSampler: Boolean
        private val timeUniform = FloatArray(1)
        private val resolutionUniform = FloatArray(2)

        init {
            val trimmedFragment = fragmentShader.trimStart()
            val vertexShader = selectVertexShaderForFragment(trimmedFragment)
            try {
                glProgram = GlProgram(vertexShader, trimmedFragment)
                hasTexSampler = glProgram.getUniformLocation("uTexSampler") >= 0
                glProgram.setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    4,
                )
                for ((name, values) in floatUniforms) {
                    glProgram.setFloatsUniformIfPresent(name, values)
                }
                for ((name, values) in intUniforms) {
                    if (glProgram.getUniformLocation(name) >= 0 && !floatUniforms.containsKey(name)) {
                        val isDeclaredInt = Regex("\\buniform\\s+(?:(?:lowp|mediump|highp)\\s+)?(?:int|ivec[234]|bool|bvec[234])\\s+[^;]*\\b" + Regex.escape(name) + "\\b")
                            .containsMatchIn(fragmentShader)
                        if (isDeclaredInt) {
                            if (values.size == 1) {
                                glProgram.setIntUniform(name, values[0])
                            } else {
                                glProgram.setIntsUniform(name, values)
                            }
                        } else {
                            val floatVals = FloatArray(values.size) { idx -> values[idx].toFloat() }
                            glProgram.setFloatsUniformIfPresent(name, floatVals)
                        }
                    }
                }
                passthroughProgram = if (activeStartUs >= 0L || activeEndUs >= 0L) {
                    GlProgram(VERTEX_SHADER_100, FRAGMENT_PASSTHROUGH_100).apply {
                        setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
                    }
                } else {
                    null
                }
            } catch (error: GlUtil.GlException) {
                throw VideoFrameProcessingException("GLSL 编译失败：${error.message}", error)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            resolutionUniform[0] = inputWidth.toFloat()
            resolutionUniform[1] = inputHeight.toFloat()
            glProgram.setFloatsUniformIfPresent("uResolution", resolutionUniform)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val outsideWindow = (activeStartUs >= 0L && presentationTimeUs < activeStartUs) ||
                    (activeEndUs >= 0L && presentationTimeUs > activeEndUs)
                val copy = passthroughProgram
                if (outsideWindow && copy != null) {
                    copy.use()
                    copy.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    copy.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                    return
                }
                glProgram.use()
                if (hasTexSampler) {
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                }
                timeUniform[0] = presentationTimeUs / 1_000_000f
                glProgram.setFloatsUniformIfPresent("uTime", timeUniform)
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
            runCatching { passthroughProgram?.delete() }
        }

        companion object {
            // GLSL ES 3.00 spec §3.3 requires `#version 300 es` on line 1 with zero leading blank lines/whitespace.
            internal val VERTEX_SHADER_100 = """
                #version 100
                attribute vec4 aFramePosition;
                varying vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
                }
            """.trimIndent()

            internal val FRAGMENT_PASSTHROUGH_100 = """
                #version 100
                precision mediump float;
                uniform sampler2D uTexSampler;
                varying vec2 vTexSamplingCoord;
                void main() {
                  gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
                }
            """.trimIndent()

            internal val VERTEX_SHADER_300 = """
                #version 300 es
                in vec4 aFramePosition;
                out vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
                }
            """.trimIndent()
        }
    }
}
