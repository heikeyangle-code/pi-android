package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultVideoFrameProcessor
import androidx.media3.transformer.AssetLoader
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.StudioVfrClockAssetLoaderFactory
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import app.pi.bridge.MediaPathResolver
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Media3 Transformer execution harness: CBR codec capability probing, resumable export guards,
 * synchronous Transformer lifecycle runner, structured error formatting, and render result JSON builder.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioTransformerRunner {

    private fun isCbrBitrateModeSupported(videoMime: String): Boolean = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { t ->
                t.equals(videoMime, ignoreCase = true) &&
                    info.getCapabilitiesForType(t).encoderCapabilities
                        ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
            }
        }
    }.getOrDefault(false)

    /**
     * Checks whether Media3 `Transformer.resume(composition, outputPath, oldFilePath)` is valid
     * (MP4 output, single sequence, no speed-changing effects, existing non-empty prior file).
     */
    internal fun canResumeTransformerExport(
        ir: StudioTimelineIr.TimelineIr,
        composition: Composition,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        resumeFromFile: File?,
    ): Boolean {
        if (resumeFromFile == null || !resumeFromFile.isFile || resumeFromFile.length() <= 0L) return false
        if (resumeFromFile.canonicalPath == outFile.canonicalPath) return false
        if (container != PiMuxerFactory.OutputContainer.MP4) return false
        if (composition.sequences.size != 1) return false
        if (ir.videoClips.any { abs(it.speed - 1f) > 0.001f || it.speedSegments.isNotEmpty() }) return false
        return true
    }

    /**
     * Headless synchronous Media3 audio-only mixer used by [StudioWebAudioFxBaker] to sum
     * multi-track timelines (preserving exact timing, gain, fades, speed/pitch, and automation)
     * into a high-bitrate `.m4a` before applying the true composition-level master `data-fx-chain`.
     */
    internal fun runAudioMixToTempM4a(
        context: Context,
        composition: Composition,
        outFile: File,
    ): Boolean {
        val txThread = HandlerThread("PiStudioMasterAudioMix", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val txHandler = Handler(txThread.looper)
        val doneLatch = CountDownLatch(1)
        val okRef = AtomicBoolean(false)
        val transformerRef = AtomicReference<Transformer?>(null)
        return try {
            txHandler.post {
                try {
                    val decoderFactory = DefaultDecoderFactory.Builder(context)
                        .setEnableDecoderFallback(true)
                        .build()
                    val assetLoaderFactory = DefaultAssetLoaderFactory(
                        context,
                        decoderFactory,
                        Clock.DEFAULT,
                        /* logSessionId= */ null,
                    )
                    val encFactory = DefaultEncoderFactory.Builder(context)
                        .setEnableFallback(true)
                        .setEnableFormatFallback(true)
                        .setRequestedAudioEncoderSettings(
                            AudioEncoderSettings.Builder().setBitrate(256_000).build(),
                        )
                        .build()
                    val transformer = Transformer.Builder(context)
                        .setLooper(txThread.looper)
                        .setUsePlatformDiagnostics(false)
                        .setAssetLoaderFactory(assetLoaderFactory)
                        .setMaxDelayBetweenMuxerSamplesMs(60_000L)
                        .setMuxerFactory(
                            PiMuxerFactory.createTransformerMuxerFactory(
                                PiMuxerFactory.OutputContainer.M4A,
                                isPassthrough = false,
                            ),
                        )
                        .setAudioMimeType("audio/mp4a-latm")
                        .setEncoderFactory(encFactory)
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
                                    okRef.set(true)
                                    doneLatch.countDown()
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException,
                                ) {
                                    okRef.set(false)
                                    doneLatch.countDown()
                                }
                            },
                        )
                        .build()
                    transformerRef.set(transformer)
                    transformer.start(composition, outFile.absolutePath)
                } catch (_: Throwable) {
                    okRef.set(false)
                    doneLatch.countDown()
                }
            }
            val finished = doneLatch.await(90, TimeUnit.SECONDS)
            if (!finished) {
                txHandler.post { runCatching { transformerRef.get()?.cancel() } }
                return false
            }
            okRef.get() && outFile.isFile && outFile.length() > 512L
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { txHandler.removeCallbacksAndMessages(null) }
            runCatching { txThread.quitSafely() }
        }
    }

    internal fun runTransformerSync(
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
        resumeFromFile: File? = null,
        useExternalFrameProgress: Boolean = false,
    ) {
        val txThread = HandlerThread("PiStudioTransformer", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val txHandler = Handler(txThread.looper)
        var glExecutor: ExecutorService? = null
        val doneLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        val pollerRef = AtomicReference<Runnable?>(null)
        val cancelled = AtomicBoolean(job.isCancelled)

        fun releaseResources() {
            runCatching { txHandler.removeCallbacksAndMessages(null) }
            runCatching { glExecutor?.shutdownNow() }
            glExecutor = null
            runCatching { txThread.quitSafely() }
        }

        try {
            job.addCancelHook {
                cancelled.set(true)
                if (txThread.isAlive) {
                    txHandler.post {
                        pollerRef.getAndSet(null)?.let { txHandler.removeCallbacks(it) }
                        runCatching { transformerRef.get()?.cancel() }
                        doneLatch.countDown()
                    }
                }
            }

            if (cancelled.get()) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }

            // Unified Chromium+WebCodecs (Tier 2 with real video) may feed Media3 a solid clock
            // track instead of compressed source video, preventing automatic source-MIME inheritance.
            // When no codec is explicitly requested, inherit only hardware-backed container-safe
            // codecs (MP4/fMP4: AVC/HEVC with a hardware encoder; WEBM: VP9/VP8) so renders match
            // main's codec behavior without falling into software VP9/AV1 encoding or invalid
            // VP8-in-MP4 muxing.
            val inheritedVideoMime = resolveInheritedTier2VideoMime(
                requestedVideoMime = ir.videoMime,
                tier = plan.tier,
                hasRealVideoClips = ir.videoClips.any { !it.isImage },
                clipProbes = plan.clipProbes,
                container = container,
            )
            val (resolvedVideoMime, resolvedAudioMime) = PiMuxerFactory.resolveEffectiveMimes(
                container = container,
                requestedVideoMime = ir.videoMime ?: inheritedVideoMime,
                requestedAudioMime = ir.audioMime,
            )
            val isPassthrough = plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH

            if (!isPassthrough && !container.isAudioOnly) {
                glExecutor = Executors.newSingleThreadExecutor { r ->
                    Thread({
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                        r.run()
                    }, "PiStudioGl").apply { isDaemon = true }
                }
            }

            txHandler.post {
                try {
                    if (cancelled.get()) {
                        doneLatch.countDown()
                        return@post
                    }
                    val decoderFactory = DefaultDecoderFactory.Builder(context)
                        .setEnableDecoderFallback(true)
                        .setShouldConfigureOperatingRate(true)
                        .build()
                    val defaultAssetLoaderFactory = DefaultAssetLoaderFactory(
                        context,
                        decoderFactory,
                        Clock.DEFAULT,
                        /* logSessionId= */ null,
                    )
                    val assetLoaderFactory: AssetLoader.Factory =
                        StudioVfrClockAssetLoaderFactory(defaultAssetLoaderFactory)
                    val builder = Transformer.Builder(context)
                        .setLooper(txThread.looper)
                        .setUsePlatformDiagnostics(false)
                        .setAssetLoaderFactory(assetLoaderFactory)
                        .setMaxDelayBetweenMuxerSamplesMs(60_000L)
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

                    glExecutor?.let { executor ->
                        builder.setVideoFrameProcessorFactory(
                            DefaultVideoFrameProcessor.Factory.Builder()
                                .setExecutorService(executor)
                                .build(),
                        )
                    }

                    val forceAudioReencode = ir.targetSizeMb != null && bitrateOverrideBps == null
                    if (!container.isAudioOnly && resolvedVideoMime != null && !isPassthrough) {
                        builder.setVideoMimeType(resolvedVideoMime)
                    }
                    if (resolvedAudioMime != null && (!plan.passthrough.canTransmuxAudio || forceAudioReencode)) {
                        builder.setAudioMimeType(resolvedAudioMime)
                    }

                    val hasAudio = hasOutputAudio(ir, plan)
                    val needAudioEncoderSettings = !plan.passthrough.canTransmuxAudio || forceAudioReencode
                    val needSmartTrimEncoderFactory = isPassthrough && plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4
                    if (!isPassthrough || needAudioEncoderSettings || needSmartTrimEncoderFactory) {
                        val useCodecDbLiteBitrate = !isPassthrough &&
                            !container.isAudioOnly &&
                            bitrateOverrideBps == null &&
                            ir.bitrate <= 0 &&
                            ir.targetSizeMb == null &&
                            ir.quality.equals("balanced", ignoreCase = true)
                        // Keep VideoEncoderSettings.operatingRate & priority at RATE_UNSET so
                        // Media3 1.11.1 DefaultEncoderFactory.adjustMediaFormatForEncoderPerformanceSettings
                        // automatically applies offline full-speed KEY_PRIORITY=PRIORITY_BEST_EFFORT +
                        // KEY_OPERATING_RATE=Integer.MAX_VALUE (and 1000 on Snapdragon SM8550/SM7450/SM6450
                        // to avoid vendor integer-overflow crashes).
                        val encBuilder = DefaultEncoderFactory.Builder(context)
                            .setEnableFallback(true)
                            .setEnableFormatFallback(true)
                            .setEnableCodecDbLite(true)
                            .setEnableCodecDbLiteBitrate(useCodecDbLiteBitrate)
                            .setCodecPriority(C.PRIORITY_PROCESSING_FOREGROUND)
                        val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                            explicitAudioBitrate = ir.audioBitrate,
                            targetSizeMb = ir.targetSizeMb,
                            durationMs = ir.durationMs,
                            hasAudio = hasAudio,
                        )
                        if (!isPassthrough && !container.isAudioOnly) {
                            val iFrameSec = ir.iFrameIntervalSec ?: if (ir.targetSizeMb != null) 4.0f else 2.0f
                            val vSettingsBuilder = VideoEncoderSettings.Builder()
                                .setiFrameIntervalSeconds(iFrameSec)
                            if (!useCodecDbLiteBitrate) {
                                val effectiveBitrateFps = resolveEffectiveBitrateFps(ir, plan.clipProbes)
                                val targetBps = bitrateOverrideBps ?: StudioSmartPlanner.resolveTargetBitrate(
                                    width = ir.width,
                                    height = ir.height,
                                    fps = effectiveBitrateFps,
                                    quality = ir.quality,
                                    explicitBitrate = ir.bitrate,
                                    targetSizeMb = ir.targetSizeMb,
                                    durationMs = ir.durationMs,
                                    audioBitrate = aBps,
                                    hasAudio = hasAudio,
                                )
                                vSettingsBuilder.setBitrate(targetBps)
                            }
                            ir.maxBFrames?.let { vSettingsBuilder.setMaxBFrames(it) }
                            if (ir.targetSizeMb != null && isCbrBitrateModeSupported(resolvedVideoMime ?: "video/avc")) {
                                vSettingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                            }
                            encBuilder.setRequestedVideoEncoderSettings(vSettingsBuilder.build())
                        }
                        if (aBps > 0) {
                            encBuilder.setRequestedAudioEncoderSettings(
                                AudioEncoderSettings.Builder().setBitrate(aBps).build(),
                            )
                        }
                        builder.setEncoderFactory(encBuilder.build())
                        if (!isPassthrough && !container.isAudioOnly) {
                            builder.setEnsureFileStartsOnVideoFrameEnabled(true)
                            if (ir.portraitEncoding) {
                                builder.setPortraitEncodingEnabled(true)
                            }
                        }
                    }
                    if (isPassthrough && plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4) {
                        // Re-encodes only the partial first GOP [inMs, nextKeyFrame) and stream-copies
                        // the remaining bitstreams with zero elst edit-list rounding quirks.
                        builder.experimentalSetTrimOptimizationEnabled(true)
                    }

                    val transformer = builder.build()
                    transformerRef.set(transformer)
                    if (cancelled.get()) {
                        doneLatch.countDown()
                        return@post
                    }
                    if (outFile.exists()) outFile.delete()
                    if (canResumeTransformerExport(ir, composition, container, outFile, resumeFromFile) && resumeFromFile != null) {
                        transformer.resume(composition, outFile.absolutePath, resumeFromFile.absolutePath)
                    } else {
                        transformer.start(composition, outFile.absolutePath)
                    }

                    if (!useExternalFrameProgress) {
                        val holder = ProgressHolder()
                        val pureHtmlNoVideo = ir.videoClips.isEmpty() && !container.isAudioOnly && bitrateOverrideBps == null
                        val pureHtmlWithAudio = pureHtmlNoVideo && hasAudio
                        val seqCount = composition.sequences.size.coerceAtLeast(1)
                        var lastMappedPct = progressMin - 1
                        val poller = object : Runnable {
                            override fun run() {
                                if (doneLatch.count == 0L || cancelled.get()) return
                                val state = runCatching { transformer.getProgress(holder) }.getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    // Media3 averages progress across sequences. For pure-HTML renders the
                                    // video sequence is a single blank PNG image whose ImageAssetLoader
                                    // reports ~100 immediately on frame 1.
                                    val rawPct = when {
                                        pureHtmlWithAudio && seqCount >= 2 -> {
                                            val basePct = 100.0 / seqCount.toDouble()
                                            (((holder.progress.toDouble() - basePct) * 100.0) / (100.0 - basePct))
                                                .roundToInt()
                                                .coerceIn(0, 100)
                                        }
                                        pureHtmlNoVideo && !hasAudio -> -1
                                        else -> holder.progress
                                    }
                                    if (rawPct >= 0) {
                                        val mapped = (progressMin + ((progressMax - progressMin) * rawPct / 100))
                                            .coerceIn(progressMin, progressMax)
                                        if (mapped > lastMappedPct) {
                                            lastMappedPct = mapped
                                            job.updateProgress(mapped, plan.tier.id)
                                        }
                                    }
                                }
                                txHandler.postDelayed(this, 350L)
                            }
                        }
                        pollerRef.set(poller)
                        txHandler.postDelayed(poller, 350L)
                    }
                } catch (t: Throwable) {
                    errorRef.set(t)
                    doneLatch.countDown()
                }
            }

            val completed = try {
                doneLatch.await(15, TimeUnit.MINUTES)
            } catch (ie: InterruptedException) {
                cancelled.set(true)
                if (txThread.isAlive) txHandler.post { runCatching { transformerRef.get()?.cancel() } }
                runCatching { if (outFile.exists()) outFile.delete() }
                Thread.currentThread().interrupt()
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染线程被中断，任务已中止。", stage = "render"))
            } finally {
                pollerRef.getAndSet(null)?.let { txHandler.removeCallbacks(it) }
            }

            if (!completed) {
                cancelled.set(true)
                if (txThread.isAlive) txHandler.post { runCatching { transformerRef.get()?.cancel() } }
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "视频渲染超时。", stage = "render"))
            }
            if (cancelled.get()) {
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }
            errorRef.get()?.let { err ->
                runCatching { if (outFile.exists()) outFile.delete() }
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, formatRenderError(err, plan.clipProbes), stage = "render"),
                )
            }
        } finally {
            releaseResources()
        }
    }

    internal fun formatRenderError(
        err: Throwable,
        probes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ): String {
        val code = (err as? ExportException)?.errorCode
        val codeName = (err as? ExportException)?.errorCodeName
        val rawTop = err.message?.trim().orEmpty()
        // Collect concise root causes without burying them behind giant CodecInfo{...} / MediaFormat{...} dumps
        val causes = ArrayList<String>()
        val seen = HashSet<Throwable>()
        var cur: Throwable? = err.cause
        var depth = 0
        while (cur != null && seen.add(cur) && depth < 4) {
            val cName = cur.javaClass.simpleName
            val cMsg = compactCodecDump(cur.message?.trim().orEmpty())
            if (cMsg.isNotEmpty() && cMsg != rawTop) {
                causes.add("cause($cName): $cMsg")
            }
            cur = cur.cause
            depth++
        }
        val cleanTop = compactCodecDump(rawTop)
        val joinedRaw = (rawTop + " " + causes.joinToString(" ")).lowercase(Locale.US)

        // Surface actionable diagnosis FIRST for common hardware decoder/encoder/muxer failures
        val hint = when {
            code == ExportException.ERROR_CODE_DECODING_FAILED ||
                code == ExportException.ERROR_CODE_DECODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> {
                val badProbe = probes.firstOrNull { !it.decoderSupported && !it.decoderIssue.isNullOrBlank() }
                when {
                    badProbe != null -> "${badProbe.decoderIssue} 建议：先转为 H.264 4:2:0 (yuv420p) 后重试。"
                    joinedRaw.contains("444") || joinedRaw.contains("profile=244") || joinedRaw.contains("profile=256") ->
                        "源视频疑似 H.264 4:4:4 (yuv444p)，Android 硬件与软件解码器仅支持 4:2:0 (yuv420p)。建议：用 -pix_fmt yuv420p 重新转码后重试。"
                    else ->
                        "源视频解码失败（常见原因：yuv444p/4:2:2 像素格式、高规格档位或损坏码流不被本机解码器支持）。建议：先转为标准 H.264 yuv420p 后重试。"
                }
            }
            code == ExportException.ERROR_CODE_ENCODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED ->
                "视频硬件编码器初始化或编码失败（可能超出分辨率/帧率/码率上限或编码器被占用）。建议：尝试降低分辨率或改用 H.264（--codec h264）后重试。"
            code == ExportException.ERROR_CODE_MUXING_FAILED ||
                code == ExportException.ERROR_CODE_MUXING_TIMEOUT ->
                "封装器写入失败或超时（可能是音视频轨道编码不兼容目标容器或存储空间不足）。"
            else -> null
        }

        val sb = StringBuilder("渲染失败")
        if (codeName != null && code != null) {
            sb.append(" [").append(codeName).append(" (").append(code).append(")]")
        }
        if (hint != null) {
            sb.append("：").append(hint)
            if (cleanTop.isNotEmpty() || causes.isNotEmpty()) {
                sb.append(" [详情: ")
                if (cleanTop.isNotEmpty()) sb.append(cleanTop)
                if (causes.isNotEmpty()) {
                    if (cleanTop.isNotEmpty()) sb.append(" | ")
                    sb.append(causes.first())
                }
                sb.append("]")
            }
        } else {
            if (cleanTop.isNotEmpty()) {
                sb.append("：").append(cleanTop)
            }
            if (causes.isNotEmpty()) {
                sb.append(" | ").append(causes.first())
            }
        }
        return sb.toString()
    }

    private fun compactCodecDump(msg: String): String {
        if (msg.isEmpty()) return ""
        val collapsed = msg
            .replace(Regex("CodecInfo\\{[^}]{40,}\\}"), "CodecInfo{...}")
            .replace(Regex("MediaFormat\\{[^}]{60,}\\}"), "MediaFormat{...}")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (collapsed.length > 220) collapsed.take(217) + "..." else collapsed
    }

    internal fun ensureSolidCanvasPng(context: Context, colorArgb: Int): File {
        val hex = String.format(Locale.US, "%08x", colorArgb)
        val cacheDir = File(context.cacheDir, "studio_canvas").apply { mkdirs() }
        val file = File(cacheDir, "canvas_$hex.png")
        if (file.isFile && file.length() > 32L) return file
        val tmp = File(cacheDir, "canvas_${hex}_${System.nanoTime()}.tmp")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(colorArgb)
        try {
            FileOutputStream(tmp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            if (!tmp.renameTo(file) && !file.isFile) {
                tmp.copyTo(file, overwrite = true)
            }
        } finally {
            bmp.recycle()
            if (tmp.exists()) runCatching { tmp.delete() }
        }
        return file
    }

    internal fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> {
        val maxSafeMs = if (durationMs > 120L) durationMs - 80L else max(0L, durationMs)
        val explicitArr = spec.optJSONArray("verifyTimesMs")
        if (explicitArr != null && explicitArr.length() > 0) {
            val out = ArrayList<Long>()
            for (i in 0 until min(explicitArr.length(), 6)) {
                val v = explicitArr.optDouble(i, -1.0)
                if (v >= 0.0) out.add(v.toLong().coerceIn(0L, maxSafeMs))
            }
            return out.distinct().sorted()
        }
        val raw = spec.opt("verifyFrames") ?: return emptyList()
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
                    if (v >= 0.0) out.add(v.toLong().coerceIn(0L, maxSafeMs))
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

    internal fun hasOutputAudio(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
    ): Boolean {
        if (ir.audioTracks.isNotEmpty()) return true
        return ir.videoClips.withIndex().any { (idx, clip) ->
            if (!clip.hasAudio || clip.isImage) return@any false
            val probe = plan.clipProbes.getOrNull(idx)
            probe == null || !probe.valid || probe.hasAudio
        }
    }

    /**
     * Collects deduplicated human-readable warnings and structured lint warning issues from IR,
     * planner notes, and runtime warnings so `render`, `preview`, and `still` never silently drop
     * deprecated fields.
     */
    internal fun collectResultWarnings(
        ir: StudioTimelineIr.TimelineIr,
        planWarnings: List<String> = emptyList(),
        runtimeWarnings: List<String> = emptyList(),
    ): Pair<List<String>, JSONArray> {
        val out = LinkedHashSet<String>()
        val issuesArr = JSONArray()
        for (iss in ir.issues) {
            if (iss.severity != "warning") continue
            val suffix = if (iss.fix.isNotBlank()) "（${iss.fix}）" else ""
            out.add("[${iss.rule}] ${iss.message}$suffix")
            issuesArr.put(iss.toJson())
        }
        for (w in planWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        for (w in runtimeWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        return out.toList() to issuesArr
    }

    internal fun attachWarnings(
        target: JSONObject,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        runtimeWarnings: List<String>,
    ) {
        val (warnings, issuesArr) = collectResultWarnings(ir, plan.warnings, runtimeWarnings)
        if (warnings.isNotEmpty()) {
            target.put("warnings", JSONArray(warnings))
        }
        if (issuesArr.length() > 0) {
            target.put("issues", issuesArr)
        }
    }

    internal fun buildResultJson(
        context: Context,
        outFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        elapsedMs: Long,
        cacheHit: Boolean,
        verifyFrames: List<InPipelineFrameTapEffect.CapturedFrame>,
        parallelUsed: Int,
        runtimeWarnings: List<String> = emptyList(),
        captureDiagnostics: StudioGpuEffects.StudioCaptureDiagnostics? = null,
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
        val result = JSONObject()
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
        if (captureDiagnostics != null) {
            result.put("captureDiagnostics", captureDiagnostics.toJson())
        }
        attachWarnings(result, ir, plan, runtimeWarnings)
        return result
    }

    /**
     * Resolves the nominal output frame rate used for bitrate budgeting so 60fps/120fps real
     * footage (including HTML templates with default `data-fps="30"`) receives a matching bitrate
     * budget instead of being starved at 30fps.
     */
    internal fun resolveEffectiveBitrateFps(
        ir: StudioTimelineIr.TimelineIr,
        clipProbes: List<StudioSmartPlanner.StreamProbe?>,
    ): Int {
        if (ir.motionBlur?.enabled == true) return ir.fps
        var maxSourceFps = 0f
        for ((idx, clip) in ir.videoClips.withIndex()) {
            if (clip.isImage) continue
            if (StudioMedia3Effects.hasSpeedUp(clip.speed, clip.speedSegments) || clip.speedSegments.isNotEmpty()) {
                continue
            }
            val probe = clipProbes.getOrNull(idx) ?: continue
            if (!probe.valid || !probe.hasVideo || !probe.frameRate.isFinite() || probe.frameRate <= 1f) continue
            val safeSpeed = if (clip.speed.isFinite() && clip.speed > 0.01f) clip.speed else 1f
            val eff = if (safeSpeed < 0.99f) probe.frameRate * safeSpeed else probe.frameRate
            if (eff > maxSourceFps) maxSourceFps = eff
        }
        return if (maxSourceFps > 1f) maxSourceFps.roundToInt().coerceIn(1, 120) else ir.fps
    }

    internal fun resolveInheritedTier2VideoMime(
        requestedVideoMime: String?,
        tier: StudioTimelineIr.RenderTier,
        hasRealVideoClips: Boolean,
        clipProbes: List<StudioSmartPlanner.StreamProbe>,
        container: PiMuxerFactory.OutputContainer,
        hasHardwareEncoder: (String) -> Boolean? = PiMuxerFactory::isHardwareEncoderAvailableOnDevice,
    ): String? {
        if (requestedVideoMime != null) return null
        if (tier != StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES) return null
        if (!hasRealVideoClips) return null
        val sourceMime = clipProbes
            .firstOrNull { it.valid && it.hasVideo && !it.videoMime.isNullOrBlank() }
            ?.videoMime
            ?.lowercase(java.util.Locale.US)
            ?: return null
        return when (container) {
            PiMuxerFactory.OutputContainer.MP4,
            PiMuxerFactory.OutputContainer.FMP4 -> {
                if ((sourceMime == "video/avc" || sourceMime == "video/hevc") &&
                    hasHardwareEncoder(sourceMime) != false
                ) {
                    sourceMime
                } else {
                    null
                }
            }
            PiMuxerFactory.OutputContainer.WEBM -> {
                if (sourceMime == "video/x-vnd.on2.vp9" || sourceMime == "video/x-vnd.on2.vp8") {
                    sourceMime
                } else {
                    null
                }
            }
            else -> null
        }
    }
}
