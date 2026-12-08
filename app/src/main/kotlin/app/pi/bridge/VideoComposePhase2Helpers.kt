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
import app.pi.bridge.VideoComposeEngine.ClipVideoProbe
import app.pi.bridge.VideoComposeEngine.ClipBuildResult
import app.pi.bridge.VideoComposeEngine.CompositionBuildResult
import app.pi.bridge.VideoComposeEngine.GainKeyframe
import app.pi.bridge.VideoComposeEngine.SpeedSegment
import app.pi.bridge.VideoComposeEngine.OverlayKeyframe
import app.pi.bridge.VideoComposeEngine.AmbienceDuckConfig
import app.pi.bridge.VideoComposeEngine.ExportAudioConfig
import app.pi.bridge.VideoComposeEngine.SampleAndVerifyConfig
import app.pi.bridge.VideoComposeEngine.ClipMotionKeyframe
import app.pi.bridge.VideoComposeEngine.ClipMotionSpec
import app.pi.bridge.VideoComposeEngine.MotionFrame
import app.pi.bridge.VideoComposeEngine.SubtitleWord
import app.pi.bridge.VideoComposeEngine.SubtitleCue
import app.pi.bridge.VideoComposeEngine.SubtitleCanvasOverlay
import app.pi.bridge.VideoComposeEngine.ClipTransformMatrixTransformation
import app.pi.bridge.VideoComposeEngine.MotionMatrixTransformation
import app.pi.bridge.VideoComposeEngine.PiecewiseSpeedProvider
import app.pi.bridge.VideoComposeEngine.KeyframedGainProvider
import app.pi.bridge.VideoComposeEngine.StyledTextCanvasOverlay
import app.pi.bridge.VideoComposeEngine.ProgressBarCanvasOverlay
import app.pi.bridge.VideoComposeEngine.TimecodeCanvasOverlay
import app.pi.bridge.VideoComposeEngine.CfrFrameRateEffect
import app.pi.bridge.VideoComposeEngine.SafeFrameDropEffect
import app.pi.bridge.VideoComposeEngine.CustomGlslEffect

internal fun VideoComposeEngine.collectUnknownParamWarningsImpl(
    spec: JSONObject,
    outputSpec: JSONObject,
    clipsJson: JSONArray,
): List<String> {
    val out = ArrayList<String>()
    val topHints = mapOf(
        "preset" to "shaderPreset",
        "fps" to "output.frameRate",
        "frameRate" to "output.frameRate",
        "width" to "output.width",
        "height" to "output.height",
        "quality" to "output.quality",
        "outputPath" to "output.path",
        "path" to "output.path",
    )
    val topIter = spec.keys()
    while (topIter.hasNext()) {
        val k = topIter.next()
        if (k !in KNOWN_TOP_LEVEL_KEYS) {
            val hint = topHints[k]?.let { "（是否想用 '$it'？）" } ?: ""
            out.add("未知顶层参数 '$k' 已忽略$hint")
        }
    }
    val outIter = outputSpec.keys()
    while (outIter.hasNext()) {
        val k = outIter.next()
        if (k !in KNOWN_OUTPUT_KEYS) {
            val hint = if (k == "preset") "（是否想用顶层 'shaderPreset'？）" else ""
            out.add("未知参数 'output.$k' 已忽略$hint")
        }
    }
    fun checkColorGrade(cg: JSONObject?, prefix: String) {
        if (cg == null) return
        val it = cg.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k !in KNOWN_COLOR_GRADE_KEYS) {
                val hint = if (k == "preset" || k == "style" || k == "look") "（预设风格请使用 'shaderPreset' 或 'lut'）" else ""
                out.add("未知参数 '$prefix.$k' 已忽略$hint")
            }
        }
    }
    checkColorGrade(spec.optJSONObject("colorGrade"), "colorGrade")
    for (i in 0 until clipsJson.length()) {
        val clip = clipsJson.optJSONObject(i) ?: continue
        val cIter = clip.keys()
        while (cIter.hasNext()) {
            val k = cIter.next()
            if (k !in KNOWN_CLIP_KEYS) {
                val hint = if (k == "preset") "（是否想用 'clips[$i].shaderPreset'？）" else ""
                out.add("未知参数 'clips[$i].$k' 已忽略$hint")
            }
        }
        checkColorGrade(clip.optJSONObject("colorGrade"), "clips[$i].colorGrade")
    }
    return out.take(16)
}

internal fun VideoComposeEngine.resolveAmbienceGain(spec: JSONObject): Float {
    val audioObj = spec.optJSONObject("audio")
    val raw = when {
        audioObj != null && audioObj.has("ambienceGain") && !audioObj.isNull("ambienceGain") ->
            audioObj.optDouble("ambienceGain", 1.0)
        spec.has("ambienceGain") && !spec.isNull("ambienceGain") ->
            spec.optDouble("ambienceGain", 1.0)
        else -> 1.0
    }.toFloat()
    return if (raw.isNaN() || raw.isInfinite()) 1f else raw.coerceIn(0f, 4f)
}

internal fun VideoComposeEngine.parseAmbienceDuckRawImpl(raw: Any?): AmbienceDuckConfig? = when (raw) {
    true -> AmbienceDuckConfig(
        db = -18.0,
        onTrackIndex = 0,
        thresholdDb = -36.0,
        attackMs = 80L,
        releaseMs = 320L,
    )
    is Number -> AmbienceDuckConfig(
        db = raw.toDouble().coerceIn(-48.0, 0.0),
        onTrackIndex = 0,
        thresholdDb = -36.0,
        attackMs = 80L,
        releaseMs = 320L,
    )
    is JSONObject -> AmbienceDuckConfig(
        db = raw.optDouble("db", raw.optDouble("duckDb", -18.0)).coerceIn(-48.0, 0.0),
        onTrackIndex = raw.optInt("onTrack", raw.optInt("trackIndex", 0)).coerceAtLeast(0),
        thresholdDb = raw.optDouble("thresholdDb", -36.0).coerceIn(-60.0, -6.0),
        attackMs = raw.optLong("attackMs", 80L).coerceIn(10L, 1000L),
        releaseMs = raw.optLong("releaseMs", 320L).coerceIn(30L, 2000L),
    )
    else -> null
}

internal fun VideoComposeEngine.resolveAmbienceDuckConfig(spec: JSONObject): AmbienceDuckConfig? {
    val audioObj = spec.optJSONObject("audio")
    val raw = audioObj?.opt("ambienceDuck")?.takeIf { it !== JSONObject.NULL && it != false }
        ?: audioObj?.opt("ambienceDuckTo")?.takeIf { it !== JSONObject.NULL && it != false }
        ?: spec.opt("ambienceDuck")?.takeIf { it !== JSONObject.NULL && it != false }
        ?: spec.opt("ambienceDuckTo")?.takeIf { it !== JSONObject.NULL && it != false }
        ?: return null
    return parseAmbienceDuckRaw(raw)
}

