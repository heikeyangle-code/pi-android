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

internal fun VideoComposeEngine.parseNdcCoord(obj: JSONObject, key: String, defaultValue: Double, label: String): Float {
    if (!obj.has(key) || obj.isNull(key)) return defaultValue.toFloat()
    val v = obj.optDouble(key, Double.NaN)
    if (v.isNaN() || v < -1.001 || v > 1.001) {
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "$label.$key=$v 超出 Media3 NDC 坐标系范围 [-1.0, 1.0]（x: -1左..0中..+1右；y: -1底..0中..+1顶；贴边请配合 overlayAnchorX/overlayAnchorY）。",
            ),
        )
    }
    return v.toFloat().coerceIn(-1f, 1f)
}

internal fun VideoComposeEngine.parseStaticOverlaySettings(
    spec: JSONObject,
    defaultScale: Double,
    defaultY: Double = 0.0,
    defaultOverlayAnchorY: Double = 0.0,
    label: String = "overlay",
    targetOutSize: Size? = null,
    safeArea: RichTextTypography.SafeAreaMargins? = null,
): StaticOverlaySettings {
    val defaultS = spec.optDouble("scale", defaultScale).toFloat().coerceIn(0.05f, 4f)
    val scaleX = if (spec.has("scaleX")) spec.optDouble("scaleX", defaultS.toDouble()).toFloat().coerceIn(0.05f, 4f) else defaultS
    val scaleY = if (spec.has("scaleY")) spec.optDouble("scaleY", defaultS.toDouble()).toFloat().coerceIn(0.05f, 4f) else defaultS
    val anchorStr = spec.optString("anchor").trim()
    val bgX: Float
    val bgY: Float
    val ovX: Float
    val ovY: Float
    if (anchorStr.isNotEmpty()) {
        val (inX, inY) = RichTextTypography.parseInsetPx(spec)
        val canvasW = targetOutSize?.width ?: 1080
        val canvasH = targetOutSize?.height ?: 1920
        val placed = RichTextTypography.computeAnchorNdcPlacement(
            anchor = anchorStr,
            insetXPx = inX,
            insetYPx = inY,
            canvasW = canvasW,
            canvasH = canvasH,
            safeArea = safeArea,
        )
        bgX = if (spec.has("x") && !spec.isNull("x")) parseNdcCoord(spec, "x", placed.bgX.toDouble(), label) else placed.bgX
        bgY = if (spec.has("y") && !spec.isNull("y")) parseNdcCoord(spec, "y", placed.bgY.toDouble(), label) else placed.bgY
        ovX = if (spec.has("overlayAnchorX") && !spec.isNull("overlayAnchorX")) parseNdcCoord(spec, "overlayAnchorX", placed.ovX.toDouble(), label) else placed.ovX
        ovY = if (spec.has("overlayAnchorY") && !spec.isNull("overlayAnchorY")) parseNdcCoord(spec, "overlayAnchorY", placed.ovY.toDouble(), label) else placed.ovY
    } else {
        var rawBgX = parseNdcCoord(spec, "x", 0.0, label)
        var rawBgY = parseNdcCoord(spec, "y", defaultY, label)
        if (safeArea != null && targetOutSize != null && targetOutSize.width > 0 && targetOutSize.height > 0) {
            val minX = (-1f + 2f * safeArea.leftPx / targetOutSize.width.toFloat()).coerceIn(-1f, 0f)
            val maxX = (1f - 2f * safeArea.rightPx / targetOutSize.width.toFloat()).coerceIn(0f, 1f)
            val minY = (-1f + 2f * safeArea.bottomPx / targetOutSize.height.toFloat()).coerceIn(-1f, 0f)
            val maxY = (1f - 2f * safeArea.topPx / targetOutSize.height.toFloat()).coerceIn(0f, 1f)
            rawBgX = rawBgX.coerceIn(minX, maxX)
            rawBgY = rawBgY.coerceIn(minY, maxY)
        }
        bgX = rawBgX
        bgY = rawBgY
        ovX = parseNdcCoord(spec, "overlayAnchorX", 0.0, label)
        ovY = parseNdcCoord(spec, "overlayAnchorY", defaultOverlayAnchorY, label)
    }
    return StaticOverlaySettings.Builder()
        .setBackgroundFrameAnchor(bgX, bgY)
        .setOverlayFrameAnchor(ovX, ovY)
        .setScale(scaleX, scaleY)
        .setAlphaScale(spec.optDouble("alpha", 1.0).toFloat().coerceIn(0f, 1f))
        .setRotationDegrees(spec.optDouble("rotation", 0.0).toFloat())
        .setHdrLuminanceMultiplier(spec.optDouble("hdrLuminanceMultiplier", 1.0).toFloat().coerceIn(0.1f, 10f))
        .build()
}

internal fun VideoComposeEngine.parseOverlayKeyframes(
    spec: JSONObject,
    base: StaticOverlaySettings,
    label: String = "overlay",
): List<OverlayKeyframe> {
    val arr = spec.optJSONArray("keyframes") ?: return emptyList()
    if (arr.length() == 0) return emptyList()
    val list = ArrayList<OverlayKeyframe>(arr.length())
    for (i in 0 until arr.length()) {
        val k = arr.optJSONObject(i) ?: continue
        val kfLabel = "$label.keyframes[$i]"
        val tMs = k.optLong("timeMs", 0L).coerceAtLeast(0L)
        val s = k.optDouble("scale", base.scale.first.toDouble()).toFloat().coerceIn(0.05f, 4f)
        val easing = k.optString("easing", "linear").trim().ifEmpty { "linear" }
        if (!AudioDspMath.isValidEasingSpec(easing)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$kfLabel.easing 不支持：'$easing'。"))
        }
        list.add(
            OverlayKeyframe(
                timeUs = tMs * 1000L,
                x = parseNdcCoord(k, "x", base.backgroundFrameAnchor.first.toDouble(), kfLabel),
                y = parseNdcCoord(k, "y", base.backgroundFrameAnchor.second.toDouble(), kfLabel),
                scaleX = if (k.has("scaleX")) k.optDouble("scaleX", s.toDouble()).toFloat().coerceIn(0.05f, 4f) else s,
                scaleY = if (k.has("scaleY")) k.optDouble("scaleY", s.toDouble()).toFloat().coerceIn(0.05f, 4f) else s,
                alpha = k.optDouble("alpha", base.alphaScale.toDouble()).toFloat().coerceIn(0f, 1f),
                rotation = k.optDouble("rotation", base.rotationDegrees.toDouble()).toFloat(),
                easing = easing,
            ),
        )
    }
    return list.sortedBy { it.timeUs }
}

internal fun VideoComposeEngine.evaluateDynamicOverlaySettings(
    presentationTimeUs: Long,
    base: StaticOverlaySettings,
    hidden: StaticOverlaySettings,
    startUs: Long,
    endUs: Long,
    fadeInUs: Long,
    fadeOutUs: Long,
    keyframes: List<OverlayKeyframe>,
): OverlaySettings {
    if (startUs >= 0L && presentationTimeUs < startUs) return hidden
    if (endUs >= 0L && presentationTimeUs > endUs) return hidden

    var x = base.backgroundFrameAnchor.first
    var y = base.backgroundFrameAnchor.second
    var scaleX = base.scale.first
    var scaleY = base.scale.second
    var alpha = base.alphaScale
    var rotation = base.rotationDegrees

    if (keyframes.isNotEmpty()) {
        val first = keyframes.first()
        val last = keyframes.last()
        when {
            presentationTimeUs <= first.timeUs -> {
                x = first.x; y = first.y; scaleX = first.scaleX; scaleY = first.scaleY
                alpha = first.alpha; rotation = first.rotation
            }
            presentationTimeUs >= last.timeUs -> {
                x = last.x; y = last.y; scaleX = last.scaleX; scaleY = last.scaleY
                alpha = last.alpha; rotation = last.rotation
            }
            else -> {
                for (idx in 0 until keyframes.size - 1) {
                    val a = keyframes[idx]
                    val b = keyframes[idx + 1]
                    if (presentationTimeUs in a.timeUs..b.timeUs) {
                        val span = (b.timeUs - a.timeUs).coerceAtLeast(1L).toDouble()
                        val rawF = ((presentationTimeUs - a.timeUs).toDouble() / span).coerceIn(0.0, 1.0)
                        val f = AudioDspMath.evaluateEasing(rawF, b.easing).toFloat()
                        x = a.x + (b.x - a.x) * f
                        y = a.y + (b.y - a.y) * f
                        scaleX = (a.scaleX + (b.scaleX - a.scaleX) * f).coerceIn(0.02f, 8f)
                        scaleY = (a.scaleY + (b.scaleY - a.scaleY) * f).coerceIn(0.02f, 8f)
                        alpha = (a.alpha + (b.alpha - a.alpha) * f).coerceIn(0f, 1f)
                        rotation = a.rotation + (b.rotation - a.rotation) * f
                        break
                    }
                }
            }
        }
    }

    if (fadeInUs > 0L) {
        val origin = if (startUs >= 0L) startUs else 0L
        val elapsed = presentationTimeUs - origin
        if (elapsed < fadeInUs) {
            alpha *= (elapsed.coerceAtLeast(0L).toFloat() / fadeInUs.toFloat()).coerceIn(0f, 1f)
        }
    }
    if (fadeOutUs > 0L && endUs > 0L) {
        val remaining = endUs - presentationTimeUs
        if (remaining < fadeOutUs) {
            alpha *= (remaining.coerceAtLeast(0L).toFloat() / fadeOutUs.toFloat()).coerceIn(0f, 1f)
        }
    }

    return StaticOverlaySettings.Builder()
        .setBackgroundFrameAnchor(x, y)
        .setOverlayFrameAnchor(base.overlayFrameAnchor.first, base.overlayFrameAnchor.second)
        .setScale(scaleX, scaleY)
        .setAlphaScale(alpha.coerceIn(0f, 1f))
        .setRotationDegrees(rotation)
        .setHdrLuminanceMultiplier(base.hdrLuminanceMultiplier)
        .build()
}

