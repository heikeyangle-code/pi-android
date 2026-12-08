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

/**
 * Offscreen GPU & hardware-accelerated WebView rendering engine:
 *  1. **AGSL (`RuntimeShader` + `HardwareRenderer` + `RenderNode` + `RenderEffect`, Android 13+) &
 *     Zero-Copy Media3 Video Shader Pass (API 28+)**:
 *     Renders built-in cinema `preset`s (`grain`, `light_leak`, `vignette`, `bokeh`, `film_halation`,
 *     `bloom`, `chromatic_aberration`, `duotone`), custom AGSL/GLSL shaders over images or `inputVideo`
 *     with official `BlendMode` + `opacity`, multi-timestamp `previewTimesMs`, and GPU text `overlays[]`.
 *  2. **Hardware-accelerated `WebView` (`VirtualDisplay` + `Presentation` + `WebViewLocalMediaResponder` +
 *     `WebViewCompat.addWebMessageListener` + `EglSurfaceBlitter` + `PdfDocument`)**:
 *     Runs real GPU WebGL / Three.js / CSS 3D / SVG / Canvas / HTML5 `<video>` scenes
 *     at exact 1:1 CSS viewport (`dpr = 1.0` or `"device"`), lazy warm WebView
 *     host reuse (`frames[]` & `items[]`/`batch[]`), vector `pdf`, and CFR `video` with `sampleFrames`.
 */
@OptIn(UnstableApi::class)
object GpuRenderEngine {
    internal val visualStateSeq = AtomicLong(1L)

    internal const val EOS_DRAIN_TIMEOUT_SECONDS = 10L
    internal const val WEB_LOAD_TIMEOUT_MS = 20_000L
    internal const val WARM_HOST_IDLE_MS = 45_000L
    internal const val LOCAL_ASSET_DOMAIN = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
    internal const val LOCAL_ASSET_PREFIX = WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX
    internal const val WEB_MSG_BRIDGE_NAME = "__piRenderMsg"
    internal const val WEB_STEP_HELPER_FN = "__piStepFrame"