internal fun VideoComposeEngine.resolveExportAudioFormatAndPathImpl(raw: Any?, explicitPath: String?): Pair<String, String?> {
    val cleanExplicit = explicitPath?.trim()?.takeIf { it.isNotEmpty() }
    return when (raw) {
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.contains('/') || trimmed.contains('.')) {
                val inferred = trimmed.substringAfterLast('.', "").lowercase(Locale.US)
                val fmt = if (inferred in setOf("wav", "wav24", "m4a", "aac", "ogg", "opus")) inferred else "m4a"
                fmt to trimmed
            } else {
                trimmed.lowercase(Locale.US).ifEmpty { "m4a" } to cleanExplicit
            }
        }
        is JSONObject -> {
            val path = raw.optString("path").trim().takeIf { it.isNotEmpty() } ?: cleanExplicit
            val explicitFmt = raw.optString("format", raw.optString("container", "")).trim().lowercase(Locale.US)
            val inferred = path?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
            val fmt = explicitFmt.ifEmpty { if (inferred.isNotEmpty()) inferred else "m4a" }
            fmt to path
        }
        else -> {
            val inferred = cleanExplicit?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
            (inferred.ifEmpty { "m4a" }) to cleanExplicit
        }
    }
}

internal fun VideoComposeEngine.resolveExportAudioConfig(context: Context, outputSpec: JSONObject): ExportAudioConfig? {
    val raw = outputSpec.opt("exportAudio")?.takeIf { it !== JSONObject.NULL && it != false }
    val explicitPath = outputSpec.optString("exportAudioPath").trim().takeIf { it.isNotEmpty() }
    if (raw == null && explicitPath == null) return null
    val (formatRaw, targetPathRaw) = resolveExportAudioFormatAndPath(raw, explicitPath)
    val cleanFmt = if (formatRaw == "wav24") "wav" else formatRaw.ifEmpty { "m4a" }
    val container = PiMuxerFactory.resolveContainer(cleanFmt, targetPathRaw)
    if (!container.isAudioOnly) {
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "output.exportAudio 仅支持音频格式（wav / m4a / aac / ogg），不支持 '$formatRaw'。",
                stage = "validation",
            ),
        )
    }
    val baseOutPath = outputSpec.optString("path").trim().takeIf { it.isNotEmpty() }
    val derivedPath = targetPathRaw ?: baseOutPath?.let { p ->
        val dot = p.lastIndexOf('.')
        val stem = if (dot > p.lastIndexOf('/')) p.substring(0, dot) else p
        "$stem.${container.extension}"
    }
    val outFile = MediaPathResolver.resolveOutputFile(
        context,
        derivedPath,
        "audio_master_${System.currentTimeMillis()}.${container.extension}",
    )
    return ExportAudioConfig(container, cleanFmt, outFile)
}

internal fun VideoComposeEngine.parseSnapshotTimestamps(spec: JSONObject, outputSpec: JSONObject): List<Long> {
    val out = ArrayList<Long>()
    fun collect(raw: Any?) {
        when (raw) {
            is Number -> out.add(raw.toLong().coerceAtLeast(0L))
            is JSONArray -> {
                for (i in 0 until raw.length()) out.add(raw.optLong(i, 0L).coerceAtLeast(0L))
            }
            is JSONObject -> {
                collect(raw.opt("ms") ?: raw.opt("timestampsMs") ?: raw.opt("timeMs"))
            }
        }
    }
    collect(spec.opt("snapshotMs"))
    collect(spec.opt("snapshot"))
    collect(outputSpec.opt("snapshotMs"))
    collect(outputSpec.opt("snapshot"))
    return out.distinct().take(16)
}

internal fun VideoComposeEngine.parseSampleAndVerifyConfig(spec: JSONObject, outputSpec: JSONObject): SampleAndVerifyConfig? {
    val verifyRaw = spec.opt("verifyFrames")?.takeIf { it !== JSONObject.NULL && it != false }
        ?: outputSpec.opt("verifyFrames")?.takeIf { it !== JSONObject.NULL && it != false }
    val verifyObj = verifyRaw as? JSONObject
    val verifyEnabled = verifyRaw == true || verifyObj != null
    val rawSamples = spec.optJSONArray("sampleFrames")
        ?: outputSpec.optJSONArray("sampleFrames")
        ?: verifyObj?.optJSONArray("ms")
        ?: verifyObj?.optJSONArray("timestampsMs")
    if ((rawSamples == null || rawSamples.length() == 0) && !verifyEnabled) return null
    val times = ArrayList<Long>(rawSamples?.length() ?: 0)
    if (rawSamples != null) {
        for (i in 0 until rawSamples.length()) {
            times.add(rawSamples.optLong(i, 0L).coerceAtLeast(0L))
        }
    }
    val measureLuma = when {
        verifyObj != null && verifyObj.has("luma") -> verifyObj.optBoolean("luma", true)
        verifyObj != null && verifyObj.has("measureLuma") -> verifyObj.optBoolean("measureLuma", true)
        verifyEnabled -> true
        else -> false
    }
    return SampleAndVerifyConfig(
        timestampsMs = times,
        cropSpec = verifyObj?.opt("crop"),
        buildStrip = verifyObj?.optBoolean("strip", verifyRaw == true) ?: false,
        measureLuma = measureLuma,
        maxWidth = verifyObj?.optInt("maxWidth", 720) ?: 720,
        outputDir = verifyObj?.optString("outputDir")?.takeIf { it.isNotBlank() },
        regionSpec = verifyObj?.opt("region"),
        compareMode = verifyObj?.optString("compare")?.takeIf { it.isNotBlank() },
        nativeRes = verifyObj?.optBoolean("nativeRes", false) == true,
    )
}

internal fun VideoComposeEngine.deriveDefaultVerifyTimestampsImpl(
    plan: TransitionTimelinePlanner.TimelinePlan,
    durationMs: Long,
): List<Long> {
    val safeDur = maxOf(durationMs, plan.totalDurationMs, 0L)
    if (safeDur <= 0L) return listOf(0L)
    val out = LinkedHashSet<Long>()
    // Include transition midpoints first so transitions are automatically QA-checked.
    for (w in plan.windows.take(6)) {
        out.add(((w.startMs + w.endMs) / 2L).coerceIn(0L, (safeDur - 1L).coerceAtLeast(0L)))
    }
    // Fill with uniform coverage across the full duration (up to 12 frames total).
    for (t in StudioWorkflowTools.uniformTimestamps(safeDur, 5)) {
        out.add(t)
    }
    return out.sorted().take(12)
}