internal fun VideoComposeEngine.buildTrackOverlayEvaluator(
    spec: JSONObject,
    defaultScale: Double,
    label: String,
): (Long) -> OverlaySettings {
    val visibleSettings = parseStaticOverlaySettings(spec, defaultScale = defaultScale)
    val keyframes = parseOverlayKeyframes(spec, visibleSettings)
    val hasStart = spec.has("startMs")
    val hasEnd = spec.has("endMs")
    val startMs = if (hasStart) spec.optLong("startMs", -1L) else -1L
    val endMs = if (hasEnd) spec.optLong("endMs", -1L) else -1L
    if (hasStart && startMs < 0L) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.startMs 不能小于 0。"))
    }
    if (hasEnd && endMs < 0L) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.endMs 不能小于 0。"))
    }
    if (hasStart && hasEnd && endMs < startMs) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 时间窗无效：endMs($endMs) 必须大于等于 startMs($startMs)。"),
        )
    }
    val startUs = if (hasStart) startMs * 1000L else -1L
    val endUs = if (hasEnd) endMs * 1000L else -1L
    val fadeInUs = spec.optLong("fadeInMs", 0L).coerceAtLeast(0L) * 1000L
    val fadeOutUs = spec.optLong("fadeOutMs", 0L).coerceAtLeast(0L) * 1000L
    val isDynamic = startUs >= 0L || endUs >= 0L || fadeInUs > 0L || fadeOutUs > 0L || keyframes.isNotEmpty()
    if (!isDynamic) return { visibleSettings }
    val hiddenSettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    return { presentationTimeUs ->
        evaluateDynamicOverlaySettings(
            presentationTimeUs, visibleSettings, hiddenSettings,
            startUs, endUs, fadeInUs, fadeOutUs, keyframes,
        )
    }
}

/**
 * Loads a custom `.ttf`/`.otf`/`.ttc` typeface with explicit `.ttc` face index, variable-font
 * variation settings, and strict validation — unlike bare `Typeface.createFromFile()` which
 * silently returns `Typeface.DEFAULT` on parse failures on API 28+.
 */
internal fun VideoComposeEngine.loadOptionalTypefaceImpl(context: Context, spec: JSONObject, label: String): Typeface? {
    val rawPath = if (spec.isNull("fontPath")) "" else spec.optString("fontPath").trim()
    if (rawPath.isEmpty()) return null
    val file = try {
        MediaPathResolver.resolveExistingFile(context, rawPath)
    } catch (err: DeviceActionException) {
        // Also resolve bare system font names like "NotoSerifCJK-Regular.ttc" or "MiSansVF.ttf".
        val isBareFontName = err.denial.code == DeviceDenial.NOT_FOUND &&
            !rawPath.contains('/') &&
            !rawPath.contains('\\') &&
            rawPath != "." &&
            rawPath != ".."
        if (!isBareFontName) throw err
        val foundSystem = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts")
            .map { File(it, rawPath) }
            .firstOrNull { it.isFile && it.canRead() && it.length() > 0L }
        foundSystem ?: throw err
    }
    if (!file.canRead() || file.length() <= 0L) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.fontPath 字体文件为空或不可读：$rawPath"),
        )
    }
    val isTtc = file.extension.equals("ttc", ignoreCase = true) || file.extension.equals("otc", ignoreCase = true)
    val hasExplicitTtcIndex = spec.has("fontTtcIndex") && !spec.isNull("fontTtcIndex")
    val explicitTtcIndex = if (hasExplicitTtcIndex) spec.optInt("fontTtcIndex", 0).coerceAtLeast(0) else -1
    val variationSettings = if (spec.isNull("fontVariationSettings")) {
        ""
    } else {
        spec.optString("fontVariationSettings").trim()
    }
    val fontWeight = if (spec.has("fontWeight") && !spec.isNull("fontWeight")) {
        spec.optInt("fontWeight", -1).takeIf { it in 100..1000 }
    } else {
        null
    }

    val loaded: Typeface? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fun buildModern(ttcIndex: Int?): Typeface? = runCatching {
                val fb = Font.Builder(file)
                if (ttcIndex != null && ttcIndex >= 0) fb.setTtcIndex(ttcIndex)
                if (variationSettings.isNotEmpty()) fb.setFontVariationSettings(variationSettings)
                if (fontWeight != null) fb.setWeight(fontWeight)
                val font = fb.build()
                val family = FontFamily.Builder(font).build()
                // Primary custom font renders all glyphs it defines; missing Emoji/symbols fall back cleanly.
                Typeface.CustomFallbackBuilder(family)
                    .setSystemFallback("sans-serif")
                    .build()
            }.getOrNull()

            if (hasExplicitTtcIndex) {
                buildModern(explicitTtcIndex)
            } else if (isTtc && file.name.contains("Noto", ignoreCase = true) && file.name.contains("CJK", ignoreCase = true)) {
                // Android system Noto*CJK*.ttc typically stores SC (Simplified Chinese) at index 2.
                buildModern(2) ?: buildModern(0)
            } else {
                buildModern(if (isTtc) 0 else null)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            fun buildLegacy(ttcIndex: Int?): Typeface? {
                val builder = Typeface.Builder(file)
                if (ttcIndex != null && ttcIndex >= 0) builder.setTtcIndex(ttcIndex)
                if (variationSettings.isNotEmpty()) builder.setFontVariationSettings(variationSettings)
                if (fontWeight != null) builder.setWeight(fontWeight)
                // Per official Android docs: passing null makes build() return null on failure
                // instead of silently substituting Typeface.DEFAULT!
                builder.setFallback(null)
                return builder.build()
            }
            if (hasExplicitTtcIndex) {
                buildLegacy(explicitTtcIndex)
            } else if (isTtc && file.name.contains("Noto", ignoreCase = true) && file.name.contains("CJK", ignoreCase = true)) {
                buildLegacy(2) ?: buildLegacy(0)
            } else {
                buildLegacy(if (isTtc) 0 else null)
            }
        } else {
            Typeface.createFromFile(file)
        }
    }.getOrElse { err ->
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.fontPath 字体文件加载失败（$rawPath）：${err.message ?: err.javaClass.simpleName}"),
        )
    }

    if (loaded == null || loaded === Typeface.DEFAULT) {
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "$label.fontPath 字体文件无法被 Android 解析（可能是损坏文件、WOFF/WOFF2 格式或无效 fontTtcIndex）：$rawPath",
            ),
        )
    }
    return loaded
}

internal fun VideoComposeEngine.evaluateMotionFractionImpl(presentationTimeUs: Long, durationUs: Long, easing: String): Float {
    if (durationUs <= 0L) return 1f
    val t = (presentationTimeUs.coerceAtLeast(0L).toDouble() / durationUs.toDouble()).coerceIn(0.0, 1.0)
    return AudioDspMath.evaluateEasing(t, easing).toFloat()
}