    internal val mainHandler = Handler(Looper.getMainLooper())
    internal val lightPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "pi-gpu-light").apply { isDaemon = true }
    }
    internal val videoPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "pi-gpu-video").apply { isDaemon = true }
    }
    internal val videoEncodeSemaphore = Semaphore(1)

    // Lazy 1-slot warm WebView host pool (0ms cold-start cost; created on first web_render and
    // evicted on idle timeout, Activity change, memory pressure, or bridge shutdown).
    internal val warmHostLock = Any()
    internal var warmHost: OffscreenWebHost? = null
    internal var warmHostEvictRunnable: Runnable? = null

    /** Memory-pressure hook wired into [app.pi.ui.PiMemoryTrimmer] and [DeviceBridgeController.stop]. */
    fun trimMemory(aggressive: Boolean) {
        val toDestroy = synchronized(warmHostLock) {
            val h = warmHost ?: return
            if (!aggressive && (System.currentTimeMillis() - h.lastUsedMs) < 10_000L) {
                return
            }
            warmHost = null
            warmHostEvictRunnable?.let { mainHandler.removeCallbacks(it) }
            warmHostEvictRunnable = null
            h
        }
        destroyWebHost(toDestroy)
    }

    internal fun optStr(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        return obj.optString(key, "").trim()
    }

    // ------------------------------------------------------------------ AGSL ----

    internal sealed class AgslUniform {
        class FloatValues(val values: FloatArray) : AgslUniform()
        class IntValues(val values: IntArray) : AgslUniform()
        class ColorValue(val argb: Int) : AgslUniform()
    }

    internal data class AgslPassSpec(
        val agsl: String?,
        val uniforms: Map<String, AgslUniform>,
        val inputImagePaths: Map<String, String>,
        val inputBufferPaths: Map<String, String>,
        val hasShorthandInputImage: Boolean,
        val blurRadius: Float,
        val inputShaderName: String,
    )

    internal data class ShaderTextOverlaySpec(
        val text: String,
        val x: Float,
        val y: Float,
        val anchor: String,
        val sizePx: Float,
        val fgColor: Int,
        val strokeColor: Int?,
        val strokeWidth: Float,
        val bgColor: Int?,
        val cornerRadius: Float,
        val paddingPx: Int,
        val maxWidthPx: Int,
        val bold: Boolean,
        val italic: Boolean,
        val letterSpacing: Float,
        val lineSpacingMult: Float,
        val shadowRadius: Float,
        val shadowDx: Float,
        val shadowDy: Float,
        val shadowColor: Int,
        val align: Layout.Alignment,
        val typeface: Typeface?,
        val opacity: Float,
        val startMs: Long,
        val endMs: Long,
        val fadeInMs: Long,
        val fadeOutMs: Long,
    )

    internal data class ConfiguredEncoder(
        val codec: MediaCodec,
        val mime: String,
        val width: Int,
        val height: Int,
    )

    internal data class EncodeResult(
        val mime: String,
        val width: Int,
        val height: Int,
        val writtenFrames: Int,
    )

    internal val shaderTransformerThread: HandlerThread by lazy {
        HandlerThread("pi-shader-media3").apply { start() }
    }
    internal val shaderTransformerHandler: Handler by lazy {
        Handler(shaderTransformerThread.looper)
    }

    internal data class InputVideoProbe(
        val displayWidth: Int,
        val displayHeight: Int,
        val durationMs: Long,
        val hasAudio: Boolean,
    )

    fun startShaderRender(context: Context, spec: JSONObject): JSONObject = startShaderRenderImpl(context, spec)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    internal data class ConfiguredAgslShader(
        val shader: RuntimeShader,
        val hasUResolution: Boolean,
        val hasUTime: Boolean,
        val boundInputShaders: List<Pair<String, Bitmap>>,
        val boundInputBuffers: List<Pair<String, Bitmap>>,
        val declarations: AgslHelper.AgslDeclarations,
    )

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    internal class CompiledAgslPipeline(
        val baseShader: ConfiguredAgslShader?,
        val baseInputBitmap: Bitmap?,
        val baseBlurRadius: Float,
        val tileMode: Shader.TileMode,
        val fitMode: String,
        val blendMode: StudioEffectsEngine.BlendModeType = StudioEffectsEngine.BlendModeType.NORMAL,
        val blendOpacity: Float = 1.0f,
        val blendOverBase: Boolean = false,
        val postPasses: List<CompiledPostPass>,
        val textOverlays: List<ShaderTextOverlaySpec>,
    ) {
        private var lastFittedW: Int = -1
        private var lastFittedH: Int = -1
        private var bgNode: RenderNode? = null
        @Volatile private var dynamicBaseBitmap: Bitmap? = null

        class CompiledPostPass(
            val shader: ConfiguredAgslShader?,
            val inputShaderName: String,
            val blurRadius: Float,
        )

        fun setDynamicInputFrame(bmp: Bitmap, width: Int, height: Int) {
            dynamicBaseBitmap = bmp
            val bs = baseShader ?: return
            val targetName = when {
                "uInput" in bs.declarations.shaderUniforms -> "uInput"
                bs.declarations.shaderUniforms.isNotEmpty() -> bs.declarations.shaderUniforms.first()
                else -> null
            } ?: return
            val fitted = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
            runCatching { bs.shader.setInputShader(targetName, fitted) }
            val sizeName = "${targetName}Size"
            if (sizeName in bs.declarations.allUniforms) {
                runCatching { bs.shader.setFloatUniform(sizeName, bmp.width.toFloat(), bmp.height.toFloat()) }
            }
        }

        fun updateTimeAndResolution(timeSec: Float, width: Int, height: Int) {
            val sizeChanged = fitMode != "raw" && (width != lastFittedW || height != lastFittedH)
            if (sizeChanged) {
                lastFittedW = width
                lastFittedH = height
            }
            fun syncShader(cfg: ConfiguredAgslShader) {
                if (cfg.hasUResolution) {
                    runCatching { cfg.shader.setFloatUniform("uResolution", width.toFloat(), height.toFloat()) }
                }
                if (cfg.hasUTime) {
                    runCatching { cfg.shader.setFloatUniform("uTime", timeSec) }
                }
                if (sizeChanged) {
                    for ((uName, bmp) in cfg.boundInputShaders) {
                        val s = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
                        runCatching { cfg.shader.setInputShader(uName, s) }
                    }
                    for ((uName, bmp) in cfg.boundInputBuffers) {
                        val s = buildFittedBitmapShader(bmp, width, height, tileMode, fitMode)
                        runCatching { cfg.shader.setInputBuffer(uName, s) }
                    }
                }
            }
            baseShader?.let { syncShader(it) }
            for (p in postPasses) {
                p.shader?.let { syncShader(it) }
            }
        }

        fun buildRenderEffect(): RenderEffect? {
            var effect: RenderEffect? = null
            if (baseBlurRadius > 0f) {
                effect = RenderEffect.createBlurEffect(baseBlurRadius, baseBlurRadius, tileMode)
            }
            for (p in postPasses) {
                var stepEffect: RenderEffect? = null
                val pShader = p.shader
                if (pShader != null) {
                    val inputName = if (p.inputShaderName in pShader.declarations.shaderUniforms) {
                        p.inputShaderName
                    } else {
                        pShader.declarations.shaderUniforms.firstOrNull() ?: p.inputShaderName
                    }
                    stepEffect = RenderEffect.createRuntimeShaderEffect(pShader.shader, inputName)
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

        fun recordToNode(node: RenderNode, width: Int, height: Int, opaque: Boolean, timeMs: Long = 0L) {
            val effect = buildRenderEffect()
            if (textOverlays.isEmpty()) {
                node.setPosition(0, 0, width, height)
                node.setRenderEffect(effect)
                val canvas = node.beginRecording()
                drawShaderBackground(canvas, width, height, opaque)
                node.endRecording()
                return
            }

            // Record shader + blur/post-passes into a child RenderNode so crisp GPU text overlays
            // render cleanly on top without being blurred by the background RenderEffect.
            val child = bgNode ?: RenderNode("pi-agsl-bg").also { bgNode = it }
            child.setPosition(0, 0, width, height)
            child.setRenderEffect(effect)
            val bgCanvas = child.beginRecording()
            drawShaderBackground(bgCanvas, width, height, opaque)
            child.endRecording()

            node.setPosition(0, 0, width, height)
            node.setRenderEffect(null)
            val canvas = node.beginRecording()
            if (!opaque) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }
            canvas.drawRenderNode(child)
            drawShaderTextOverlays(canvas, textOverlays, width, height, timeMs)
            node.endRecording()
        }

        private fun drawShaderBackground(canvas: Canvas, width: Int, height: Int, opaque: Boolean) {
            if (!opaque) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }
            val activeBase = dynamicBaseBitmap ?: baseInputBitmap
            when {
                baseShader != null -> {
                    if (blendOverBase && activeBase != null) {
                        val basePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                            shader = buildFittedBitmapShader(activeBase, width, height, tileMode, fitMode)
                        }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), basePaint)
                        val fxPaint = Paint().apply {
                            shader = baseShader.shader
                            alpha = (blendOpacity * 255f).roundToInt().coerceIn(0, 255)
                            blendMode = toAndroidBlendMode(this@CompiledAgslPipeline.blendMode)
                        }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fxPaint)
                    } else {
                        val paint = Paint().apply { shader = baseShader.shader }
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                    }
                }
                activeBase != null -> {
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        shader = buildFittedBitmapShader(activeBase, width, height, tileMode, fitMode)
                    }
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                }
                else -> {
                    canvas.drawColor(if (opaque) Color.BLACK else Color.TRANSPARENT)
                }
            }
        }

        fun dispose() {
            runCatching { bgNode?.discardDisplayList() }
            bgNode = null
            dynamicBaseBitmap = null
        }
    }

    // ----------------------------------------- Hardware-Accelerated WebView ----

    internal data class WebFrameCaptureSpec(
        val timeMs: Long,
        val evalJs: String?,
        val waitMs: Long,
        val outputFile: File,
        val imageFormat: String,
        val quality: Int,
    )

    internal class WebHostCallbacks(
        val loadLatch: CountDownLatch,
        val loadError: AtomicReference<String?>,
        val consoleErrors: ArrayList<String>,
        val mainHttpStatus: AtomicReference<Int?>,
        val localBaseDir: File?,
        val allowLocalMedia: Boolean,
        val requestCwd: String?,
        val ignoreAboutBlank: AtomicBoolean = AtomicBoolean(false),
        val startedRealLoad: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun recordError(message: String) {
            synchronized(consoleErrors) {
                if (consoleErrors.size < 100) consoleErrors.add(message)
            }
        }
    }

    internal data class WebRenderTarget(
        val loadUrl: String,
        val baseUrlOverride: String?,
        val htmlInline: String,
        val htmlPath: String,
    )

    internal fun resolveWebRenderTarget(
        rawUrl: String,
        rawHtmlInline: String,
        rawHtmlPath: String,
        fieldPrefix: String = "",
    ): WebRenderTarget = resolveWebRenderTargetImpl(rawUrl, rawHtmlInline, rawHtmlPath, fieldPrefix)

    fun startWebRender(context: Context, spec: JSONObject): JSONObject = startWebRenderImpl(context, spec)


    /**
     * Scoped official `WebViewCompat.addWebMessageListener` channel handling BOTH
     * requestAnimationFrame frame handshakes AND Promise-aware async JavaScript evaluation.
     */
    internal class WebMsgBridge(val secret: String) {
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

    internal class OffscreenWebHost(
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val readerThread: HandlerThread?,
        val readerLock: Any,
        val lastHardwareFrame: AtomicReference<Bitmap?>,
        val imageWaitLatch: AtomicReference<CountDownLatch?>,
        val frameSeq: AtomicLong,
        val fallbackReason: String?,
        val initScriptApplied: Boolean,
        val initScriptHandler: ScriptHandler?,
        val msgBridge: WebMsgBridge,
        val supportsWebMessageListener: Boolean,
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val activityIdentity: Int,
        val reusable: Boolean,
        val callbacksRef: AtomicReference<WebHostCallbacks?>,
    ) {
        private val deadFlag = AtomicBoolean(false)
        @Volatile var fatalError: String? = null
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()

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
            callbacksRef.get()?.loadLatch?.countDown()
        }
    }

    internal fun resolveCookieGetUrl(cookiesSpec: JSONObject?, fallbackUrl: String): String? = resolveCookieGetUrlImpl(cookiesSpec, fallbackUrl)

    internal fun resolveCookieGetValue(raw: Any?, fallbackUrl: String): String? = resolveCookieGetValueImpl(raw, fallbackUrl)

    internal fun buildWebStepHelperScript(bridgeName: String, secret: String): String = buildWebStepHelperScriptImpl(bridgeName, secret)

    internal fun jsonStringLiteral(raw: String): String = jsonStringLiteralImpl(raw)

    internal fun buildAsyncEvalWrapper(
        bridgeName: String,
        secret: String,
        token: String,
        script: String,
    ): String = buildAsyncEvalWrapperImpl(bridgeName, secret, token, script)

    // --------------------------------------------------- MediaCodec + Muxer + EGL ----

    internal fun configureVideoEncoder(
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
                        if (bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ) {
                            val qRange = encoderCaps?.qualityRange
                            val targetQ = if (qRange != null) {
                                (qRange.lower + ((qRange.upper - qRange.lower) * 0.80).toInt()).coerceIn(qRange.lower, qRange.upper)
                            } else {
                                80
                            }
                            setInteger(MediaFormat.KEY_QUALITY, targetQ)
                        }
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

    internal fun resolveEncoderDimensions(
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

    internal fun alignDown(value: Int, alignment: Int, minValue: Int): Int {
        val step = alignment.coerceAtLeast(2)
        val aligned = (value / step) * step
        if (aligned >= minValue) return aligned
        return ((minValue + step - 1) / step) * step
    }

    internal fun acquireVideoEncodeSlot(job: MediaJobManager.JobHandle): Boolean {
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

    internal fun encodeSurfaceFrames(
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
        var lastWrittenPtsUs = -1L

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
                                    val fallbackPts = (writtenFrames * 1_000_000L) / fps.toLong()
                                    val rawPts = bufferInfo.presentationTimeUs
                                    val safePts = when {
                                        writtenFrames == 0L -> rawPts.coerceAtLeast(0L)
                                        rawPts > lastWrittenPtsUs -> rawPts
                                        else -> maxOf(fallbackPts, lastWrittenPtsUs + 1L)
                                    }
                                    bufferInfo.presentationTimeUs = safePts
                                    lastWrittenPtsUs = safePts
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

    internal fun parsePathMap(
        spec: JSONObject,
        singleKey: String?,
        singleUniform: String,
        mapKey: String,
    ): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (singleKey != null) {
            optStr(spec, singleKey).trim().takeIf { it.isNotEmpty() }?.let { out[singleUniform] = it }
        }
        spec.optJSONObject(mapKey)?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = optStr(obj, k).trim()
                if (v.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    internal fun resolveCodecMime(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "hevc", "h265", "video/hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        else -> MediaFormat.MIMETYPE_VIDEO_AVC
    }

    internal fun parseBitrateMode(raw: String?): Int? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "vbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        "cbr" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        "cq" -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 bitrateMode：$raw（仅支持 vbr、cbr、cq）。"),
        )
    }

    internal fun parseTileMode(raw: String?): Shader.TileMode = when (raw?.trim()?.lowercase()) {
        null, "", "clamp" -> Shader.TileMode.CLAMP
        "repeat" -> Shader.TileMode.REPEAT
        "mirror" -> Shader.TileMode.MIRROR
        "decal" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Shader.TileMode.DECAL else Shader.TileMode.CLAMP
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 tileMode：$raw（仅支持 clamp、repeat、mirror、decal）。"),
        )
    }

    internal fun parseFitMode(raw: String?): String = when (val v = raw?.trim()?.lowercase().orEmpty()) {
        "", "raw" -> "raw"
        "stretch", "cover", "contain" -> v
        else -> throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的 fitMode：$raw（仅支持 raw、stretch、cover、contain）。"),
        )
    }

    internal fun resolveOutputExtension(mode: String, format: String): String = when {
        mode == "video" -> "mp4"
        mode == "pdf" -> "pdf"
        format == "jpg" || format == "jpeg" -> "jpg"
        format == "webp" -> "webp"
        else -> "png"
    }

    internal fun normalizeImageFormat(format: String): String = when (format.trim().lowercase()) {
        "jpg", "jpeg" -> "jpg"
        "webp" -> "webp"
        else -> "png"
    }

    internal fun resolveImageCompressFormat(format: String, quality: Int): Bitmap.CompressFormat =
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

    internal fun writeCompressedBitmap(bmp: Bitmap, outFile: File, format: String, quality: Int) {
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

    internal fun imageToBitmap(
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

    internal fun parseUniforms(obj: JSONObject?, warnings: MutableList<String>): Map<String, AgslUniform> {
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

    internal fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = optStr(obj, k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    internal fun alignEven(v: Int): Int = if (v % 2 == 0) v else (v - 1).coerceAtLeast(2)
}