internal fun VideoComposeEngine.resolveInitialCanvasSize(context: Context, clipsJson: JSONArray, outputSpec: JSONObject): Size {
    val w = outputSpec.optInt("width", 0)
    val h = outputSpec.optInt("height", 0)
    if (w > 0 && h > 0) return Size(roundToEven(w), roundToEven(h))
    val firstSrc = clipsJson.optJSONObject(0)?.optString("source")?.trim().orEmpty()
    if (firstSrc.isNotEmpty()) {
        val uri = runCatching { MediaPathResolver.resolveInputUri(context, firstSrc) }.getOrNull()
        if (uri != null) {
            val (pw, ph) = probeMediaDimensions(context, uri)
            if (pw > 0 && ph > 0) return Size(roundToEven(pw), roundToEven(ph))
        }
    }
    return Size(1080, 1920)
}

internal fun VideoComposeEngine.estimateClipMotionVelocity(clip: JSONObject): Float {
    val m = clip.optJSONObject("motion") ?: clip.optJSONObject("kenBurns") ?: return 0f
    val dScale = abs(m.optDouble("toScale", 1.0) - m.optDouble("fromScale", 1.0))
    val dX = abs(m.optDouble("toX", 0.0) - m.optDouble("fromX", 0.0))
    val dY = abs(m.optDouble("toY", 0.0) - m.optDouble("fromY", 0.0))
    val dRot = abs(m.optDouble("toRotation", 0.0) - m.optDouble("fromRotation", 0.0)) / 45.0
    return (dScale * 2.5 + dX * 1.5 + dY * 1.5 + dRot).toFloat().coerceIn(0f, 1.5f)
}

/**
 * Upfront comprehensive pre-flight validator (`validate: true`): collects ALL issues & warnings
 * across every clip, audioTrack, videoTrack, overlay, font, LUT, container/codec, HDR mix, and
 * timeline in ONE pass without throwing on the first error or launching an encode.
 */
internal fun VideoComposeEngine.validateFullSpec(
    context: Context,
    spec: JSONObject,
    clipsJson: JSONArray,
    outputSpec: JSONObject,
): JSONObject {
    val issues = JSONArray()
    val warnings = ArrayList<String>()
    val clipProbes = JSONArray()
    fun addIssue(stage: String, param: String, message: String, clipIndex: Int? = null, trackIndex: Int? = null, hint: String? = null) {
        issues.put(
            JSONObject().apply {
                put("stage", stage)
                put("param", param)
                put("message", message)
                if (clipIndex != null) put("clipIndex", clipIndex)
                if (trackIndex != null) put("trackIndex", trackIndex)
                if (hint != null) put("hint", hint)
            },
        )
    }

    // 1. Validate output container & codecs
    runCatching {
        val container = PiMuxerFactory.resolveContainer(
            outputSpec.optString("container").takeIf { it.isNotBlank() },
            outputSpec.optString("path").takeIf { it.isNotBlank() },
        )
        val vMime = normalizeVideoMime(outputSpec.optString("videoMime"))
        val aMime = normalizeAudioMime(outputSpec.optString("audioMime"))
        PiMuxerFactory.resolveEffectiveMimes(container, vMime, aMime)
        normalizeBitrateMode(outputSpec.optString("bitrateMode"))
        if (outputSpec.has("quality") && !outputSpec.isNull("quality")) {
            StudioWorkflowTools.resolveOutputQualitySpec(
                outputSpec.get("quality"), null, 0, 0, 1080, 1920, 30f, 10_000L,
            )
        }
    }.onFailure { err ->
        val d = CompositionProjectStore.classifyThrowable(err)
        addIssue(d.stage, d.param ?: "output", d.message, hint = d.hint)
    }

    // 2. Probe every clip & validate clip-level params without aborting early
    var sawHdr = false
    var sawSdr = false
    for (i in 0 until clipsJson.length()) {
        val clip = clipsJson.optJSONObject(i)
        if (clip == null) {
            addIssue("validation", "clips[$i]", "clips[$i] 必须是 JSON 对象。", clipIndex = i)
            continue
        }
        val source = clip.optString("source").trim()
        if (source.isEmpty()) {
            addIssue("validation", "clips[$i].source", "缺少 source 文件路径。", clipIndex = i)
            continue
        }
        val uri = runCatching { MediaPathResolver.resolveInputUri(context, source) }.getOrElse { err ->
            addIssue("io", "clips[$i].source", err.message ?: "找不到文件：$source", clipIndex = i, hint = "请检查路径或用 media_library(inspect) 验证。")
            continue
        }
        val isImage = isImageSource(context, uri, source, clip) || clip.has("freezeAtMs")
        val info = probeClipVideoInfo(context, uri, isImage)
        val durMs = if (isImage) clip.optLong("durationMs", DEFAULT_IMAGE_DURATION_MS) else probeMediaDurationMs(context, uri)
        val hasAudio = !isImage && probeHasAudioTrack(context, uri)
        if (info.isHdr) sawHdr = true else sawSdr = true
        clipProbes.put(
            JSONObject().apply {
                put("index", i)
                put("source", source)
                put("isImage", isImage)
                put("width", info.width)
                put("height", info.height)
                put("isHdr", info.isHdr)
                put("hasAudio", hasAudio)
                put("durationMs", durMs)
            },
        )
        runCatching {
            TransitionTimelinePlanner.parseTransition(clip.opt("transition"), "clips[$i].transition")
            TransitionTimelinePlanner.parseTransition(clip.opt("transitionOut"), "clips[$i].transitionOut")
            StudioEffectsEngine.parseClipRampsAndFade(clip, "clips[$i]")
            StudioEffectsEngine.parsePresetConfig(clip.opt("shaderPreset"), "clips[$i].shaderPreset")
            PiGlEffects.parseCinemaColorGrade(clip.optJSONObject("colorGrade"), "clips[$i].colorGrade")
            PiGlEffects.parseShapeMask(clip.optJSONObject("mask"), "clips[$i].mask")
            parseSpeedSegments(clip.optJSONArray("speedSegments"), "clips[$i]")
            clip.optString("lut").trim().takeIf { it.isNotEmpty() }?.let { MediaPathResolver.resolveExistingFile(context, it) }
        }.onFailure { err ->
            val d = CompositionProjectStore.classifyThrowable(err)
            addIssue(d.stage, d.param ?: "clips[$i]", d.message, clipIndex = i, hint = d.hint)
        }
    }
    if (sawHdr && sawSdr) {
        warnings.add("检测到 HDR 与 SDR 素材混排：默认将自动启用 OpenGL HDR->SDR 色调映射以保证画面一致。")
    }

    // 3. Validate audioTracks
    val audioTracks = spec.optJSONArray("audioTracks")
    if (audioTracks != null) {
        for (i in 0 until audioTracks.length()) {
            val t = audioTracks.optJSONObject(i) ?: continue
            val src = t.optString("source").trim()
            if (src.isEmpty()) {
                addIssue("validation", "audioTracks[$i].source", "缺少音轨 source。", trackIndex = i)
                continue
            }
            runCatching {
                MediaPathResolver.resolveInputUri(context, src)
                parseGainKeyframes(t.optJSONArray("gainKeyframes"), "audioTracks[$i]")
            }.onFailure { err ->
                val d = CompositionProjectStore.classifyThrowable(err)
                addIssue(d.stage, d.param ?: "audioTracks[$i]", d.message, trackIndex = i, hint = d.hint)
            }
        }
    }

    // 4. Validate overlays (fonts, images, attachToClip bounds)
    val overlays = spec.optJSONArray("overlays")
    if (overlays != null) {
        for (i in 0 until overlays.length()) {
            val ov = overlays.optJSONObject(i) ?: continue
            runCatching {
                ov.optString("fontPath").trim().takeIf { it.isNotEmpty() }?.let {
                    MediaPathResolver.resolveExistingFile(context, it)
                }
                if (ov.optString("type").trim().lowercase(Locale.US) in setOf("image", "lottie")) {
                    val s = ov.optString("source").trim()
                    if (s.isEmpty()) throw IllegalArgumentException("overlays[$i] 缺少 source")
                    MediaPathResolver.resolveInputUri(context, s)
                }
                if (ov.has("attachToClip") && !ov.isNull("attachToClip")) {
                    val idx = ov.optInt("attachToClip", -1)
                    if (idx !in 0 until clipsJson.length()) {
                        throw IllegalArgumentException("overlays[$i].attachToClip($idx) 超出 clips 范围")
                    }
                }
            }.onFailure { err ->
                val d = CompositionProjectStore.classifyThrowable(err)
                addIssue(d.stage, "overlays[$i]", d.message, hint = d.hint)
            }
        }
    }

    // 4b. Validate beatSync & ambienceDuck upfront
    if (spec.opt("beatSync") == true || spec.optJSONObject("beatSync") != null) {
        val bs = spec.optJSONObject("beatSync") ?: JSONObject()
        val trackIdx = bs.optInt("trackIndex", 0).coerceAtLeast(0)
        val bsSrc = bs.optString("source").trim().ifEmpty {
            audioTracks?.optJSONObject(trackIdx)?.optString("source")?.trim().orEmpty()
        }
        if (bsSrc.isEmpty()) {
            addIssue("validation", "beatSync", "beatSync 需要指定 source 或存在对应的 audioTracks[$trackIdx]。", trackIndex = trackIdx)
        } else {
            runCatching { MediaPathResolver.resolveInputUri(context, bsSrc) }.onFailure { err ->
                val d = CompositionProjectStore.classifyThrowable(err)
                addIssue(d.stage, "beatSync.source", d.message, hint = d.hint)
            }
        }
    }
    resolveAmbienceDuckConfig(spec)?.let { ad ->
        val trackCount = audioTracks?.length() ?: 0
        if (ad.onTrackIndex !in 0 until trackCount) {
            addIssue(
                "validation",
                "ambienceDuck.onTrack",
                "ambienceDuck 指定了 audioTracks[${ad.onTrackIndex}]，但当前仅有 $trackCount 条外部音轨。",
                trackIndex = ad.onTrackIndex,
            )
        }
    }

    // 5. Try full dry-run composition build to verify timeline + cross-field constraints
    var timelineJson: JSONObject? = null
    if (issues.length() == 0) {
        val dryBmps = ArrayList<Bitmap>()
        val dryTemps = ArrayList<File>()
        try {
            val container = PiMuxerFactory.resolveContainer(
                outputSpec.optString("container").takeIf { it.isNotBlank() },
                outputSpec.optString("path").takeIf { it.isNotBlank() },
            )
            val (vMime, _) = PiMuxerFactory.resolveEffectiveMimes(
                container,
                normalizeVideoMime(outputSpec.optString("videoMime")),
                normalizeAudioMime(outputSpec.optString("audioMime")),
            )
            val built = buildComposition(
                context = context,
                spec = spec,
                clipsJson = clipsJson,
                outputSpec = outputSpec,
                overlayBitmaps = dryBmps,
                tempFiles = dryTemps,
                forceRemoveVideo = container.isAudioOnly,
                effectiveVideoMime = vMime,
            )
            timelineJson = built.timelinePlan.toJson()
            warnings.addAll(built.warnings)
        } catch (err: Throwable) {
            val d = CompositionProjectStore.classifyThrowable(err)
            addIssue(d.stage, d.param ?: "composition", d.message, clipIndex = d.clipIndex, trackIndex = d.trackIndex, hint = d.hint)
        } finally {
            recycleBitmaps(dryBmps)
            deleteTempFiles(dryTemps)
        }
    }

    return JSONObject().apply {
        put("validate", true)
        put("valid", issues.length() == 0)
        put("issueCount", issues.length())
        put("issues", issues)
        put("clipProbes", clipProbes)
        if (timelineJson != null) put("timeline", timelineJson)
        if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings.distinct()))
    }
}