internal fun VideoComposeEngine.evaluateMotionParamsImpl(presentationTimeUs: Long, spec: ClipMotionSpec): MotionFrame {
    if (spec.keyframes.isNotEmpty()) {
        val kfs = spec.keyframes
        val first = kfs.first()
        val last = kfs.last()
        if (presentationTimeUs <= first.timeUs) {
            return MotionFrame(first.scale, first.tx, first.ty, first.rotationDeg)
        }
        if (presentationTimeUs >= last.timeUs) {
            return MotionFrame(last.scale, last.tx, last.ty, last.rotationDeg)
        }
        for (i in 0 until kfs.size - 1) {
            val a = kfs[i]
            val b = kfs[i + 1]
            if (presentationTimeUs in a.timeUs..b.timeUs) {
                val span = (b.timeUs - a.timeUs).coerceAtLeast(1L).toDouble()
                val raw = ((presentationTimeUs - a.timeUs).toDouble() / span).coerceIn(0.0, 1.0)
                val f = AudioDspMath.evaluateEasing(raw, b.easing).toFloat()
                return MotionFrame(
                    scale = (a.scale + (b.scale - a.scale) * f).coerceIn(0.1f, 8f),
                    tx = a.tx + (b.tx - a.tx) * f,
                    ty = a.ty + (b.ty - a.ty) * f,
                    rotationDeg = a.rotationDeg + (b.rotationDeg - a.rotationDeg) * f,
                )
            }
        }
    }
    val f = evaluateMotionFraction(presentationTimeUs, spec.durationUs, spec.easing)
    return MotionFrame(
        scale = (spec.fromScale + (spec.toScale - spec.fromScale) * f).coerceIn(0.1f, 8f),
        tx = spec.fromX + (spec.toX - spec.fromX) * f,
        ty = spec.fromY + (spec.toY - spec.fromY) * f,
        rotationDeg = spec.fromRotation + (spec.toRotation - spec.fromRotation) * f,
    )
}

internal fun VideoComposeEngine.parseClipMotionSpec(obj: JSONObject, defaultDurationMs: Long, label: String): ClipMotionSpec {
    val kfArr = obj.optJSONArray("keyframes")
    val keyframes = if (kfArr != null && kfArr.length() > 0) {
        val list = ArrayList<ClipMotionKeyframe>(kfArr.length())
        for (i in 0 until kfArr.length()) {
            val k = kfArr.optJSONObject(i) ?: continue
            val tMs = k.optLong("timeMs", 0L).coerceAtLeast(0L)
            val sc = k.optDouble("scale", 1.0).toFloat()
            if (sc.isNaN() || sc <= 0f) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.keyframes[$i].scale 必须大于 0。"))
            }
            val eas = k.optString("easing", "ease_in_out").trim().ifEmpty { "ease_in_out" }
            if (!AudioDspMath.isValidEasingSpec(eas)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.keyframes[$i].easing 不支持：'$eas'。"))
            }
            list.add(
                ClipMotionKeyframe(
                    timeUs = tMs * 1000L,
                    scale = sc.coerceIn(0.1f, 8f),
                    tx = k.optDouble("x", 0.0).toFloat().coerceIn(-2f, 2f),
                    ty = k.optDouble("y", 0.0).toFloat().coerceIn(-2f, 2f),
                    rotationDeg = k.optDouble("rotation", 0.0).toFloat(),
                    easing = eas,
                ),
            )
        }
        list.sortedBy { it.timeUs }
    } else {
        emptyList()
    }

    val fromScale = obj.optDouble("fromScale", 1.0).toFloat()
    val toScale = obj.optDouble("toScale", fromScale.toDouble()).toFloat()
    if (fromScale <= 0f || toScale <= 0f || fromScale.isNaN() || toScale.isNaN()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.fromScale/toScale 必须大于 0。"))
    }
    val durationMs = if (obj.has("durationMs")) {
        obj.optLong("durationMs", -1L)
    } else {
        defaultDurationMs.coerceAtLeast(100L)
    }
    if (durationMs <= 0L) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.durationMs 必须大于 0。"))
    }
    val easing = obj.optString("easing", "ease_in_out").trim()
    if (!AudioDspMath.isValidEasingSpec(easing)) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.easing 不支持：'$easing'（支持 linear / ease / ease_in / ease_out / ease_in_out / spring / bounce / cubic_bezier(x1,y1,x2,y2)）。"),
        )
    }
    return ClipMotionSpec(
        fromScale = fromScale.coerceIn(0.1f, 8f),
        toScale = toScale.coerceIn(0.1f, 8f),
        fromX = obj.optDouble("fromX", 0.0).toFloat().coerceIn(-2f, 2f),
        toX = obj.optDouble("toX", obj.optDouble("fromX", 0.0)).toFloat().coerceIn(-2f, 2f),
        fromY = obj.optDouble("fromY", 0.0).toFloat().coerceIn(-2f, 2f),
        toY = obj.optDouble("toY", obj.optDouble("fromY", 0.0)).toFloat().coerceIn(-2f, 2f),
        fromRotation = obj.optDouble("fromRotation", 0.0).toFloat(),
        toRotation = obj.optDouble("toRotation", obj.optDouble("fromRotation", 0.0)).toFloat(),
        durationUs = durationMs * 1000L,
        easing = easing,
        keyframes = keyframes,
    )
}

internal fun VideoComposeEngine.buildChannelMixingMatricesImpl(
    channelsMode: String?,
    balance: Float?,
    label: String = "audio",
): List<ChannelMixingMatrix> {
    val mode = channelsMode?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
        ?: if (balance != null && abs(balance) > 1e-4f) "stereo" else return emptyList()
    val b = (balance ?: 0f).coerceIn(-1f, 1f)
    val leftGain = (1f - b).coerceIn(0f, 1f)
    val rightGain = (1f + b).coerceIn(0f, 1f)
    val result = ArrayList<ChannelMixingMatrix>(6)
    when (mode) {
        "mono" -> {
            for (inCh in 1..6) {
                result.add(ChannelMixingMatrix.createForConstantPower(inCh, 1))
            }
        }
        "stereo" -> {
            result.add(ChannelMixingMatrix(1, 2, floatArrayOf(leftGain, rightGain)))
            result.add(ChannelMixingMatrix(2, 2, floatArrayOf(leftGain, 0f, 0f, rightGain)))
            for (inCh in 3..6) {
                val base = ChannelMixingMatrix.createForConstantPower(inCh, 2)
                val coeffs = FloatArray(inCh * 2)
                for (r in 0 until inCh) {
                    coeffs[r * 2] = base.getMixingCoefficient(r, 0) * leftGain
                    coeffs[r * 2 + 1] = base.getMixingCoefficient(r, 1) * rightGain
                }
                result.add(ChannelMixingMatrix(inCh, 2, coeffs))
            }
        }
        "swap" -> {
            result.add(ChannelMixingMatrix(1, 2, floatArrayOf(leftGain, rightGain)))
            result.add(ChannelMixingMatrix(2, 2, floatArrayOf(0f, rightGain, leftGain, 0f)))
            for (inCh in 3..6) {
                val base = ChannelMixingMatrix.createForConstantPower(inCh, 2)
                val coeffs = FloatArray(inCh * 2)
                for (r in 0 until inCh) {
                    coeffs[r * 2] = base.getMixingCoefficient(r, 1) * leftGain
                    coeffs[r * 2 + 1] = base.getMixingCoefficient(r, 0) * rightGain
                }
                result.add(ChannelMixingMatrix(inCh, 2, coeffs))
            }
        }
        "left_only" -> {
            result.add(ChannelMixingMatrix(1, 2, floatArrayOf(leftGain, rightGain)))
            for (inCh in 2..6) {
                val coeffs = FloatArray(inCh * 2)
                coeffs[0] = leftGain
                coeffs[1] = rightGain
                result.add(ChannelMixingMatrix(inCh, 2, coeffs))
            }
        }
        "right_only" -> {
            result.add(ChannelMixingMatrix(1, 2, floatArrayOf(leftGain, rightGain)))
            for (inCh in 2..6) {
                val coeffs = FloatArray(inCh * 2)
                coeffs[2] = leftGain
                coeffs[3] = rightGain
                result.add(ChannelMixingMatrix(inCh, 2, coeffs))
            }
        }
        else -> throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "$label.channels 不支持：'$mode'（支持 mono / stereo / swap / left_only / right_only）。",
            ),
        )
    }
    return result
}

internal fun VideoComposeEngine.defaultOverlayMaxWidthPxImpl(targetOutWidth: Int?): Int =
    targetOutWidth?.takeIf { it > 0 }?.let { (it * 0.88f).roundToInt().coerceIn(160, 3600) } ?: 960

internal fun VideoComposeEngine.defaultSubtitleFontSizePxImpl(targetOutWidth: Int?, targetOutHeight: Int?): Int {
    val w = targetOutWidth ?: 0
    val h = targetOutHeight ?: 0
    if (w <= 0 || h <= 0) return 44
    return (minOf(w, h) * 0.046f).roundToInt().coerceIn(18, 84)
}