/**
 * Runs `MediaAnalyzerEngine` beat/onset detection (or reuses cached `.pi-doc.json` analysis)
 * and snaps clip durations or speeds via [StudioWorkflowTools.planBeatSnaps].
 */
internal fun VideoComposeEngine.applyBeatSyncToClips(
    context: Context,
    spec: JSONObject,
    clipsJson: JSONArray,
    piDocAssets: JSONObject?,
): JSONObject {
    val bs = spec.optJSONObject("beatSync") ?: if (spec.opt("beatSync") == true) JSONObject() else return JSONObject()
    val trackIdx = bs.optInt("trackIndex", 0).coerceAtLeast(0)
    val audioTracks = spec.optJSONArray("audioTracks")
    val source = bs.optString("source").trim().ifEmpty {
        audioTracks?.optJSONObject(trackIdx)?.optString("source")?.trim().orEmpty()
    }
    if (source.isEmpty()) {
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "beatSync 需要指定 source 或存在对应的 audioTracks[$trackIdx]。",
                stage = "validation",
            ),
        )
    }
    val trackStartOffset = bs.optLong(
        "offsetMs",
        audioTracks?.optJSONObject(trackIdx)?.let { readOptionalMs(it, "timelineStartMs", "insertAtMs", "gapMs").coerceAtLeast(0L) } ?: 0L,
    )

    // Reuse cached beats/onsets from `.pi-doc.json` if already analyzed, else run Media3 analyzer.
    var bpm = 0.0
    var beatsMs: List<Long> = emptyList()
    var onsetsMs: List<Long> = emptyList()
    val cachedAudio = piDocAssets?.optJSONObject(source)?.optJSONObject("audioAnalysis")
    if (cachedAudio != null && cachedAudio.optJSONArray("beatsMs")?.length()?.let { it > 0 } == true) {
        bpm = cachedAudio.optDouble("bpm", 0.0)
        beatsMs = jsonLongList(cachedAudio.optJSONArray("beatsMs"))
        onsetsMs = jsonLongList(cachedAudio.optJSONArray("onsetsMs"))
    } else {
        val report = MediaAnalyzerEngine.analyzeAudio(context, source, computeBeats = true)
        bpm = report.bpm
        beatsMs = report.beatsMs
        onsetsMs = report.onsetsMs
    }

    val inputs = ArrayList<StudioWorkflowTools.BeatSyncClipInput>(clipsJson.length())
    for (i in 0 until clipsJson.length()) {
        val clip = clipsJson.optJSONObject(i) ?: continue
        val cSrc = clip.optString("source").trim()
        val uri = MediaPathResolver.resolveInputUri(context, cSrc)
        val isImage = isImageSource(context, uri, cSrc, clip) || clip.has("freezeAtMs")
        val speedSegs = parseSpeedSegments(clip.optJSONArray("speedSegments"), "clips[$i]")
        val speed = if (speedSegs.isEmpty()) {
            clip.optDouble("speed", 1.0).toFloat().takeIf { !it.isNaN() && it > 0f }?.coerceIn(0.1f, 16f) ?: 1f
        } else {
            1f
        }
        val sMs = readOptionalMs(clip, "trimStartMs", "clipStartMs", "sourceStartMs", "startMs").coerceAtLeast(0L)
        val eMs = readOptionalMs(clip, "trimEndMs", "clipEndMs", "sourceEndMs", "endMs").let { explicitEnd ->
            when {
                explicitEnd > 0L -> explicitEnd
                clip.has("durationMs") && !clip.isNull("durationMs") -> sMs + clip.optLong("durationMs", 0L)
                else -> -1L
            }
        }
        val durMs = if (isImage) {
            clip.optLong("durationMs", DEFAULT_IMAGE_DURATION_MS).coerceAtLeast(100L)
        } else {
            resolveEffectiveDurationMs(context, uri, clip, sMs, eMs, speed, speedSegs).coerceAtLeast(100L)
        }
        val maxAvail = if (isImage) {
            0L
        } else {
            val totalSrc = probeMediaDurationMs(context, uri)
            if (totalSrc > sMs) ((totalSrc - sMs) / speed.toDouble()).toLong() else durMs
        }
        val incomingTrans = if (i > 0) {
            TransitionTimelinePlanner.parseTransition(clip.opt("transition"), "clips[$i].transition")
                ?: TransitionTimelinePlanner.parseTransition(clipsJson.optJSONObject(i - 1)?.opt("transitionOut"), "clips[${i - 1}].transitionOut")
        } else {
            null
        }
        inputs.add(
            StudioWorkflowTools.BeatSyncClipInput(
                index = i,
                durationMs = durMs,
                gapMs = clip.optLong("gapMs", 0L).coerceAtLeast(0L),
                incomingOverlapMs = incomingTrans?.durationMs ?: 0L,
                currentSpeed = speed,
                maxAvailableDurationMs = maxAvail,
                isImage = isImage,
            ),
        )
    }

    val plan = StudioWorkflowTools.planBeatSnaps(
        clips = inputs,
        beatsMs = beatsMs,
        onsetsMs = onsetsMs,
        cutOn = bs.optString("cutOn", "beat"),
        beatsPerBar = bs.optInt("beatsPerBar", 4),
        offsetMs = trackStartOffset,
        maxShiftMs = bs.optLong("maxShiftMs", 450L).coerceIn(50L, 2500L),
        mode = bs.optString("mode", "trim"),
        startClip = bs.optInt("startClip", 0),
        endClip = bs.optInt("endClip", (inputs.size - 2).coerceAtLeast(0)),
    )

    for (adj in plan.adjustments) {
        val clip = clipsJson.optJSONObject(adj.clipIndex) ?: continue
        if (adj.appliedMode == "speed") {
            clip.put("speed", adj.newSpeed.toDouble())
        } else {
            val cSrc = clip.optString("source").trim()
            val uri = MediaPathResolver.resolveInputUri(context, cSrc)
            val isImage = isImageSource(context, uri, cSrc, clip) || clip.has("freezeAtMs")
            if (isImage) {
                clip.put("durationMs", adj.newDurationMs)
            } else {
                val sMs = readOptionalMs(clip, "trimStartMs", "clipStartMs", "sourceStartMs", "startMs").coerceAtLeast(0L)
                val speed = clip.optDouble("speed", 1.0).toDouble().coerceIn(0.1, 16.0)
                val newSrcEnd = sMs + (adj.newDurationMs * speed).toLong().coerceAtLeast(100L)
                clip.remove("trimEndMs")
                clip.remove("clipEndMs")
                clip.remove("sourceEndMs")
                clip.put("endMs", newSrcEnd)
                clip.remove("durationMs")
            }
        }
    }
    return plan.toJson(bpm)
}

internal fun VideoComposeEngine.jsonLongList(arr: JSONArray?): List<Long> {
    if (arr == null || arr.length() == 0) return emptyList()
    val out = ArrayList<Long>(arr.length())
    for (i in 0 until arr.length()) out.add(arr.optLong(i, 0L))
    return out
}

/**
 * Renders exact single-frame PNG snapshots at arbitrary timeline timestamps [timestampsMs] by
 * exporting only the minimal active micro-window (~180-600ms) around each timestamp via Media3
 * `Transformer` + `FrameExtractor` (takes ~0.5-1.5s instead of encoding a multi-minute film).
 */
internal fun VideoComposeEngine.renderCompositionSnapshots(
    context: Context,
    spec: JSONObject,
    clipsJson: JSONArray,
    outputSpec: JSONObject,
    timestampsMs: List<Long>,
    cropSpec: Any?,
    buildStrip: Boolean,
    measureLuma: Boolean,
    maxWidth: Int,
    outputDirRaw: String?,
    outputPathRaw: String? = null,
): JSONObject {
    val dryBmps = ArrayList<Bitmap>()
    val dryTemps = ArrayList<File>()
    val plan = try {
        buildComposition(
            context = context,
            spec = spec,
            clipsJson = clipsJson,
            outputSpec = outputSpec,
            overlayBitmaps = dryBmps,
            tempFiles = dryTemps,
            effectiveVideoMime = MimeTypes.VIDEO_H264,
        ).timelinePlan
    } finally {
        recycleBitmaps(dryBmps)
        deleteTempFiles(dryTemps)
    }

    val projectCanvas = resolveInitialCanvasSize(context, clipsJson, outputSpec)
    val outDir = MediaPathResolver.resolveOutputDir(context, outputDirRaw, "snapshots")
    val framesOut = JSONArray()
    val stripTiles = ArrayList<Pair<Long, Bitmap>>()
    var nearBlackCount = 0
    fun stripTrimAliases(obj: JSONObject) {
        obj.remove("trimStartMs")
        obj.remove("trimEndMs")
        obj.remove("clipStartMs")
        obj.remove("clipEndMs")
        obj.remove("sourceStartMs")
        obj.remove("sourceEndMs")
    }
    fun effectiveClipSpeed(obj: JSONObject): Double {
        val s = obj.optDouble("speed", 1.0)
        return if (s.isNaN() || s.isInfinite() || s <= 0.0) 1.0 else s.coerceIn(0.1, 16.0)
    }

    for ((idx, reqMs) in timestampsMs.withIndex()) {
        val tMs = reqMs.coerceIn(0L, (plan.totalDurationMs - 1L).coerceAtLeast(0L))
        val activeWindow = plan.windows.firstOrNull { tMs in it.startMs..it.endMs }
        val microSpec = JSONObject(spec.toString())
        microSpec.remove("audioTracks")
        microSpec.remove("audio")
        microSpec.remove("beatSync")
        val microClips = JSONArray()
        val windowOriginMs: Long
        val sampleOffsetMs: Long

        if (activeWindow != null) {
            val outIdx = activeWindow.boundaryIndex - 1
            val inIdx = activeWindow.boundaryIndex
            val outSlot = plan.slots[outIdx]
            val inSlot = plan.slots[inIdx]
            val origOutClip = clipsJson.getJSONObject(outIdx)
            val outClip = JSONObject(origOutClip.toString()).apply {
                put("removeAudio", true)
                remove("gapMs")
                remove("atMs")
                remove("transition")
                remove("transitionOut")
                stripTrimAliases(this)
                val localStart = (activeWindow.startMs - outSlot.timelineStartMs).coerceAtLeast(0L)
                val winDur = (activeWindow.durationMs + 120L).coerceAtLeast(250L)
                if (optBoolean("isImage", false) || has("freezeAtMs") || isImageSource(context, MediaPathResolver.resolveInputUri(context, optString("source").trim()), optString("source").trim(), this)) {
                    put("durationMs", winDur)
                } else {
                    val spd = effectiveClipSpeed(this)
                    val baseIn = outSlot.srcInMs
                    val srcStart = baseIn + (localStart * spd).roundToLong()
                    val srcDur = (winDur * spd).roundToLong().coerceAtLeast(100L)
                    put("startMs", srcStart)
                    put("endMs", srcStart + srcDur)
                    remove("durationMs")
                }
            }
            val inClip = JSONObject(clipsJson.getJSONObject(inIdx).toString()).apply {
                put("removeAudio", true)
                remove("gapMs")
                remove("atMs")
                remove("transitionOut")
                if ((!has("transition") || isNull("transition")) && origOutClip.has("transitionOut") && !origOutClip.isNull("transitionOut")) {
                    put("transition", origOutClip.get("transitionOut"))
                }
                stripTrimAliases(this)
                val winDur = (activeWindow.durationMs + 120L).coerceAtLeast(250L)
                if (optBoolean("isImage", false) || has("freezeAtMs") || isImageSource(context, MediaPathResolver.resolveInputUri(context, optString("source").trim()), optString("source").trim(), this)) {
                    put("durationMs", winDur)
                } else {
                    val spd = effectiveClipSpeed(this)
                    val baseIn = inSlot.srcInMs
                    val srcDur = (winDur * spd).roundToLong().coerceAtLeast(100L)
                    put("startMs", baseIn)
                    put("endMs", baseIn + srcDur)
                    remove("durationMs")
                }
            }
            microClips.put(outClip)
            microClips.put(inClip)
            windowOriginMs = activeWindow.startMs
            sampleOffsetMs = (tMs - activeWindow.startMs).coerceAtLeast(0L)
        } else {
            val slot = plan.slots.lastOrNull { tMs >= it.timelineStartMs && tMs <= it.timelineEndMs }
                ?: plan.slots.minByOrNull { abs(it.timelineStartMs - tMs) }
                ?: plan.slots.first()
            val localOffset = (tMs - slot.timelineStartMs).coerceAtLeast(0L)
            val singleClip = JSONObject(clipsJson.getJSONObject(slot.clipIndex).toString()).apply {
                put("removeAudio", true)
                remove("gapMs")
                remove("atMs")
                remove("transition")
                remove("transitionOut")
                stripTrimAliases(this)
                val srcStr = optString("source").trim()
                val isImg = optBoolean("isImage", false) || has("freezeAtMs") ||
                    isImageSource(context, MediaPathResolver.resolveInputUri(context, srcStr), srcStr, this)
                if (isImg) {
                    put("durationMs", 180L)
                } else {
                    val spd = effectiveClipSpeed(this)
                    val baseIn = slot.srcInMs
                    val srcStart = baseIn + (localOffset * spd).roundToLong()
                    val srcDur = (180L * spd).roundToLong().coerceAtLeast(100L)
                    put("startMs", srcStart)
                    put("endMs", srcStart + srcDur)
                    remove("durationMs")
                }
            }
            microClips.put(singleClip)
            windowOriginMs = tMs
            sampleOffsetMs = 33L
        }

        // Pass the true global timeline origin into buildOverlayEffects so timecode, fadeIn/Out,
        // keyframes, and subtitles/karaoke evaluate at real global timeline PTS (`windowOriginMs + pts`),
        // while keeping startMs/endMs/keyframes intact.
        microSpec.put("__snapshotTimeOffsetMs", windowOriginMs)
        spec.optJSONArray("overlays")?.let { origOvs ->
            val activeOvs = JSONArray()
            for (oi in 0 until origOvs.length()) {
                val ov = origOvs.optJSONObject(oi) ?: continue
                val resolvedStart: Long
                val resolvedEnd: Long
                if (ov.has("attachToClip") && !ov.isNull("attachToClip")) {
                    val (aS, aE) = TransitionTimelinePlanner.resolveAttachedOverlayWindow(
                        attachToClip = ov.optInt("attachToClip", 0),
                        offsetMs = ov.optLong("offsetMs", 0L),
                        durationMs = if (ov.has("durationMs") && !ov.isNull("durationMs")) ov.optLong("durationMs", 0L) else null,
                        anchorTo = ov.optString("anchorTo", "start"),
                        slots = plan.slots,
                    )
                    resolvedStart = aS
                    resolvedEnd = aE
                } else {
                    resolvedStart = if (ov.has("startMs") && !ov.isNull("startMs")) ov.optLong("startMs", 0L) else 0L
                    resolvedEnd = when {
                        ov.has("endMs") && !ov.isNull("endMs") -> ov.optLong("endMs", plan.totalDurationMs)
                        ov.has("durationMs") && !ov.isNull("durationMs") -> resolvedStart + ov.optLong("durationMs", 0L).coerceAtLeast(0L)
                        else -> plan.totalDurationMs
                    }
                }
                if (tMs !in resolvedStart..resolvedEnd) continue
                val copy = JSONObject(ov.toString()).apply {
                    remove("attachToClip")
                    remove("offsetMs")
                    remove("anchorTo")
                    remove("durationMs")
                    put("startMs", resolvedStart)
                    put("endMs", resolvedEnd)
                }
                activeOvs.put(copy)
            }
            microSpec.put("overlays", activeOvs)
        }

        microSpec.put("clips", microClips)
        val microOutSpec = JSONObject(outputSpec.toString()).apply {
            put("container", "mp4")
            put("videoMime", "h264")
            if (!has("width") || isNull("width")) put("width", projectCanvas.width)
            if (!has("height") || isNull("height")) put("height", projectCanvas.height)
            remove("resumeFromPath")
            remove("previewOnly")
            remove("mp4EditListTrim")
        }
        val tmpMp4 = File(context.cacheDir, "pi-snap-${System.nanoTime()}_$idx.mp4")
        val snapBmps = ArrayList<Bitmap>()
        val snapTemps = ArrayList<File>()
        try {
            val built = buildComposition(
                context = context,
                spec = microSpec,
                clipsJson = microClips,
                outputSpec = microOutSpec,
                overlayBitmaps = snapBmps,
                tempFiles = snapTemps,
                effectiveVideoMime = MimeTypes.VIDEO_H264,
            )
            runBlockingMicroExport(context, built, microOutSpec, tmpMp4)
            val verified = StudioWorkflowTools.extractSampleAndVerifyFrames(
                context = context,
                videoFile = tmpMp4,
                timestampsMs = listOf(sampleOffsetMs),
                cropSpec = cropSpec,
                buildStrip = false,
                measureLuma = measureLuma,
                maxWidth = maxWidth,
                outputDirRaw = outDir.absolutePath,
            )
            val frameEntry = verified.optJSONArray("frames")?.optJSONObject(0)
            if (frameEntry != null) {
                if (timestampsMs.size == 1 && !outputPathRaw.isNullOrBlank()) {
                    val srcFile = File(frameEntry.optString("hostPath"))
                    if (srcFile.isFile) {
                        val dstFile = MediaPathResolver.resolveOutputFile(context, outputPathRaw, "snapshot.png")
                        dstFile.parentFile?.mkdirs()
                        if (srcFile.canonicalPath != dstFile.canonicalPath) {
                            srcFile.copyTo(dstFile, overwrite = true)
                            runCatching { srcFile.delete() }
                        }
                        frameEntry.put("path", MediaPathResolver.toGuestPath(context, dstFile))
                        frameEntry.put("hostPath", dstFile.absolutePath)
                        frameEntry.put("bytes", dstFile.length())
                    }
                }
                val microActualMs = frameEntry.optLong("actualMs", sampleOffsetMs).coerceAtLeast(0L)
                frameEntry.put("actualMs", windowOriginMs + microActualMs)
                frameEntry.put("requestedMs", reqMs)
                frameEntry.put("timelineMs", tMs)
                framesOut.put(frameEntry)
                if (verified.optInt("nearBlackCount", 0) > 0) nearBlackCount++
                if (buildStrip) {
                    val hostP = frameEntry.optString("hostPath")
                    val bmp = BitmapFactory.decodeFile(hostP)
                    if (bmp != null) stripTiles.add(tMs to bmp)
                }
            }
        } finally {
            recycleBitmaps(snapBmps)
            deleteTempFiles(snapTemps)
            runCatching { if (tmpMp4.exists()) tmpMp4.delete() }
        }
    }

    var stripPath: String? = null
    if (buildStrip && stripTiles.isNotEmpty()) {
        try {
            val stripFile = File(outDir, "snapshot_strip_${System.currentTimeMillis()}.jpg")
            // Reuse uniform strip via simple canvas stitch
            val tileW = stripTiles.maxOf { it.second.width }.coerceAtMost(320)
            val tileH = (tileW.toDouble() * stripTiles.first().second.height / stripTiles.first().second.width.coerceAtLeast(1)).roundToInt().coerceAtLeast(32)
            val cols = minOf(stripTiles.size, 6)
            val rows = (stripTiles.size + cols - 1) / cols
            val sheet = Bitmap.createBitmap(cols * tileW, rows * tileH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.rgb(16, 16, 18))
            for ((i, pair) in stripTiles.withIndex()) {
                val col = i % cols
                val row = i / cols
                canvas.drawBitmap(pair.second, null, android.graphics.Rect(col * tileW, row * tileH, (col + 1) * tileW, (row + 1) * tileH), null)
            }
            stripFile.outputStream().buffered().use { sheet.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            sheet.recycle()
            stripPath = MediaPathResolver.toGuestPath(context, stripFile)
        } finally {
            for ((_, b) in stripTiles) runCatching { if (!b.isRecycled) b.recycle() }
        }
    }

    return JSONObject().apply {
        put("snapshot", true)
        put("mode", "snapshot")
        put("status", "completed")
        put("count", framesOut.length())
        put("frames", framesOut)
        framesOut.optJSONObject(0)?.let { first ->
            first.optString("path").takeIf { it.isNotBlank() }?.let { put("path", it) }
            first.optString("hostPath").takeIf { it.isNotBlank() }?.let { put("hostPath", it) }
            if (first.has("width")) put("width", first.optInt("width"))
            if (first.has("height")) put("height", first.optInt("height"))
            if (first.has("bytes")) put("bytes", first.optLong("bytes"))
            if (first.has("requestedMs")) put("requestedMs", first.optLong("requestedMs"))
        }
        if (stripPath != null) put("stripPath", stripPath)
        if (measureLuma) put("nearBlackCount", nearBlackCount)
        put("timeline", plan.toJson())
    }
}

internal fun VideoComposeEngine.runBlockingMicroExport(
    context: Context,
    built: CompositionBuildResult,
    outputSpec: JSONObject,
    outFile: File,
) {
    val latch = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>(null)
    val activeTransformer = AtomicReference<Transformer?>(null)
    transformerHandler.post {
        try {
            val tb = buildTransformerBuilder(
                appContext = context,
                outputSpec = outputSpec,
                built = built,
                container = PiMuxerFactory.OutputContainer.MP4,
                effectiveVideoMime = MimeTypes.VIDEO_H264,
                effectiveAudioMime = null,
                hasTwoPassAudio = false,
            )
            val t = tb.addListener(
                object : Transformer.Listener {
                    override fun onCompleted(c: Composition, r: ExportResult) {
                        activeTransformer.set(null)
                        latch.countDown()
                    }
                    override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                        activeTransformer.set(null)
                        failure.set(e)
                        latch.countDown()
                    }
                },
            ).build()
            activeTransformer.set(t)
            t.start(built.composition, outFile.absolutePath)
        } catch (err: Throwable) {
            activeTransformer.set(null)
            failure.set(err)
            latch.countDown()
        }
    }
    if (!latch.await(45L, TimeUnit.SECONDS)) {
        val cancelDone = CountDownLatch(1)
        transformerHandler.post {
            activeTransformer.getAndSet(null)?.let { runCatching { it.cancel() } }
            cancelDone.countDown()
        }
        cancelDone.await(3L, TimeUnit.SECONDS)
        throw RuntimeException("snapshot 微窗口渲染超时（45s）")
    }
    failure.get()?.let { throw it }
}