internal fun VideoComposeEngine.readFontSizePx(spec: JSONObject, defaultPx: Int, minPx: Int, maxPx: Int): Int {
    val raw = when {
        spec.has("sizePx") -> spec.optDouble("sizePx", defaultPx.toDouble())
        spec.has("fontSize") -> spec.optDouble("fontSize", defaultPx.toDouble())
        else -> defaultPx.toDouble()
    }
    val px = if (raw.isNaN() || raw <= 0.0) defaultPx else raw.roundToInt()
    return px.coerceIn(minPx, maxPx)
}

internal fun VideoComposeEngine.buildOverlayEffects(
    context: Context,
    overlaysJson: JSONArray?,
    trackedBitmaps: MutableList<Bitmap>,
    totalDurationMs: Long,
    targetOutSize: Size? = null,
    timelineSlots: List<TransitionTimelinePlanner.PlannedClipSlot> = emptyList(),
    globalSafeAreaRaw: Any? = null,
    showSafeAreaGuide: Boolean = false,
    timeOffsetUs: Long = 0L,
    outputFps: Float = 30f,
): List<Effect> {
    val list = ArrayList<TextureOverlay>()
    val extraEffects = ArrayList<Effect>()
    val canvasW = targetOutSize?.width ?: 1080
    val canvasH = targetOutSize?.height ?: 1920
    val globalSafeArea = RichTextTypography.resolveSafeAreaMargins(globalSafeAreaRaw, canvasW, canvasH)
    if ((overlaysJson == null || overlaysJson.length() == 0) && !showSafeAreaGuide) return emptyList()

    val hiddenSettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    val autoMaxWidthPx = if (globalSafeArea != null) {
        (canvasW - globalSafeArea.leftPx - globalSafeArea.rightPx).coerceIn(120, 3600)
    } else {
        defaultOverlayMaxWidthPx(targetOutSize?.width)
    }
    val autoSubtitleSizePx = defaultSubtitleFontSizePx(targetOutSize?.width, targetOutSize?.height)

    if (overlaysJson != null) {
        for (i in 0 until overlaysJson.length()) {
            val spec = overlaysJson.optJSONObject(i) ?: continue
            val overlayLabel = "overlays[$i]"
            val overlayType = spec.optString("type").trim().lowercase()
            val overlaySafeArea = if (spec.has("safeArea")) {
                RichTextTypography.resolveSafeAreaMargins(spec.opt("safeArea"), canvasW, canvasH)
            } else {
                globalSafeArea
            }
            val effectiveAutoMaxW = if (overlaySafeArea != null) {
                (canvasW - overlaySafeArea.leftPx - overlaySafeArea.rightPx).coerceIn(120, 3600)
            } else {
                autoMaxWidthPx
            }
            val visibleSettings = if (overlayType == "subtitles" || overlayType == "subtitle") {
                parseStaticOverlaySettings(
                    spec = spec,
                    defaultScale = 1.0,
                    defaultY = -0.78,
                    defaultOverlayAnchorY = if (spec.has("y") || spec.has("anchor")) 0.0 else -1.0,
                    label = overlayLabel,
                    targetOutSize = targetOutSize,
                    safeArea = overlaySafeArea,
                )
            } else {
                parseStaticOverlaySettings(
                    spec = spec,
                    defaultScale = 1.0,
                    label = overlayLabel,
                    targetOutSize = targetOutSize,
                    safeArea = overlaySafeArea,
                )
            }
            val keyframes = parseOverlayKeyframes(spec, visibleSettings, label = overlayLabel)

            // Support `attachToClip` + `offsetMs` + optional `durationMs` / `anchorTo` ("start"|"end")!
            val hasAttach = spec.has("attachToClip") && !spec.isNull("attachToClip")
            val hasStart: Boolean
            var hasEnd: Boolean
            val startMs: Long
            var endMs: Long
            if (hasAttach) {
                val clipIdx = spec.optInt("attachToClip", -1)
                val offsetMs = spec.optLong("offsetMs", 0L)
                val explicitDur = if (spec.has("durationMs") && !spec.isNull("durationMs")) spec.optLong("durationMs", 0L) else null
                val anchorTo = spec.optString("anchorTo", "start")
                val (attStart, attEnd) = TransitionTimelinePlanner.resolveAttachedOverlayWindow(
                    attachToClip = clipIdx,
                    offsetMs = offsetMs,
                    durationMs = explicitDur,
                    anchorTo = anchorTo,
                    slots = timelineSlots,
                    label = overlayLabel,
                )
                hasStart = true
                hasEnd = true
                startMs = attStart
                endMs = attEnd
            } else {
                hasStart = spec.has("startMs") && !spec.isNull("startMs")
                hasEnd = spec.has("endMs") && !spec.isNull("endMs")
                startMs = if (hasStart) spec.optLong("startMs", -1L) else -1L
                endMs = if (hasEnd) spec.optLong("endMs", -1L) else -1L
                if (!hasEnd && spec.has("durationMs") && !spec.isNull("durationMs")) {
                    val durMs = spec.optLong("durationMs", -1L)
                    if (durMs <= 0L) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].durationMs 必须大于 0。", stage = "validation"),
                        )
                    }
                    hasEnd = true
                    endMs = (if (hasStart) startMs.coerceAtLeast(0L) else 0L) + durMs
                }
            }
            if (hasStart && startMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].startMs 不能小于 0。", stage = "validation"))
            }
            if (hasEnd && endMs < 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].endMs 不能小于 0。", stage = "validation"))
            }
            if (hasStart && hasEnd && endMs < startMs) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "overlays[$i] 时间窗无效：endMs($endMs) 必须大于等于 startMs($startMs)。",
                        stage = "validation",
                    ),
                )
            }
            val startUs = if (hasStart) startMs * 1000L else -1L
            val endUs = if (hasEnd) endMs * 1000L else -1L
            val fadeInUs = spec.optLong("fadeInMs", 0L).coerceAtLeast(0L) * 1000L
            val fadeOutUs = spec.optLong("fadeOutMs", 0L).coerceAtLeast(0L) * 1000L
            val isDynamicSettings = startUs >= 0L || endUs >= 0L || fadeInUs > 0L || fadeOutUs > 0L || keyframes.isNotEmpty()

            when (overlayType) {
                "text", "styled_text" -> {
                    val isStyled = overlayType == "styled_text"
                    val parsedRuns = RichTextTypography.parseRuns(
                        runsArr = spec.optJSONArray("runs"),
                        colorParser = { s, def -> parseColorOrDefault(s, def) },
                        typefaceLoader = { obj, lbl -> loadOptionalTypeface(context, obj, lbl) },
                        label = overlayLabel,
                    )
                    val text = if (parsedRuns.isNotEmpty()) {
                        parsedRuns.joinToString("") { it.text }
                    } else {
                        spec.optString("text")
                    }
                    if (text.isEmpty()) continue
                    val customTypeface = loadOptionalTypeface(context, spec, "overlays[$i]")
                    val defaultBold = if (isStyled) customTypeface == null else false
                    val bgColor = parseOptionalBackgroundColor(spec, defaultBg = null)
                    val explicitStrokeWidth = if (spec.has("strokeWidth") && !spec.isNull("strokeWidth")) {
                        spec.optDouble("strokeWidth", if (isStyled) 4.0 else 0.0).toFloat().coerceIn(0f, 24f)
                    } else {
                        null
                    }
                    val explicitStrokeColor = spec.optString("strokeColor").trim().takeIf { it.isNotEmpty() }
                        ?.let { parseColorOrDefault(it, Color.BLACK) }
                    val resolvedStrokeColor = explicitStrokeColor
                        ?: if (explicitStrokeWidth != null && explicitStrokeWidth > 0f) Color.BLACK else null
                    val resolvedStrokeWidth = explicitStrokeWidth ?: if (resolvedStrokeColor != null) 4f else 0f
                    val hasExplicitMaxWidth = spec.has("maxWidthPx") && !spec.isNull("maxWidthPx")
                    val sizePx = readFontSizePx(spec, defaultPx = if (isStyled) 52 else 48, minPx = 12, maxPx = 240).toFloat()
                    val fgColor = parseColorOrDefault(spec.optString("color"), Color.WHITE)
                    val bold = if (spec.has("bold")) spec.optBoolean("bold", defaultBold) else defaultBold
                    val italic = spec.optBoolean("italic", false)
                    val shadow = spec.optBoolean("shadow", isStyled)
                    val align = spec.optString("align").trim().ifEmpty { spec.optString("textAlign", "center").trim() }
                    // Android TextPaint.letterSpacing is in em (0.05 = 5% of fontSize), NOT pixels.
                    // If caller passes > 0.5 (e.g. letterSpacing: 2 meaning 2px), convert px -> em automatically.
                    val rawLetterSpacing = spec.optDouble("letterSpacing", 0.0).toFloat()
                    val letterSpacing = when {
                        rawLetterSpacing.isNaN() -> 0f
                        rawLetterSpacing > 0.5f -> (rawLetterSpacing / sizePx.coerceAtLeast(12f)).coerceIn(0f, 0.5f)
                        else -> rawLetterSpacing.coerceIn(-0.15f, 0.5f)
                    }
                    val lineSpacingMult = when {
                        spec.has("lineSpacingMultiplier") && !spec.isNull("lineSpacingMultiplier") ->
                            spec.optDouble("lineSpacingMultiplier", 1.0).toFloat()
                        spec.has("lineSpacingMult") && !spec.isNull("lineSpacingMult") ->
                            spec.optDouble("lineSpacingMult", 1.0).toFloat()
                        spec.has("lineHeight") && !spec.isNull("lineHeight") -> {
                            val lh = spec.optDouble("lineHeight", 1.2).toFloat()
                            // Accept either multiplier (e.g. 1.35) or absolute px (e.g. 64)
                            if (lh > 4f) (lh / sizePx).coerceIn(0.7f, 3.0f) else lh
                        }
                        else -> 1.0f
                    }.let { if (it.isNaN()) 1.0f else it.coerceIn(0.7f, 3.0f) }

                    if (spec.optBoolean("vertical", false)) {
                        val maxHeightPx = spec.optInt("maxHeightPx", (canvasH * 0.78f).roundToInt()).coerceIn(120, 3600)
                        list.add(
                            RichTextTypography.VerticalTextCanvasOverlay(
                                text = text,
                                sizePx = sizePx,
                                fgColor = fgColor,
                                strokeColor = resolvedStrokeColor,
                                strokeWidth = resolvedStrokeWidth,
                                bgColor = bgColor,
                                cornerRadius = spec.optDouble("cornerRadius", if (isStyled) 16.0 else 14.0).toFloat().coerceIn(0f, 80f),
                                paddingPx = spec.optInt("paddingPx", if (isStyled) 20 else if (bgColor != null) 16 else 0).coerceIn(0, 80),
                                maxHeightPx = maxHeightPx,
                                bold = bold,
                                italic = italic,
                                shadow = shadow,
                                letterSpacing = if (spec.has("letterSpacing")) letterSpacing else 0.08f,
                                lineSpacingMult = if (spec.has("lineHeight") || spec.has("lineSpacingMultiplier") || spec.has("lineSpacingMult")) lineSpacingMult else 1.45f,
                                customTypeface = customTypeface,
                                settingsEvaluator = { ptsUs ->
                                    evaluateDynamicOverlaySettings(
                                        ptsUs, visibleSettings, hiddenSettings,
                                        startUs, endUs, fadeInUs, fadeOutUs, keyframes,
                                    )
                                },
                            ),
                        )
                    } else {
                        list.add(
                            StyledTextCanvasOverlay(
                                text = text,
                                runs = parsedRuns,
                                sizePx = sizePx,
                                fgColor = fgColor,
                                strokeColor = resolvedStrokeColor,
                                strokeWidth = resolvedStrokeWidth,
                                bgColor = bgColor,
                                cornerRadius = spec.optDouble("cornerRadius", if (isStyled) 16.0 else 14.0).toFloat().coerceIn(0f, 80f),
                                paddingPx = spec.optInt("paddingPx", if (isStyled) 20 else if (bgColor != null) 16 else 0).coerceIn(0, 80),
                                maxWidthPx = spec.optInt("maxWidthPx", effectiveAutoMaxW).coerceIn(80, 3600),
                                maxLines = spec.optInt("maxLines", 0).coerceIn(0, 20),
                                autoShrink = spec.optBoolean("autoShrink", false),
                                timeOffsetUs = timeOffsetUs,
                                bold = bold,
                                italic = italic,
                                shadow = shadow,
                                align = align,
                                letterSpacing = letterSpacing,
                                lineSpacingMult = lineSpacingMult,
                                preserveBoxWidth = hasExplicitMaxWidth || text.contains('\n'),
                                customTypeface = customTypeface,
                                visibleSettings = visibleSettings,
                                hiddenSettings = hiddenSettings,
                                startUs = startUs,
                                endUs = endUs,
                                fadeInUs = fadeInUs,
                                fadeOutUs = fadeOutUs,
                                keyframes = keyframes,
                            ),
                        )
                    }
                }

                "progress_bar" -> {
                    val barTotalUs = (spec.optLong("totalDurationMs", totalDurationMs).coerceAtLeast(100L)) * 1000L
                    list.add(
                        ProgressBarCanvasOverlay(
                            widthPx = spec.optInt("widthPx", 800).coerceIn(64, 3840),
                            heightPx = spec.optInt("heightPx", 14).coerceIn(4, 120),
                            fgColor = parseColorOrDefault(spec.optString("color"), Color.WHITE),
                            bgColor = parseColorOrDefault(spec.optString("background"), Color.argb(96, 255, 255, 255)),
                            cornerRadius = spec.optDouble("cornerRadius", 7.0).toFloat().coerceIn(0f, 60f),
                            totalDurationUs = barTotalUs,
                            visibleSettings = visibleSettings,
                            hiddenSettings = hiddenSettings,
                            startUs = startUs,
                            endUs = endUs,
                            fadeInUs = fadeInUs,
                            fadeOutUs = fadeOutUs,
                            keyframes = keyframes,
                        ),
                    )
                }

                "timecode" -> {
                    list.add(
                        TimecodeCanvasOverlay(
                            sizePx = readFontSizePx(spec, defaultPx = 42, minPx = 14, maxPx = 180).toFloat(),
                            fgColor = parseColorOrDefault(spec.optString("color"), Color.WHITE),
                            bgColor = parseColorOrDefault(spec.optString("background"), Color.argb(160, 0, 0, 0)),
                            showCentis = spec.optBoolean("showCentis", true),
                            format = spec.optString("format", "").trim(),
                            fps = outputFps,
                            timeOffsetUs = timeOffsetUs,
                            prefix = spec.optString("prefix", ""),
                            customTypeface = loadOptionalTypeface(context, spec, "overlays[$i]"),
                            visibleSettings = visibleSettings,
                            hiddenSettings = hiddenSettings,
                            startUs = startUs,
                            endUs = endUs,
                            fadeInUs = fadeInUs,
                            fadeOutUs = fadeOutUs,
                            keyframes = keyframes,
                        ),
                    )
                }

                "image" -> {
                    val source = spec.optString("source").trim()
                    if (source.isEmpty()) continue
                    val bmp = MediaPathResolver.decodeBitmap(
                        context = context,
                        rawSource = source,
                        maxSide = 2048,
                    )
                    trackedBitmaps.add(bmp)
                    if (!isDynamicSettings) {
                        list.add(BitmapOverlay.createStaticBitmapOverlay(bmp, visibleSettings))
                    } else {
                        list.add(
                            object : BitmapOverlay() {
                                override fun getBitmap(presentationTimeUs: Long): Bitmap = bmp
                                override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
                                    evaluateDynamicOverlaySettings(
                                        presentationTimeUs, visibleSettings, hiddenSettings,
                                        startUs, endUs, fadeInUs, fadeOutUs, keyframes,
                                    )
                            },
                        )
                    }
                }

                "subtitles", "subtitle" -> {
                    val karaoke = spec.optBoolean("karaoke", false)
                    val cues = resolveSubtitleCues(context, spec, i, autoDistributeKaraoke = karaoke)
                    if (cues.isEmpty()) continue
                    val hasAnyWords = cues.any { it.words.isNotEmpty() }
                    val highlightColor = parseColorOrDefault(spec.optString("highlightColor"), Color.rgb(255, 224, 71))
                    val highlightBgColor = spec.optString("highlightBgColor").trim().takeIf { it.isNotEmpty() }?.let {
                        parseColorOrDefault(it, Color.TRANSPARENT)
                    } ?: Color.TRANSPARENT
                    val animation = spec.optString("animation", if (karaoke || hasAnyWords) "pop" else "none")
                        .trim().lowercase(Locale.US)
                    val customTypeface = loadOptionalTypeface(context, spec, "overlays[$i]")
                    val defaultBold = customTypeface == null
                    val bgColor = parseOptionalBackgroundColor(spec, defaultBg = Color.argb(155, 0, 0, 0)) ?: Color.TRANSPARENT
                    val subSizePx = readFontSizePx(spec, defaultPx = autoSubtitleSizePx, minPx = 14, maxPx = 180).toFloat()
                    val subLetterSpacing = spec.optDouble("letterSpacing", 0.0).toFloat().let { if (it.isNaN()) 0f else it.coerceIn(-0.15f, 1.5f) }
                    val subLineSpacingMult = when {
                        spec.has("lineSpacingMult") && !spec.isNull("lineSpacingMult") ->
                            spec.optDouble("lineSpacingMult", 1.15).toFloat()
                        spec.has("lineSpacingMultiplier") && !spec.isNull("lineSpacingMultiplier") ->
                            spec.optDouble("lineSpacingMultiplier", 1.15).toFloat()
                        spec.has("lineHeight") && !spec.isNull("lineHeight") -> {
                            val lh = spec.optDouble("lineHeight", 1.15).toFloat()
                            if (lh > 4f) (lh / subSizePx).coerceIn(0.6f, 3.0f) else lh
                        }
                        else -> 1.15f
                    }.coerceIn(0.6f, 3.0f)
                    list.add(
                        SubtitleCanvasOverlay(
                            cues = cues,
                            baseSizePx = subSizePx,
                            fgColor = parseColorOrDefault(spec.optString("color"), Color.WHITE),
                            strokeColor = parseColorOrDefault(spec.optString("strokeColor"), Color.argb(210, 0, 0, 0)),
                            strokeWidth = spec.optDouble("strokeWidth", 5.0).toFloat().coerceIn(0f, 24f),
                            bgColor = bgColor,
                            cornerRadius = spec.optDouble("cornerRadius", 12.0).toFloat().coerceIn(0f, 80f),
                            paddingPx = spec.optInt("paddingPx", 14).coerceIn(0, 80),
                            maxWidthPx = spec.optInt("maxWidthPx", effectiveAutoMaxW).coerceIn(80, 3600),
                            bold = if (spec.has("bold")) spec.optBoolean("bold", defaultBold) else defaultBold,
                            italic = spec.optBoolean("italic", false),
                            shadow = spec.optBoolean("shadow", false),
                            align = spec.optString("align").trim().ifEmpty { spec.optString("textAlign", "center").trim() },
                            letterSpacing = subLetterSpacing,
                            lineSpacingMult = subLineSpacingMult,
                            autoShrink = spec.optBoolean("autoShrink", true),
                            maxLines = spec.optInt("maxLines", 2).coerceIn(1, 6),
                            customTypeface = customTypeface,
                            karaokeEnabled = karaoke || hasAnyWords,
                            highlightColor = highlightColor,
                            highlightBgColor = highlightBgColor,
                            animation = animation,
                            visibleSettings = visibleSettings,
                            hiddenSettings = hiddenSettings,
                            startUs = startUs,
                            endUs = endUs,
                            fadeInUs = fadeInUs,
                            fadeOutUs = fadeOutUs,
                            keyframes = keyframes,
                        ),
                    )
                }

                "lottie" -> {
                    val source = spec.optString("source").trim().ifEmpty { spec.optString("path").trim() }
                    if (source.isEmpty()) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i] (lottie) 需要提供 source（.json 或 .lottie 文件路径）。", stage = "validation"),
                        )
                    }
                    val lottieFile = MediaPathResolver.resolveExistingFile(context, source)
                    val cacheKey = "${lottieFile.absolutePath}:${lottieFile.lastModified()}"
                    val lottieResult = if (
                        lottieFile.extension.equals("lottie", ignoreCase = true) ||
                        lottieFile.extension.equals("zip", ignoreCase = true)
                    ) {
                        ZipInputStream(lottieFile.inputStream()).use { zis ->
                            LottieCompositionFactory.fromZipStreamSync(context, zis, cacheKey)
                        }
                    } else {
                        lottieFile.inputStream().use { ins ->
                            LottieCompositionFactory.fromJsonInputStreamSync(ins, cacheKey)
                        }
                    }
                    val composition: LottieComposition = lottieResult.value
                        ?: throw DeviceActionException(
                            DeviceDenial(
                                DeviceDenial.BAD_REQUEST,
                                "overlays[$i] Lottie 动画解析失败：${lottieResult.exception?.message ?: source}",
                                stage = "validation",
                            ),
                        )
                    val lottieSpeed = spec.optDouble("speed", 1.0).toFloat()
                    if (lottieSpeed.isNaN() || lottieSpeed < 0f) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "overlays[$i].speed 不能为负数。", stage = "validation"),
                        )
                    }
                    val lottieOverlay = LottieOverlay.Builder(
                        object : LottieOverlay.LottieProvider {
                            override fun getLottieComposition(): LottieComposition = composition
                            override fun release() {}
                        },
                    )
                        .setOverlaySettings(visibleSettings)
                        .setSpeed(lottieSpeed.coerceAtMost(16f))
                        .build()
                    if (hasStart || hasEnd) {
                        val windowStartUs = if (hasStart) startUs else 0L
                        val windowEndUs = if (hasEnd) endUs else Long.MAX_VALUE / 2000L
                        extraEffects.add(TimestampWrapper(OverlayEffect(listOf(lottieOverlay)), windowStartUs, windowEndUs))
                    } else {
                        list.add(lottieOverlay)
                    }
                }

                else -> {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.BAD_REQUEST,
                            "overlays[$i].type 不支持：'$overlayType'（支持 text / styled_text / image / lottie / progress_bar / timecode / subtitles）。",
                            stage = "validation",
                        ),
                    )
                }
            }
        }
    }
    if (showSafeAreaGuide) {
        val guideMargins = globalSafeArea
            ?: RichTextTypography.resolveSafeAreaMargins(true, canvasW, canvasH)!!
        list.add(RichTextTypography.SafeAreaGuideOverlay(canvasW, canvasH, guideMargins))
    }
    val effects = ArrayList<Effect>(extraEffects.size + (list.size + MAX_OVERLAYS_PER_EFFECT - 1) / MAX_OVERLAYS_PER_EFFECT)
    for (batch in list.chunked(MAX_OVERLAYS_PER_EFFECT)) {
        effects.add(OverlayEffect(batch))
    }
    effects.addAll(extraEffects)
    return effects
}