/**
 * Exports a companion mastered audio stem (`wav` / `m4a` / `aac` / `ogg`) directly from the
 * finished video file's mastered audio track via official Media3 `ExperimentalAnalyzerModeFactory`
 * (for WAV) or audio-only `Transformer` (for m4a/aac/ogg).
 */
internal fun VideoComposeEngine.exportCompanionAudioStem(
    context: Context,
    renderedMediaFile: File,
    cfg: ExportAudioConfig,
): JSONObject {
    val uri = Uri.fromFile(renderedMediaFile)
    val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
        .setRemoveVideo(true)
        .build()
    val seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        .addItem(item)
        .build()
    val durMs: Long
    if (cfg.container == PiMuxerFactory.OutputContainer.WAV) {
        durMs = MediaAnalyzerEngine.exportCompositionToWav(
            context = context,
            sequences = listOf(seq),
            compositionAudioProcessors = emptyList(),
            outputFile = cfg.outFile,
        )
    } else {
        val comp = Composition.Builder(listOf(seq)).build()
        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val resultRef = AtomicReference<ExportResult?>(null)
        val activeTransformer = AtomicReference<Transformer?>(null)
        val (_, audioMime) = PiMuxerFactory.resolveEffectiveMimes(cfg.container, null, null)
        transformerHandler.post {
            try {
                val tb = Transformer.Builder(context)
                    .setLooper(transformerThread.looper)
                    .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(cfg.container))
                if (audioMime != null) tb.setAudioMimeType(audioMime)
                val t = tb.addListener(
                    object : Transformer.Listener {
                        override fun onCompleted(c: Composition, r: ExportResult) {
                            activeTransformer.set(null)
                            resultRef.set(r)
                            latch.countDown()
                        }
                        override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                            activeTransformer.set(null)
                            failure.set(e)
                            latch.countDown()
                        }
                    },
                ).build()
                activeTransformer.set(t)
                t.start(comp, cfg.outFile.absolutePath)
            } catch (err: Throwable) {
                activeTransformer.set(null)
                failure.set(err)
                latch.countDown()
            }
        }
        if (!latch.await(120L, TimeUnit.SECONDS)) {
            val cancelDone = CountDownLatch(1)
            transformerHandler.post {
                activeTransformer.getAndSet(null)?.let { runCatching { it.cancel() } }
                cancelDone.countDown()
            }
            cancelDone.await(3L, TimeUnit.SECONDS)
            throw RuntimeException("伴随音频导出超时（120s）")
        }
        failure.get()?.let { throw it }
        durMs = resultRef.get()?.durationMs?.takeIf { it >= 0L } ?: 0L
    }
    return JSONObject().apply {
        put("format", cfg.format)
        put("container", cfg.container.id)
        put("path", MediaPathResolver.toGuestPath(context, cfg.outFile))
        put("hostPath", cfg.outFile.absolutePath)
        put("bytes", cfg.outFile.length())
        put("durationMs", durMs)
    }
}

internal fun VideoComposeEngine.hasAnyAutoDuckRequest(spec: JSONObject): Boolean {
    val tracks = spec.optJSONArray("audioTracks") ?: return false
    for (i in 0 until tracks.length()) {
        val t = tracks.optJSONObject(i) ?: continue
        val raw = t.opt("autoDuck")
        if (raw is Boolean && raw) return true
        if (raw is JSONObject) return true
        if (raw is String && raw.trim().isNotEmpty() && !raw.equals("false", true) && !raw.equals("none", true)) return true
    }
    return false
}

internal fun VideoComposeEngine.findFirstAutoDuckConfig(spec: JSONObject): JSONObject {
    val tracks = spec.optJSONArray("audioTracks") ?: return JSONObject()
    for (i in 0 until tracks.length()) {
        val t = tracks.optJSONObject(i) ?: continue
        t.optJSONObject("autoDuck")?.let { return it }
    }
    return JSONObject()
}

/**
 * Checks via Android's [MediaMetadataRetriever] whether [uri] actually contains an audio track.
 * Note: AOSP returns `"yes"` when present and `null` (not `"no"`) when absent — so if the
 * container is a valid video (`HAS_VIDEO == "yes"`) with `HAS_AUDIO != "yes"`, it is video-only
 * (e.g. `shader_render` / `web_render` output) and must be treated as silence in audio-only passes.
 */