internal fun VideoComposeEngine.resolveSubtitleCues(
    context: Context,
    spec: JSONObject,
    index: Int,
    autoDistributeKaraoke: Boolean = false,
): List<SubtitleCue> {
    val inline = spec.optJSONArray("cues")
    val rawCues: List<SubtitleCue> = if (inline != null && inline.length() > 0) {
        val out = ArrayList<SubtitleCue>(inline.length())
        for (j in 0 until inline.length()) {
            val item = inline.optJSONObject(j) ?: continue
            val sMs = item.optLong("startMs", -1L)
            val eMs = item.optLong("endMs", -1L)
            if (sMs < 0L || eMs <= sMs) continue
            val wordsArr = item.optJSONArray("words")
            if (wordsArr != null && wordsArr.length() > 0) {
                val sb = StringBuilder()
                val words = ArrayList<SubtitleWord>(wordsArr.length())
                for (k in 0 until wordsArr.length()) {
                    val wObj = wordsArr.optJSONObject(k) ?: continue
                    val wt = wObj.optString("text").trim()
                    if (wt.isEmpty()) continue
                    val ws = wObj.optLong("startMs", sMs).coerceAtLeast(0L) * 1000L
                    val we = wObj.optLong("endMs", eMs).coerceAtLeast(ws / 1000L + 1L) * 1000L
                    if (sb.isNotEmpty() && !isCjkChar(wt.first()) && !isCjkChar(sb.last())) {
                        sb.append(' ')
                    }
                    val cStart = sb.length
                    sb.append(wt)
                    words.add(SubtitleWord(ws, we, wt, cStart, sb.length))
                }
                val explicitText = item.optString("text").trim()
                val joinedText = sb.toString()
                val fullText = explicitText.ifEmpty { joinedText }
                val alignedWords = if (explicitText.isNotEmpty() && explicitText != joinedText && words.isNotEmpty()) {
                    var cursor = 0
                    var allMatched = true
                    val remapped = ArrayList<SubtitleWord>(words.size)
                    for (w in words) {
                        val found = explicitText.indexOf(w.text, startIndex = cursor, ignoreCase = true)
                        if (found >= 0) {
                            remapped.add(w.copy(charStart = found, charEnd = found + w.text.length))
                            cursor = found + w.text.length
                        } else {
                            allMatched = false
                            break
                        }
                    }
                    if (allMatched) remapped else words
                } else {
                    words
                }
                if (fullText.isNotEmpty()) {
                    out.add(SubtitleCue(sMs * 1000L, eMs * 1000L, fullText, alignedWords))
                }
            } else {
                val text = item.optString("text").trim()
                if (text.isNotEmpty()) {
                    out.add(SubtitleCue(sMs * 1000L, eMs * 1000L, text))
                }
            }
        }
        out.sortedBy { it.startUs }
    } else {
        val inlineText = spec.optString("text").trim()
        if (inlineText.isNotEmpty()) {
            parseSubtitleCues(inlineText)
        } else {
            val rawSource = spec.optString("source").trim().ifEmpty { spec.optString("path").trim() }
            if (rawSource.isEmpty()) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "overlays[$index] (subtitles) 需要提供 source（.srt/.vtt 路径）、text（内联 SRT/WebVTT）或 cues 数组。",
                    ),
                )
            }
            val file = MediaPathResolver.resolveExistingFile(context, rawSource)
            parseSubtitleCues(decodeSubtitleBytes(file.readBytes()))
        }
    }

    if (!autoDistributeKaraoke) return rawCues
    return rawCues.map { cue ->
        if (cue.words.isNotEmpty()) cue else cue.copy(words = distributeKaraokeWords(cue.text, cue.startUs, cue.endUs))
    }
}