internal fun VideoComposeEngine.probeHasAudioTrack(context: Context, uri: Uri): Boolean {
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(context, uri)
        val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
        if (hasAudio.equals("yes", ignoreCase = true)) return true
        val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
        if (hasVideo.equals("yes", ignoreCase = true)) return false
        true
    } catch (_: Throwable) {
        true
    } finally {
        runCatching { mmr.release() }
    }
}

internal fun VideoComposeEngine.buildPrimaryAudioOnlySequenceForAnalysis(context: Context, clipsJson: JSONArray): EditedMediaItemSequence? {
    val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
    var added = 0
    for (i in 0 until clipsJson.length()) {
        val clip = clipsJson.optJSONObject(i) ?: continue
        val source = clip.optString("source").trim()
        if (source.isEmpty()) continue
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val isImage = isImageSource(context, uri, source, clip) || clip.has("freezeAtMs")
        val removeAudio = clip.optBoolean("removeAudio", false)
        val gapMs = clip.optLong("gapMs", 0L).coerceAtLeast(0L)
        val hasAudio = !isImage && !removeAudio && probeHasAudioTrack(context, uri)
        if (isImage || removeAudio || !hasAudio) {
            val dur = if (isImage) {
                clip.optLong("durationMs", DEFAULT_IMAGE_DURATION_MS).coerceAtLeast(100L)
            } else {
                val speed = clip.optDouble("speed", 1.0).toFloat().takeIf { !it.isNaN() && it > 0f } ?: 1f
                val sMs = if (clip.has("startMs")) clip.optLong("startMs", -1L) else -1L
                val eMs = when {
                    clip.has("endMs") -> clip.optLong("endMs", -1L)
                    clip.has("durationMs") -> (if (sMs >= 0L) sMs else 0L) + clip.optLong("durationMs", 0L)
                    else -> -1L
                }
                resolveEffectiveDurationMs(context, uri, clip, sMs, eMs, speed).coerceAtLeast(100L)
            }
            seqBuilder.addGap((gapMs + dur) * 1000L)
            continue
        }
        if (gapMs > 0L) seqBuilder.addGap(gapMs * 1000L)
        val itemBuilder = MediaItem.Builder().setUri(uri)
        validateAndApplyClipping(itemBuilder, clip, "clips[$i]", rejectForImage = false, allowDurationAsEnd = true)
        val edited = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveVideo(true)
            .build()
        seqBuilder.addItem(edited)
        added++
    }
    return if (added > 0) seqBuilder.build() else null
}