internal fun VideoComposeEngine.isCjkChar(ch: Char): Boolean {
    val code = ch.code
    return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF) || (code in 0x3040..0x30FF) || (code in 0xAC00..0xD7AF)
}

/**
 * Tokenizes Latin words and CJK characters across [startUs..endUs] proportionally so karaoke
 * highlighting works cleanly even on plain SRT/VTT cues without manual word timestamps.
 */
internal fun VideoComposeEngine.distributeKaraokeWordsImpl(text: String, startUs: Long, endUs: Long): List<SubtitleWord> {
    val tokens = ArrayList<Triple<String, Int, Int>>()
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch.isWhitespace()) {
            i++
            continue
        }
        if (isCjkChar(ch)) {
            tokens.add(Triple(ch.toString(), i, i + 1))
            i++
        } else {
            val s = i
            while (i < text.length && !text[i].isWhitespace() && !isCjkChar(text[i])) i++
            tokens.add(Triple(text.substring(s, i), s, i))
        }
    }
    if (tokens.isEmpty()) return emptyList()
    val spanUs = (endUs - startUs).coerceAtLeast(1000L)
    val totalWeight = tokens.sumOf { it.first.length.coerceAtLeast(1) }.coerceAtLeast(1)
    var acc = 0
    return tokens.map { (tok, cs, ce) ->
        val wStart = startUs + (spanUs * acc) / totalWeight
        acc += tok.length.coerceAtLeast(1)
        val wEnd = startUs + (spanUs * acc) / totalWeight
        SubtitleWord(wStart, wEnd.coerceAtLeast(wStart + 1L), tok, cs, ce)
    }
}

/**
 * Decodes subtitle file bytes across UTF-8 (with or without BOM), UTF-16LE/BE (with BOM),
 * and legacy Chinese GB18030/GBK encodings without garbling characters.
 */
internal fun VideoComposeEngine.decodeSubtitleBytesImpl(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) {
        return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    }
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    }
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    }
    val strictUtf8 = runCatching {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()
    if (strictUtf8 != null) return strictUtf8

    return runCatching {
        String(bytes, Charset.forName("GB18030"))
    }.getOrElse {
        String(bytes, Charsets.UTF_8)
    }
}

/** Computes a bounded canvas height large enough for the tallest wrapped subtitle cue. */
internal fun VideoComposeEngine.computeSubtitleCanvasHeightImpl(
    maxLayoutHeightPx: Int,
    paddingPx: Int,
    extraStrokePx: Int,
): Int = (maxLayoutHeightPx.coerceAtLeast(24) + paddingPx * 2 + extraStrokePx + 12).coerceIn(64, 1440)

/**
 * Parses standard SubRip (.srt) and WebVTT (.vtt) subtitle files into sorted microsecond cues,
 * including WebVTT inline word timestamps (`<00:01.200>word`) for karaoke rendering!
 */
internal fun VideoComposeEngine.parseSubtitleCuesImpl(rawText: String): List<SubtitleCue> {
    val normalized = rawText
        .removePrefix("\uFEFF")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
    val blocks = normalized.split(Regex("\\n\\s*\\n"))
    val cues = ArrayList<SubtitleCue>()
    val htmlTagRegex = Regex("<[^>]+>")
    val assTagRegex = Regex("""\{\\[^}]*\}""")
    val vttInlineTsRegex = Regex("""<(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3})>""")

    for (block in blocks) {
        val lines = block.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) continue
        val firstUpper = lines[0].trim().uppercase(Locale.US)
        if (firstUpper.startsWith("WEBVTT") || firstUpper.startsWith("NOTE") || firstUpper.startsWith("STYLE")) {
            continue
        }
        val timingIdx = lines.indexOfFirst { it.contains("-->") }
        if (timingIdx < 0 || timingIdx + 1 >= lines.size) continue
        val parts = lines[timingIdx].split("-->")
        if (parts.size < 2) continue
        val startUs = parseSubtitleTimestampUs(parts[0].trim()) ?: continue
        val endToken = parts[1].trim().split(Regex("\\s+")).firstOrNull() ?: continue
        val endUs = parseSubtitleTimestampUs(endToken) ?: continue
        if (endUs <= startUs) continue

        val rawBody = lines.subList(timingIdx + 1, lines.size).joinToString("\n")
        val hasInlineVttTs = vttInlineTsRegex.containsMatchIn(rawBody)
        if (hasInlineVttTs) {
            val (cleanBody, words) = parseVttInlineWords(rawBody, startUs, endUs, vttInlineTsRegex, htmlTagRegex, assTagRegex)
            if (cleanBody.isNotEmpty()) {
                cues.add(SubtitleCue(startUs, endUs, cleanBody, words))
            }
        } else {
            val body = lines.subList(timingIdx + 1, lines.size)
                .joinToString("\n") { it.replace(htmlTagRegex, "").replace(assTagRegex, "").trim() }
                .trim()
            if (body.isNotEmpty()) {
                cues.add(SubtitleCue(startUs, endUs, body))
            }
        }
    }
    return cues.sortedBy { it.startUs }
}

internal fun VideoComposeEngine.parseVttInlineWords(
    rawBody: String,
    cueStartUs: Long,
    cueEndUs: Long,
    tsRegex: Regex,
    htmlTagRegex: Regex,
    assTagRegex: Regex,
): Pair<String, List<SubtitleWord>> {
    val rawSegments = ArrayList<Pair<Long, String>>()
    var curTs = cueStartUs
    var lastEnd = 0
    for (m in tsRegex.findAll(rawBody)) {
        val chunk = rawBody.substring(lastEnd, m.range.first)
            .replace(htmlTagRegex, "").replace(assTagRegex, "")
        if (chunk.isNotBlank()) rawSegments.add(curTs to chunk)
        curTs = parseSubtitleTimestampUs(m.groupValues[1]) ?: curTs
        lastEnd = m.range.last + 1
    }
    val tail = rawBody.substring(lastEnd).replace(htmlTagRegex, "").replace(assTagRegex, "")
    if (tail.isNotBlank()) rawSegments.add(curTs to tail)

    val sb = StringBuilder()
    val words = ArrayList<SubtitleWord>(rawSegments.size)
    for (idx in rawSegments.indices) {
        val (segStart, segRaw) = rawSegments[idx]
        val segEnd = if (idx + 1 < rawSegments.size) {
            rawSegments[idx + 1].first.coerceAtLeast(segStart + 1L)
        } else {
            cueEndUs.coerceAtLeast(segStart + 1L)
        }
        val clean = segRaw.trim()
        if (clean.isEmpty()) continue
        if (sb.isNotEmpty() && !isCjkChar(clean.first()) && !isCjkChar(sb.last())) {
            sb.append(' ')
        }
        val cStart = sb.length
        sb.append(clean)
        words.add(SubtitleWord(segStart, segEnd, clean, cStart, sb.length))
    }
    return sb.toString().trim() to words
}

internal fun VideoComposeEngine.parseSubtitleTimestampUs(raw: String): Long? {
    val clean = raw.trim().replace(',', '.')
    val parts = clean.split(':')
    return when (parts.size) {
        3 -> {
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val sec = parts[2].toDoubleOrNull() ?: return null
            if (h < 0 || m < 0 || sec < 0.0) null else ((h * 3600L + m * 60L) * 1_000_000L + (sec * 1_000_000.0).toLong())
        }
        2 -> {
            val m = parts[0].toLongOrNull() ?: return null
            val sec = parts[1].toDoubleOrNull() ?: return null
            if (m < 0 || sec < 0.0) null else (m * 60L * 1_000_000L + (sec * 1_000_000.0).toLong())
        }
        else -> null
    }
}

internal fun VideoComposeEngine.parseGlslEffect(
    glsl: JSONObject,
    label: String = "glsl",
    baseTimelineUs: Long = 0L,
): CustomGlslEffect {
    val fragment = glsl.optString("fragment").trim()
    if (fragment.isEmpty()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$label.fragment 不能为空。"))
    }
    val hasStart = glsl.has("startMs") && !glsl.isNull("startMs")
    val hasEnd = glsl.has("endMs") && !glsl.isNull("endMs")
    var activeStartUs = -1L
    var activeEndUs = -1L
    if (hasStart || hasEnd) {
        val startMs = if (hasStart) glsl.optLong("startMs", 0L) else 0L
        val endMs = if (hasEnd) glsl.optLong("endMs", -1L) else Long.MAX_VALUE / 4000L
        if (startMs < 0L || endMs <= startMs) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "$label 时间窗无效：需满足 0 <= startMs < endMs。"),
            )
        }
        activeStartUs = baseTimelineUs + startMs * 1000L
        activeEndUs = if (hasEnd) baseTimelineUs + endMs * 1000L else -1L
    }
    val floatUniforms = LinkedHashMap<String, FloatArray>()
    val intUniforms = LinkedHashMap<String, IntArray>()
    glsl.optJSONObject("uniforms")?.let { obj ->
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val raw = obj.opt(key)
            val escapedKey = Regex.escape(key)
            val declaredIntOrBool = Regex(
                """\buniform\s+(?:(?:highp|mediump|lowp)\s+)?(?:int|bool|ivec[234]|bvec[234])\s+$escapedKey\b""",
            ).containsMatchIn(fragment)
            val declaredVec3 = Regex(
                """\buniform\s+(?:(?:highp|mediump|lowp)\s+)?vec3\s+$escapedKey\b""",
            ).containsMatchIn(fragment)
            when (raw) {
                is Boolean -> intUniforms[key] = intArrayOf(if (raw) 1 else 0)
                is Number -> {
                    if (declaredIntOrBool) {
                        intUniforms[key] = intArrayOf(raw.toInt())
                    } else {
                        floatUniforms[key] = floatArrayOf(raw.toFloat())
                    }
                }
                is JSONArray -> {
                    if (declaredIntOrBool) {
                        intUniforms[key] = IntArray(raw.length()) { idx -> raw.optInt(idx, 0) }
                    } else {
                        floatUniforms[key] = FloatArray(raw.length()) { idx -> raw.optDouble(idx, 0.0).toFloat() }
                    }
                }
                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.startsWith("#") || trimmed.startsWith("rgb", ignoreCase = true)) {
                        val argb = parseColorOrDefault(trimmed, Color.WHITE)
                        val r = ((argb ushr 16) and 0xFF) / 255f
                        val g = ((argb ushr 8) and 0xFF) / 255f
                        val b = (argb and 0xFF) / 255f
                        val a = ((argb ushr 24) and 0xFF) / 255f
                        floatUniforms[key] = if (declaredVec3) floatArrayOf(r, g, b) else floatArrayOf(r, g, b, a)
                    }
                }
            }
        }
    }
    return CustomGlslEffect(
        fragmentShader = fragment,
        floatUniforms = floatUniforms,
        intUniforms = intUniforms,
        activeStartUs = activeStartUs,
        activeEndUs = activeEndUs,
    )
}

internal fun VideoComposeEngine.packArgb(a: Int, r: Int, g: Int, b: Int): Int =
    ((a.coerceIn(0, 255) and 0xFF) shl 24) or
        ((r.coerceIn(0, 255) and 0xFF) shl 16) or
        ((g.coerceIn(0, 255) and 0xFF) shl 8) or
        (b.coerceIn(0, 255) and 0xFF)

/**
 * Parses CSS & Android color strings cleanly across Android runtime AND pure JVM unit tests:
 *  - `"none"` / `"transparent"` / `"clear"` -> `0x00000000`
 *  - `rgb(r, g, b)` and `rgba(r, g, b, a)` (`a` in `0.0..1.0` or `0..255` when `> 1`)
 *  - `#RGB`, `#RGBA`, `#RRGGBB`, `#AARRGGBB` (plus automatic rescue of CSS `#000000XX` semi-transparent black)
 *  - named Android colors (`white`, `black`, `red`, ...)
 */
internal fun VideoComposeEngine.parseColorOrDefaultImpl(raw: String?, fallback: Int): Int {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return fallback
    val lower = trimmed.lowercase(Locale.US)
    if (lower == "none" || lower == "transparent" || lower == "clear") {
        return 0
    }
    if (lower.startsWith("rgba(") && lower.endsWith(")")) {
        val parts = lower.substring(5, lower.length - 1).split(',')
        if (parts.size == 4) {
            val r = parts[0].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            val g = parts[1].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            val b = parts[2].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            val rawA = parts[3].trim().toDoubleOrNull() ?: return fallback
            val a = if (rawA <= 1.0) (rawA * 255.0).roundToInt() else rawA.roundToInt()
            return packArgb(a, r, g, b)
        }
    }
    if (lower.startsWith("rgb(") && lower.endsWith(")")) {
        val parts = lower.substring(4, lower.length - 1).split(',')
        if (parts.size == 3) {
            val r = parts[0].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            val g = parts[1].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            val b = parts[2].trim().toDoubleOrNull()?.roundToInt() ?: return fallback
            return packArgb(255, r, g, b)
        }
    }
    if (trimmed.startsWith("#")) {
        val hex = trimmed.substring(1)
        when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return fallback
                val g = hex[1].digitToIntOrNull(16) ?: return fallback
                val b = hex[2].digitToIntOrNull(16) ?: return fallback
                return packArgb(255, r * 17, g * 17, b * 17)
            }
            4 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return fallback
                val g = hex[1].digitToIntOrNull(16) ?: return fallback
                val b = hex[2].digitToIntOrNull(16) ?: return fallback
                val a = hex[3].digitToIntOrNull(16) ?: return fallback
                return packArgb(a * 17, r * 17, g * 17, b * 17)
            }
            6 -> {
                val rgb = hex.toLongOrNull(16) ?: return fallback
                return (0xFF000000L or (rgb and 0xFFFFFFL)).toInt()
            }
            8 -> {
                val v = hex.toLongOrNull(16) ?: return fallback
                // Rescue unmistakable CSS `#000000XX` (black + alpha) instead of invisible 0% blue!
                if (hex.startsWith("000000") && !hex.endsWith("00")) {
                    val a = (v and 0xFFL).toInt()
                    return packArgb(a, 0, 0, 0)
                }
                return v.toInt()
            }
        }
    }
    return when (lower) {
        "white" -> 0xFFFFFFFF.toInt()
        "black" -> 0xFF000000.toInt()
        "red" -> 0xFFFF0000.toInt()
        "green" -> 0xFF00FF00.toInt()
        "blue" -> 0xFF0000FF.toInt()
        "yellow" -> 0xFFFFFF00.toInt()
        "cyan" -> 0xFF00FFFF.toInt()
        "magenta" -> 0xFFFF00FF.toInt()
        "gray", "grey" -> 0xFF888888.toInt()
        else -> runCatching { Color.parseColor(trimmed) }.getOrDefault(fallback)
    }
}

internal fun VideoComposeEngine.parseOptionalBackgroundColor(spec: JSONObject, defaultBg: Int?): Int? {
    val hasBg = spec.has("background") && !spec.isNull("background")
    val rawBg = if (hasBg) spec.optString("background").trim() else ""
    val parsed = when {
        hasBg && rawBg.isNotEmpty() -> parseColorOrDefault(rawBg, defaultBg ?: packArgb(165, 0, 0, 0))
        hasBg && rawBg.isEmpty() -> 0
        else -> defaultBg
    } ?: return null
    val adjusted = if (spec.has("backgroundAlpha") && !spec.isNull("backgroundAlpha")) {
        val alphaFrac = spec.optDouble("backgroundAlpha", Double.NaN)
        if (!alphaFrac.isNaN() && !alphaFrac.isInfinite()) {
            val a = (alphaFrac.coerceIn(0.0, 1.0) * 255.0).roundToInt()
            (parsed and 0x00FFFFFF) or ((a and 0xFF) shl 24)
        } else {
            parsed
        }
    } else {
        parsed
    }
    return if ((adjusted ushr 24) == 0) null else adjusted
}

