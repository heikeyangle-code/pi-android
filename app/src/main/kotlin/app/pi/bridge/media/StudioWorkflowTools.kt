package app.pi.bridge.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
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
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.VideoComposeEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Studio workflow automation tools built directly on official Media3 1.11.1 APIs:
 *  - [resolveOutputQualitySpec]: semantic quality ladder (`draft|low|medium|high|master` / `1..5`) +
 *    exact `targetSizeMb` bitrate calculation
 *  - [planBeatSnaps]: beat/bar/half_bar/onset clip cut alignment (`trim` or `speed` mode)
 *  - [prepareVideoAssets]: content-addressed asset normalization cache (rotation bake, CFR, H.264 SDR)
 *    with LRU disk quota & `PiMemoryTrimmer` hook
 *  - [extractSampleAndVerifyFrames] & [generateTimelineStrip]: official Media3 `FrameExtractor`
 *    EXACT frame sampling, pixel luma & center-black-square verification, crops, and timeline strips
 *  - [buildTemplateHtml]: 5 offline cinema typography templates (`title`, `chapter`, `lower_third`,
 *    `quote`, `credit`) for `web_render`
 */
@OptIn(UnstableApi::class)
object StudioWorkflowTools {

    const val PREPARED_CACHE_DIR = "pi-prepared-assets"
    private const val MAX_PREPARED_CACHE_BYTES = 512L * 1024L * 1024L
    private const val FRAME_TIMEOUT_SEC = 15L
    private const val PREPARE_TIMEOUT_SEC = 300L

    private val prepThread: HandlerThread by lazy {
        HandlerThread("pi-asset-prep").apply { start() }
    }
    private val prepHandler: Handler by lazy { Handler(prepThread.looper) }

    // ----------------------------------------- Semantic Quality Ladder ----

    data class QualityPlan(
        val tier: String,
        val width: Int,
        val height: Int,
        val fps: Float,
        val targetVideoBitrate: Int,
        val targetAudioBitrate: Int,
        val iFrameIntervalSec: Float,
        val maxBFrames: Int?,
        val isDraft: Boolean,
        val bitrateReason: String,
    )

    private fun evenDim(v: Int): Int = ((v.coerceAtLeast(64) + 1) / 2) * 2

    /**
     * Pure-JVM-testable output quality & file-size solver supporting:
     *  - `quality`: `"draft"`|`1`, `"low"`|`2`, `"medium"`|`"standard"`|`3`, `"high"`|`4`, `"master"`|`5`
     *  - `targetSizeMb`: computes exact video bitrate `(targetBytes * 8 * 0.96 / durationSec) - audioBitrate`
     *  - `explicitBitrate` overrides quality ladder if > 0
     */
    fun resolveOutputQualitySpec(
        rawQuality: Any?,
        targetSizeMb: Double?,
        explicitBitrate: Int,
        explicitAudioBitrate: Int,
        baseWidth: Int,
        baseHeight: Int,
        explicitFps: Float?,
        estimatedDurationMs: Long,
    ): QualityPlan {
        val tier = when (rawQuality) {
            is Number -> when (rawQuality.toInt().coerceIn(1, 5)) {
                1 -> "draft"
                2 -> "low"
                3 -> "medium"
                4 -> "high"
                else -> "master"
            }
            is String -> when (rawQuality.trim().lowercase(Locale.US)) {
                "draft", "preview", "fast", "1" -> "draft"
                "low", "compact", "2" -> "low"
                "medium", "standard", "balanced", "default", "3", "" -> "medium"
                "high", "crisp", "4" -> "high"
                "master", "ultra", "pro", "5" -> "master"
                else -> throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.BAD_REQUEST,
                        "output.quality 不支持：'$rawQuality'（支持 draft / low / medium / high / master 或 1..5）。",
                        stage = "validation",
                    ),
                )
            }
            else -> "medium"
        }

        val isDraft = tier == "draft"
        val safeW = evenDim(baseWidth.coerceAtLeast(160))
        val safeH = evenDim(baseHeight.coerceAtLeast(160))

        // Draft mode downscales short side to 540p (preserving exact aspect ratio, never upscaling) for 5-8x faster renders.
        val (outW, outH) = if (isDraft) {
            val shortSide = min(safeW, safeH)
            if (shortSide > 540) {
                val scale = 540.0 / shortSide.toDouble()
                evenDim((safeW * scale).roundToInt()) to evenDim((safeH * scale).roundToInt())
            } else {
                safeW to safeH
            }
        } else {
            safeW to safeH
        }

        val fps = when {
            explicitFps != null && !explicitFps.isNaN() && explicitFps > 0f -> explicitFps.coerceIn(10f, 120f)
            isDraft -> 24f
            else -> 30f
        }

        val audioBr = when {
            explicitAudioBitrate > 0 -> explicitAudioBitrate.coerceIn(32_000, 512_000)
            isDraft -> 96_000
            tier == "low" -> 128_000
            tier == "master" -> 256_000
            else -> 192_000
        }

        val bpp = when (tier) {
            "draft" -> 0.08
            "low" -> 0.10
            "medium" -> 0.17
            "high" -> 0.26
            "master" -> 0.42
            else -> 0.17
        }
        val maxCap = if (tier == "master") 60_000_000L else if (tier == "high") 45_000_000L else 35_000_000L
        val minFloor = if (isDraft) 600_000L else 1_200_000L

        val computedVideoBr: Int
        val reason: String
        if (explicitBitrate > 0) {
            computedVideoBr = explicitBitrate.coerceIn(200_000, 100_000_000)
            reason = "explicit_bitrate"
        } else if (targetSizeMb != null && !targetSizeMb.isNaN() && targetSizeMb > 0.05 && estimatedDurationMs > 0L) {
            val durSec = (estimatedDurationMs / 1000.0).coerceAtLeast(0.5)
            // Reserve 12% container/mux + encoder rate-control overhead so hardware encoders stay within targetSizeMb
            val totalBps = (targetSizeMb * 1_048_576.0 * 8.0 * 0.88) / durSec
            computedVideoBr = (totalBps - audioBr).toLong().coerceIn(150_000L, 80_000_000L).toInt()
            reason = "target_size_mb(${String.format(Locale.US, "%.2f", targetSizeMb)}MB)"
        } else {
            computedVideoBr = (outW.toLong() * outH.toLong() * fps.toDouble() * bpp)
                .toLong()
                .coerceIn(minFloor, maxCap)
                .toInt()
            reason = "quality_tier($tier)"
        }

        return QualityPlan(
            tier = tier,
            width = outW,
            height = outH,
            fps = fps,
            targetVideoBitrate = computedVideoBr,
            targetAudioBitrate = audioBr,
            iFrameIntervalSec = if (isDraft) 1.0f else 2.0f,
            maxBFrames = if (isDraft) 0 else null,
            isDraft = isDraft,
            bitrateReason = reason,
        )
    }

    // ------------------------------------------- Beat-Sync Cut Alignment ----

    data class BeatSyncClipInput(
        val index: Int,
        val durationMs: Long,
        val gapMs: Long,
        val incomingOverlapMs: Long,
        val currentSpeed: Float,
        val maxAvailableDurationMs: Long,
        val isImage: Boolean,
    )

    data class BeatSyncAdjustment(
        val clipIndex: Int,
        val originalEndMs: Long,
        val snappedEndMs: Long,
        val shiftMs: Long,
        val newDurationMs: Long,
        val newSpeed: Float,
        val appliedMode: String,
    )

    data class BeatSyncResult(
        val cutOn: String,
        val mode: String,
        val gridCount: Int,
        val adjustments: List<BeatSyncAdjustment>,
    ) {
        fun toJson(bpm: Double): JSONObject = JSONObject().apply {
            put("bpm", (bpm * 10.0).roundToInt() / 10.0)
            put("cutOn", cutOn)
            put("mode", mode)
            put("gridCount", gridCount)
            put("snappedCuts", adjustments.size)
            put(
                "adjustments",
                JSONArray().apply {
                    for (a in adjustments) {
                        put(
                            JSONObject().apply {
                                put("clipIndex", a.clipIndex)
                                put("originalEndMs", a.originalEndMs)
                                put("snappedEndMs", a.snappedEndMs)
                                put("shiftMs", a.shiftMs)
                                put("newDurationMs", a.newDurationMs)
                                if (a.appliedMode == "speed") {
                                    put("newSpeed", (a.newSpeed * 1000.0).roundToInt() / 1000.0)
                                }
                                put("appliedMode", a.appliedMode)
                            },
                        )
                    }
                },
            )
        }
    }

    /**
     * Pure-JVM-testable beat/bar/onset cut snapping planner.
     * Snaps each clip's end boundary onto the nearest beat grid point within `[ -maxShiftMs, +maxShiftMs ]`
     * without inventing custom audio DSP (consumes beats/onsets produced by `MediaAnalyzerEngine`).
     */
    fun planBeatSnaps(
        clips: List<BeatSyncClipInput>,
        beatsMs: List<Long>,
        onsetsMs: List<Long>,
        cutOn: String = "beat",
        beatsPerBar: Int = 4,
        offsetMs: Long = 0L,
        maxShiftMs: Long = 450L,
        mode: String = "trim",
        startClip: Int = 0,
        endClip: Int = (clips.size - 2).coerceAtLeast(0),
    ): BeatSyncResult {
        val normCutOn = cutOn.trim().lowercase(Locale.US).ifEmpty { "beat" }
        val normMode = if (mode.trim().lowercase(Locale.US) == "speed") "speed" else "trim"
        val bpb = beatsPerBar.coerceIn(2, 12)
        val rawGrid: List<Long> = when (normCutOn) {
            "onset", "onsets" -> onsetsMs
            "bar", "bars", "downbeat" -> beatsMs.filterIndexed { idx, _ -> idx % bpb == 0 }
            "half_bar", "halfbar" -> {
                val step = (bpb / 2).coerceAtLeast(1)
                beatsMs.filterIndexed { idx, _ -> idx % step == 0 }
            }
            else -> beatsMs
        }
        val grid = rawGrid.map { (it + offsetMs).coerceAtLeast(0L) }.distinct().sorted()
        if (grid.isEmpty() || clips.size < 2) {
            return BeatSyncResult(normCutOn, normMode, grid.size, emptyList())
        }

        val adjustments = ArrayList<BeatSyncAdjustment>()
        var cursorMs = 0L
        val safeStart = startClip.coerceIn(0, clips.lastIndex)
        val safeEnd = endClip.coerceIn(safeStart, (clips.size - 2).coerceAtLeast(0))

        for (i in clips.indices) {
            val c = clips[i]
            val startMs = if (i == 0) {
                c.gapMs.coerceAtLeast(0L)
            } else if (c.gapMs > 0L) {
                cursorMs + c.gapMs
            } else {
                (cursorMs - c.incomingOverlapMs).coerceAtLeast(0L)
            }
            val origEndMs = startMs + c.durationMs
            var finalDurMs = c.durationMs
            var finalSpeed = c.currentSpeed

            if (i in safeStart..safeEnd) {
                val nearest = findNearestGridPoint(grid, origEndMs)
                if (nearest != null) {
                    val shift = nearest - origEndMs
                    if (abs(shift) in 15L..maxShiftMs) {
                        val desiredDur = (c.durationMs + shift).coerceAtLeast(250L)
                        if (normMode == "speed" && !c.isImage) {
                            val candidateSpeed = (c.currentSpeed.toDouble() * c.durationMs.toDouble() / desiredDur.toDouble()).toFloat()
                            if (candidateSpeed in 0.72f..1.38f) {
                                finalDurMs = desiredDur
                                finalSpeed = candidateSpeed
                                adjustments.add(
                                    BeatSyncAdjustment(
                                        clipIndex = c.index,
                                        originalEndMs = origEndMs,
                                        snappedEndMs = startMs + finalDurMs,
                                        shiftMs = finalDurMs - c.durationMs,
                                        newDurationMs = finalDurMs,
                                        newSpeed = finalSpeed,
                                        appliedMode = "speed",
                                    ),
                                )
                            }
                        } else {
                            // Trim/extend clip cleanly within available source bounds (images can extend freely)
                            val clampedDur = if (c.isImage || c.maxAvailableDurationMs <= 0L) {
                                desiredDur
                            } else {
                                desiredDur.coerceAtMost(c.maxAvailableDurationMs)
                            }
                            val actualShift = clampedDur - c.durationMs
                            if (abs(actualShift) >= 15L && abs(actualShift) <= maxShiftMs) {
                                finalDurMs = clampedDur
                                adjustments.add(
                                    BeatSyncAdjustment(
                                        clipIndex = c.index,
                                        originalEndMs = origEndMs,
                                        snappedEndMs = startMs + finalDurMs,
                                        shiftMs = actualShift,
                                        newDurationMs = finalDurMs,
                                        newSpeed = finalSpeed,
                                        appliedMode = "trim",
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            cursorMs = startMs + finalDurMs
        }
        return BeatSyncResult(normCutOn, normMode, grid.size, adjustments)
    }

    private fun findNearestGridPoint(sorted: List<Long>, target: Long): Long? {
        if (sorted.isEmpty()) return null
        val pos = sorted.binarySearch(target)
        if (pos >= 0) return sorted[pos]
        val ins = -pos - 1
        val left = if (ins > 0) sorted[ins - 1] else null
        val right = if (ins < sorted.size) sorted[ins] else null
        return when {
            left == null -> right
            right == null -> left
            abs(target - left) <= abs(right - target) -> left
            else -> right
        }
    }

    // ----------------------------------------- Prepared Assets Cache ----

    data class PrepareAssetsReport(
        val totalChecked: Int,
        val cachedHits: Int,
        val transcoded: Int,
        val skippedClean: Int,
        val cacheDir: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("totalChecked", totalChecked)
            put("cachedHits", cachedHits)
            put("transcoded", transcoded)
            put("skippedClean", skippedClean)
            put("cacheDir", cacheDir)
        }
    }

    /**
     * Trims the content-addressed prepared assets disk cache. Called by `PiMemoryTrimmer` on
     * aggressive memory pressure and automatically after writing new prepared assets.
     */
    fun trimPreparedAssetCache(context: Context, aggressive: Boolean = false) {
        val dir = File(context.cacheDir, PREPARED_CACHE_DIR)
        if (!dir.isDirectory) return
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        if (aggressive) {
            for (f in files) runCatching { f.delete() }
            return
        }
        var totalBytes = files.sumOf { it.length() }
        for (f in files) {
            if (totalBytes <= MAX_PREPARED_CACHE_BYTES) break
            val sz = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                totalBytes -= sz
            }
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    /**
     * Content-addressed asset normalization gate (`prepareAssets: true`):
     * Inspects video clips for rotation metadata (`!= 0`), HEVC/VP9/AV1, HDR transfer, or excessive
     * dimensions and normalizes dirty phone clips ONCE into `cacheDir/pi-prepared-assets/<sha256>.mp4`
     * (baked upright rotation, CFR, SDR H.264 + AAC) via official Media3 `Transformer`.
     * Already-clean clips are untouched (`0 ms`). Mutates cloned `clipsJson` entries in-place to point
     * to the cached prepared files.
     */
    fun prepareVideoAssets(
        context: Context,
        clipsJson: JSONArray,
        targetFps: Float = 30f,
        maxLongSide: Int = 1920,
        forceSdr: Boolean = true,
        onProgress: ((Int, String) -> Unit)? = null,
    ): PrepareAssetsReport {
        val cacheDir = File(context.cacheDir, PREPARED_CACHE_DIR).apply { mkdirs() }
        var totalChecked = 0
        var cachedHits = 0
        var transcoded = 0
        var skippedClean = 0

        val totalClips = clipsJson.length().coerceAtLeast(1)
        for (i in 0 until clipsJson.length()) {
            val clip = clipsJson.optJSONObject(i) ?: continue
            val rawSrc = clip.optString("source").trim()
            if (rawSrc.isEmpty() || clip.optBoolean("isImage", false) || clip.has("freezeAtMs")) continue
            val ext = rawSrc.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif", "avif", "wav", "mp3", "m4a", "aac", "ogg", "flac")) {
                continue
            }
            val uri = runCatching { MediaPathResolver.resolveInputUri(context, rawSrc) }.getOrNull() ?: continue
            totalChecked++

            val probe = inspectForNormalization(context, uri)
            val needsNorm = probe.rotation != 0 ||
                (forceSdr && probe.isHdr) ||
                (probe.videoMime != null && !probe.videoMime.equals(MimeTypes.VIDEO_H264, true)) ||
                maxOf(probe.width, probe.height) > maxLongSide

            if (!needsNorm) {
                skippedClean++
                continue
            }

            val localFile = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) File(uri.path!!) else null
            val fingerprint = sha256Hex(
                "${localFile?.canonicalPath ?: uri}|${localFile?.length() ?: 0}|${localFile?.lastModified() ?: 0}|${targetFps.roundToInt()}|$maxLongSide|$forceSdr|v1",
            )
            val cachedFile = File(cacheDir, "prep_$fingerprint.mp4")
            if (cachedFile.isFile && cachedFile.length() > 1024L) {
                cachedFile.setLastModified(System.currentTimeMillis())
                clip.put("source", cachedFile.absolutePath)
                cachedHits++
                continue
            }

            onProgress?.invoke(((i * 100) / totalClips).coerceIn(1, 95), "preparing_asset_${i + 1}/$totalClips")
            val tmpFile = File(cacheDir, "prep_${fingerprint}_${System.nanoTime()}.tmp.mp4")
            try {
                normalizeSingleVideoWithMedia3(
                    context = context,
                    uri = uri,
                    outFile = tmpFile,
                    displayW = probe.displayWidth,
                    displayH = probe.displayHeight,
                    targetFps = targetFps,
                    maxLongSide = maxLongSide,
                    forceSdr = forceSdr,
                )
                if (!tmpFile.renameTo(cachedFile)) {
                    tmpFile.copyTo(cachedFile, overwrite = true)
                    tmpFile.delete()
                }
                clip.put("source", cachedFile.absolutePath)
                transcoded++
            } catch (_: Throwable) {
                runCatching { if (tmpFile.exists()) tmpFile.delete() }
                // Non-fatal: keep original source so Transformer handles it directly.
            }
        }
        trimPreparedAssetCache(context, aggressive = false)
        return PrepareAssetsReport(
            totalChecked = totalChecked,
            cachedHits = cachedHits,
            transcoded = transcoded,
            skippedClean = skippedClean,
            cacheDir = MediaPathResolver.toGuestPath(context, cacheDir),
        )
    }

    private data class NormProbe(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val isHdr: Boolean,
        val videoMime: String?,
    ) {
        val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
        val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
    }

    private fun inspectForNormalization(context: Context, uri: Uri): NormProbe {
        var w = 0
        var h = 0
        var rot = 0
        var isHdr = false
        var mime: String? = null
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rot = ((mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0) % 360 + 360) % 360
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val transfer = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: -1
                if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
                    isHdr = true
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { mmr.release() }
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) {
                    mime = m
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { extractor.release() }
        }
        return NormProbe(w, h, rot, isHdr, mime)
    }

    private fun normalizeSingleVideoWithMedia3(
        context: Context,
        uri: Uri,
        outFile: File,
        displayW: Int,
        displayH: Int,
        targetFps: Float,
        maxLongSide: Int,
        forceSdr: Boolean,
    ) {
        val effects = ArrayList<Effect>()
        val longSide = maxOf(displayW, displayH)
        val (outW, outH) = if (longSide > maxLongSide && displayW > 0 && displayH > 0) {
            val scale = maxLongSide.toDouble() / longSide.toDouble()
            evenDim((displayW * scale).roundToInt()) to evenDim((displayH * scale).roundToInt())
        } else if (displayW > 0 && displayH > 0) {
            evenDim(displayW) to evenDim(displayH)
        } else {
            1080 to 1920
        }
        effects.add(Presentation.createForWidthAndHeight(outW, outH, Presentation.LAYOUT_SCALE_TO_FIT))
        effects.add(VideoComposeEngine.SafeFrameDropEffect(targetFps.coerceIn(15f, 60f)))

        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setEffects(Effects(emptyList(), effects))
            .build()
        val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(item).build()))
            .setHdrMode(
                if (forceSdr) Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                else Composition.HDR_MODE_KEEP_HDR,
            )
            .build()

        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val bitrate = VideoComposeEngine.computeDefaultVideoBitrate(outW, outH, targetFps)
        val encFactory = DefaultEncoderFactory.Builder(context)
            .setEnableFallback(true)
            .setEnableCodecDbLite(false)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(bitrate)
                    .setiFrameIntervalSeconds(1.0f)
                    .build(),
            )
            .build()

        val activeTransformer = AtomicReference<Transformer?>(null)
        prepHandler.post {
            try {
                val tb = Transformer.Builder(context)
                    .setLooper(prepThread.looper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encFactory)
                    .setMaxDelayBetweenMuxerSamplesMs(30_000L)
                if (outH > outW) tb.setPortraitEncodingEnabled(true)
                val transformer = tb.addListener(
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
                activeTransformer.set(transformer)
                transformer.start(comp, outFile.absolutePath)
            } catch (err: Throwable) {
                activeTransformer.set(null)
                failure.set(err)
                latch.countDown()
            }
        }
        val ok = latch.await(PREPARE_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!ok) {
            val cancelDone = CountDownLatch(1)
            prepHandler.post {
                activeTransformer.getAndSet(null)?.let { runCatching { it.cancel() } }
                cancelDone.countDown()
            }
            cancelDone.await(3L, TimeUnit.SECONDS)
            throw RuntimeException("素材预处理超时（${PREPARE_TIMEOUT_SEC}s）")
        }
        failure.get()?.let { throw it }
    }

    // ----------------------------- Frame Verification & Timeline Strip ----

    data class FrameLumaMetrics(
        val meanLuma: Double,
        val minLuma: Int,
        val maxLuma: Int,
        val lumaStdDev: Double,
        val clippedLowPct: Double,
        val clippedHighPct: Double,
        val isNearBlack: Boolean,
        val isNearWhite: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("meanLuma", (meanLuma * 10.0).roundToInt() / 10.0)
            put("minLuma", minLuma)
            put("maxLuma", maxLuma)
            put("lumaStdDev", (lumaStdDev * 10.0).roundToInt() / 10.0)
            put("clippedLowPct", (clippedLowPct * 10.0).roundToInt() / 10.0)
            put("clippedHighPct", (clippedHighPct * 10.0).roundToInt() / 10.0)
            put("isNearBlack", isNearBlack)
            put("isNearWhite", isNearWhite)
        }
    }

    /**
     * Pure-JVM-testable standard ITU-R BT.709 (Rec.709) luma & exposure meter (`signalstats` equivalent):
     * computes mean/min/max luma, RMS contrast (`lumaStdDev`), shadow/highlight clipping percentages
     * (`luma <= 8` / `luma >= 247`), and near-black / near-white fade detection.
     */
    fun analyzeFramePixels(pixels: IntArray, width: Int, height: Int): FrameLumaMetrics {
        if (pixels.isEmpty() || width <= 0 || height <= 0) {
            return FrameLumaMetrics(0.0, 0, 0, 0.0, 100.0, 0.0, isNearBlack = true, isNearWhite = false)
        }
        val step = maxOf(1, min(width, height) / 96)
        var sum = 0.0
        var sumSq = 0.0
        var cnt = 0L
        var minL = 255
        var maxL = 0
        var lowClip = 0L
        var highClip = 0L
        var y = 0
        while (y < height) {
            val rowOff = y * width
            var x = 0
            while (x < width) {
                val c = pixels[rowOff + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val l = (0.2126 * r + 0.7152 * g + 0.0722 * b).coerceIn(0.0, 255.0)
                val li = l.roundToInt().coerceIn(0, 255)
                sum += l
                sumSq += l * l
                cnt++
                if (li < minL) minL = li
                if (li > maxL) maxL = li
                if (li <= 8) lowClip++
                if (li >= 247) highClip++
                x += step
            }
            y += step
        }
        val invCnt = if (cnt > 0L) 1.0 / cnt.toDouble() else 0.0
        val meanLuma = sum * invCnt
        val variance = (sumSq * invCnt - meanLuma * meanLuma).coerceAtLeast(0.0)
        val stdDev = sqrt(variance)
        val clippedLowPct = lowClip * 100.0 * invCnt
        val clippedHighPct = highClip * 100.0 * invCnt

        return FrameLumaMetrics(
            meanLuma = meanLuma,
            minLuma = minL,
            maxLuma = maxL,
            lumaStdDev = stdDev,
            clippedLowPct = clippedLowPct,
            clippedHighPct = clippedHighPct,
            isNearBlack = meanLuma < 8.0 && maxL < 24,
            isNearWhite = meanLuma > 247.0 && minL > 231,
        )
    }

    internal fun measureNativeRegionVsSurround(
        fullBmp: Bitmap,
        regionSpec: Any,
        compareMode: String?,
    ): JSONObject? {
        val rect = resolveCropRect(regionSpec, fullBmp.width, fullBmp.height) ?: return null
        val w = fullBmp.width
        val h = fullBmp.height
        val rw = rect.width().coerceAtLeast(1)
        val rh = rect.height().coerceAtLeast(1)

        val regPixels = IntArray(rw * rh)
        fullBmp.getPixels(regPixels, 0, rw, rect.left, rect.top, rw, rh)
        var regSum = 0.0
        var regDark = 0
        var regBright = 0
        var regMin = 255.0
        var regMax = 0.0
        for (px in regPixels) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
            regSum += y
            if (y < regMin) regMin = y
            if (y > regMax) regMax = y
            if (y <= 16.0) regDark++
            if (y >= 240.0) regBright++
        }
        val regCount = regPixels.size.coerceAtLeast(1)
        val regMean = regSum / regCount.toDouble()
        val regDarkPct = (regDark * 100.0) / regCount.toDouble()
        val regBrightPct = (regBright * 100.0) / regCount.toDouble()

        val out = JSONObject().apply {
            put("rect", JSONArray(listOf(rect.left, rect.top, rw, rh)))
            put("nativeWidth", w)
            put("nativeHeight", h)
            put("regionLuma", (regMean * 10.0).roundToInt() / 10.0)
            put("regionMin", regMin.roundToInt())
            put("regionMax", regMax.roundToInt())
            put("regionDarkPct", (regDarkPct * 100.0).roundToInt() / 100.0)
            put("regionBrightPct", (regBrightPct * 100.0).roundToInt() / 100.0)
        }

        val wantSurround = compareMode.isNullOrBlank() || compareMode.equals("surround", ignoreCase = true)
        if (wantSurround) {
            val padX = rw.coerceIn(16, (w / 4).coerceAtLeast(16))
            val padY = rh.coerceIn(16, (h / 4).coerceAtLeast(16))
            val oLeft = (rect.left - padX).coerceAtLeast(0)
            val oTop = (rect.top - padY).coerceAtLeast(0)
            val oRight = (rect.right + padX).coerceAtMost(w)
            val oBottom = (rect.bottom + padY).coerceAtMost(h)
            val ow = (oRight - oLeft).coerceAtLeast(1)
            val oh = (oBottom - oTop).coerceAtLeast(1)
            val outerPixels = IntArray(ow * oh)
            fullBmp.getPixels(outerPixels, 0, ow, oLeft, oTop, ow, oh)
            var surSum = 0.0
            var surCount = 0
            val step = if (ow * oh <= 262_144) 1 else 2
            var py = 0
            while (py < oh) {
                val absY = oTop + py
                val inY = absY in rect.top until rect.bottom
                var pxIdx = 0
                while (pxIdx < ow) {
                    val absX = oLeft + pxIdx
                    if (!(inY && absX in rect.left until rect.right)) {
                        val px = outerPixels[py * ow + pxIdx]
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        surSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
                        surCount++
                    }
                    pxIdx += step
                }
                py += step
            }
            if (surCount > 0) {
                val surMean = surSum / surCount.toDouble()
                val delta = regMean - surMean
                val flag = when {
                    delta <= -35.0 && regMean < 55.0 -> "local_dark_blob"
                    delta >= 45.0 && regMean > 205.0 -> "local_bright_blob"
                    else -> "normal"
                }
                out.put("surroundLuma", (surMean * 10.0).roundToInt() / 10.0)
                out.put("delta", (delta * 10.0).roundToInt() / 10.0)
                out.put("flag", flag)
            } else {
                out.put("flag", "normal")
            }
        } else {
            out.put("flag", "normal")
        }
        return out
    }

    private fun analyzeBitmapLuma(bmp: Bitmap): FrameLumaMetrics {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        return analyzeFramePixels(pixels, w, h)
    }

    /**
     * Post-render built-in frame sampler & verifier (`sampleFrames` / `verifyFrames`) running on the
     * finished output video using official Media3 `FrameExtractor` (EXACT seek) with optional region
     * crop (`center` / `bottom` / `top` / `{x,y,w,h}`), Rec.709 exposure/luma metrics, and stitched strip.
     */
    fun extractSampleAndVerifyFrames(
        context: Context,
        videoFile: File,
        timestampsMs: List<Long>,
        cropSpec: Any? = null,
        buildStrip: Boolean = false,
        measureLuma: Boolean = false,
        maxWidth: Int = 720,
        outputDirRaw: String? = null,
        regionSpec: Any? = null,
        compareMode: String? = null,
        nativeRes: Boolean = false,
    ): JSONObject {
        val outDir = MediaPathResolver.resolveOutputDir(context, outputDirRaw, "verify-frames")
        val uri = Uri.fromFile(videoFile)
        val token = UUID.randomUUID().toString().replace("-", "").take(6)
        val clampedMaxW = maxWidth.coerceIn(160, 2160)
        val sortedTimes = timestampsMs.filter { it >= 0L }.distinct().take(32)
        if (sortedTimes.isEmpty()) {
            return JSONObject().put("count", 0).put("frames", JSONArray())
        }

        val framesJson = JSONArray()
        val stripTiles = ArrayList<Pair<Long, Bitmap>>()
        var nearBlackCount = 0
        var nearWhiteCount = 0

        FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
            .setSeekParameters(SeekParameters.EXACT)
            .build().use { extractor ->
                for ((idx, ms) in sortedTimes.withIndex()) {
                    val frame = extractor.getFrame(ms).get(FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
                    val fullBmp = frame.bitmap
                    try {
                        val metrics = if (measureLuma) analyzeBitmapLuma(fullBmp) else null
                        if (metrics?.isNearBlack == true) nearBlackCount++
                        if (metrics?.isNearWhite == true) nearWhiteCount++

                        val scaled = if (nativeRes) fullBmp else scaleBitmapToMaxWidth(fullBmp, clampedMaxW)
                        val frameFile = File(outDir, "sample_${token}_${idx}_${ms}ms.png")
                        frameFile.outputStream().buffered().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }

                        val entry = JSONObject().apply {
                            put("requestedMs", ms)
                            put("actualMs", frame.presentationTimeMs)
                            put("width", scaled.width)
                            put("height", scaled.height)
                            put("path", MediaPathResolver.toGuestPath(context, frameFile))
                            put("hostPath", frameFile.absolutePath)
                            put("bytes", frameFile.length())
                            if (metrics != null) put("luma", metrics.toJson())
                            if (regionSpec != null && regionSpec !== JSONObject.NULL && regionSpec != false) {
                                measureNativeRegionVsSurround(fullBmp, regionSpec, compareMode)?.let { reg ->
                                    put("regionMetrics", reg)
                                    put("regionLuma", reg.optDouble("regionLuma"))
                                    if (reg.has("surroundLuma")) {
                                        put("surroundLuma", reg.optDouble("surroundLuma"))
                                        put("delta", reg.optDouble("delta"))
                                    }
                                    put("flag", reg.optString("flag", "normal"))
                                }
                            }
                        }

                        if (cropSpec != null && cropSpec !== JSONObject.NULL && cropSpec != false) {
                            val cropRect = resolveCropRect(cropSpec, fullBmp.width, fullBmp.height)
                            if (cropRect != null) {
                                val cropped = Bitmap.createBitmap(fullBmp, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
                                try {
                                    val cropFile = File(outDir, "sample_${token}_${idx}_${ms}ms_crop.png")
                                    cropFile.outputStream().buffered().use { cropped.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                    entry.put("cropPath", MediaPathResolver.toGuestPath(context, cropFile))
                                    entry.put("cropRect", JSONArray(listOf(cropRect.left, cropRect.top, cropRect.width(), cropRect.height())))
                                } finally {
                                    if (!cropped.isRecycled) cropped.recycle()
                                }
                            }
                        }

                        if (buildStrip) {
                            stripTiles.add(frame.presentationTimeMs to scaleBitmapToMaxWidth(fullBmp, 280))
                        }
                        if (scaled !== fullBmp && !scaled.isRecycled) scaled.recycle()
                        framesJson.put(entry)
                    } finally {
                        // Do NOT recycle fullBmp: Media3 FrameExtractorInternal may cache & reuse frame.bitmap
                        // across consecutive seeks landing on the same decoded frame (lastSeekDedupeFrame).
                    }
                }
            }

        var stripPath: String? = null
        if (buildStrip && stripTiles.isNotEmpty()) {
            try {
                val stripFile = File(outDir, "verify_strip_$token.jpg")
                renderLabeledStrip(stripTiles, stripFile, columns = min(stripTiles.size, 6))
                stripPath = MediaPathResolver.toGuestPath(context, stripFile)
            } finally {
                for ((_, bmp) in stripTiles) runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }

        return JSONObject().apply {
            put("count", framesJson.length())
            put("frames", framesJson)
            if (stripPath != null) put("stripPath", stripPath)
            if (measureLuma) {
                put("nearBlackCount", nearBlackCount)
                if (nearWhiteCount > 0) put("nearWhiteCount", nearWhiteCount)
            }
        }
    }

    /**
     * Generates a single-call horizontal or compact verification timeline strip for `media_library(action="strip")`.
     * Supports uniform `buckets`, explicit `timestampsMs`, or automatic `beatAligned: true` (using `MediaAnalyzerEngine`!).
     */
    fun generateTimelineStrip(
        context: Context,
        source: String,
        buckets: Int = 12,
        timestampsMs: List<Long> = emptyList(),
        beatAligned: Boolean = false,
        tileWidth: Int = 240,
        columns: Int = 0,
        showTimestamps: Boolean = true,
        measureLuma: Boolean = false,
        exact: Boolean = true,
        format: String = "jpg",
        quality: Int = 88,
        outputPath: String? = null,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val mmr = MediaMetadataRetriever()
        val durationMs = try {
            mmr.setDataSource(context, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { mmr.release() }
        }

        val targetTimes: List<Long> = when {
            timestampsMs.isNotEmpty() -> timestampsMs.filter { it >= 0L }.distinct().take(48)
            beatAligned -> {
                val report = MediaAnalyzerEngine.analyzeAudio(context, source, computeBeats = true)
                val beats = report.beatsMs
                val count = buckets.coerceIn(2, 48)
                if (beats.size <= count) {
                    beats.ifEmpty { uniformTimestamps(durationMs, count) }
                } else {
                    val step = beats.size.toDouble() / count.toDouble()
                    (0 until count).map { idx -> beats[(idx * step).toInt().coerceIn(0, beats.lastIndex)] }.distinct()
                }
            }
            else -> uniformTimestamps(durationMs, buckets.coerceIn(2, 48))
        }

        val tiles = ArrayList<Pair<Long, Bitmap>>(targetTimes.size)
        val tileMeta = JSONArray()
        val safeTileW = tileWidth.coerceIn(96, 640)

        try {
            FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                .setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
                .build().use { extractor ->
                    for (ms in targetTimes) {
                        val frame = extractor.getFrame(ms).get(FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
                        val bmp = frame.bitmap
                        try {
                            val luma = if (measureLuma) analyzeBitmapLuma(bmp) else null
                            val scaled = scaleBitmapToMaxWidth(bmp, safeTileW)
                            tiles.add(frame.presentationTimeMs to scaled)
                            tileMeta.put(
                                JSONObject().apply {
                                    put("requestedMs", ms)
                                    put("actualMs", frame.presentationTimeMs)
                                    if (luma != null) put("luma", luma.toJson())
                                },
                            )
                        } finally {
                            // Do NOT recycle bmp: Media3 FrameExtractorInternal may reuse frame.bitmap on deduped seeks.
                        }
                    }
                }

            val cols = if (columns > 0) columns.coerceIn(1, 12) else min(tiles.size, 6).coerceAtLeast(1)
            val safeExt = when (format.trim().lowercase(Locale.US)) {
                "png" -> "png"
                "webp" -> "webp"
                else -> "jpg"
            }
            val outFile = MediaPathResolver.resolveOutputFile(
                context,
                outputPath,
                "strip_${System.currentTimeMillis()}.$safeExt",
            )
            val (outW, outH) = renderLabeledStrip(
                tiles = tiles,
                outFile = outFile,
                columns = cols,
                showLabels = showTimestamps,
                quality = quality.coerceIn(1, 100),
            )
            val rows = ceil(tiles.size.toDouble() / cols.toDouble()).toInt()
            return JSONObject().apply {
                put("source", source)
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                put("bytes", outFile.length())
                put("width", outW)
                put("height", outH)
                put("columns", cols)
                put("rows", rows)
                put("count", tiles.size)
                put("beatAligned", beatAligned)
                put("tiles", tileMeta)
            }
        } finally {
            for ((_, b) in tiles) runCatching { if (!b.isRecycled) b.recycle() }
        }
    }

    internal fun uniformTimestamps(durationMs: Long, count: Int): List<Long> {
        val n = count.coerceIn(1, 64)
        if (durationMs <= 0L || n == 1) return listOf(0L)
        return (0 until n).map { i ->
            ((durationMs * (i + 0.5)) / n.toDouble()).toLong().coerceIn(0L, (durationMs - 1L).coerceAtLeast(0L))
        }.distinct()
    }

    private fun resolveCropRect(cropSpec: Any, width: Int, height: Int): Rect? {
        if (width < 4 || height < 4) return null
        if (cropSpec == true) {
            val side = min(256, min(width, height))
            val l = ((width - side) / 2).coerceIn(0, width - side)
            val t = ((height - side) / 2).coerceIn(0, height - side)
            return Rect(l, t, l + side, t + side)
        }
        if (cropSpec is String) {
            when (cropSpec.trim().lowercase(Locale.US)) {
                "center" -> {
                    val side = min(256, min(width, height))
                    val l = ((width - side) / 2).coerceIn(0, width - side)
                    val t = ((height - side) / 2).coerceIn(0, height - side)
                    return Rect(l, t, l + side, t + side)
                }
                "bottom", "subtitles", "lower_third" -> {
                    val h = (height * 0.28).roundToInt().coerceIn(8, height)
                    return Rect(0, height - h, width, height)
                }
                "top", "title" -> {
                    val h = (height * 0.28).roundToInt().coerceIn(8, height)
                    return Rect(0, 0, width, h)
                }
                else -> return null
            }
        }
        if (cropSpec is JSONObject) {
            val w = cropSpec.optInt("w", cropSpec.optInt("width", 256)).coerceIn(8, width)
            val h = cropSpec.optInt("h", cropSpec.optInt("height", 256)).coerceIn(8, height)
            val x = cropSpec.optInt("x", (width - w) / 2).coerceIn(0, width - w)
            val y = cropSpec.optInt("y", (height - h) / 2).coerceIn(0, height - h)
            return Rect(x, y, x + w, y + h)
        }
        return null
    }

    private fun scaleBitmapToMaxWidth(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW) return src.copy(Bitmap.Config.ARGB_8888, false)
        val scale = maxW.toDouble() / src.width.toDouble()
        val dstH = (src.height * scale).roundToInt().coerceAtLeast(2)
        return Bitmap.createScaledBitmap(src, maxW, dstH, true)
    }

    private fun renderLabeledStrip(
        tiles: List<Pair<Long, Bitmap>>,
        outFile: File,
        columns: Int,
        showLabels: Boolean = true,
        quality: Int = 88,
    ): Pair<Int, Int> {
        val tileW = tiles.maxOf { it.second.width }.coerceAtLeast(32)
        val tileH = tiles.maxOf { it.second.height }.coerceAtLeast(32)
        val cols = columns.coerceIn(1, tiles.size.coerceAtLeast(1))
        val rows = ceil(tiles.size.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
        val pad = 4
        val totalW = cols * tileW + (cols + 1) * pad
        val totalH = rows * tileH + (rows + 1) * pad
        val sheet = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 16, 18))

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 0, 0, 0) }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (tileW * 0.085f).coerceIn(13f, 22f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val fm = textPaint.fontMetrics

        try {
            for ((idx, pair) in tiles.withIndex()) {
                val (ms, bmp) = pair
                val col = idx % cols
                val row = idx / cols
                val left = pad + col * (tileW + pad)
                val top = pad + row * (tileH + pad)
                canvas.drawBitmap(bmp, null, Rect(left, top, left + tileW, top + tileH), null)
                if (showLabels) {
                    val sec = ms / 1000.0
                    val label = String.format(Locale.US, "#%d %.2fs", idx + 1, sec)
                    val tw = textPaint.measureText(label)
                    val ph = (fm.descent - fm.ascent) + 8f
                    val rect = RectF(left + 6f, top + 6f, left + 6f + tw + 12f, top + 6f + ph)
                    canvas.drawRoundRect(rect, 5f, 5f, pillPaint)
                    canvas.drawText(label, rect.left + 6f, rect.top + 4f - fm.ascent, textPaint)
                }
            }
            outFile.parentFile?.mkdirs()
            val ext = outFile.extension.lowercase(Locale.US)
            val fmt = when (ext) {
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                else -> Bitmap.CompressFormat.JPEG
            }
            val q = if (fmt == Bitmap.CompressFormat.PNG) 100 else quality.coerceIn(1, 100)
            outFile.outputStream().buffered().use { sheet.compress(fmt, q, it) }
            return totalW to totalH
        } finally {
            if (!sheet.isRecycled) sheet.recycle()
        }
    }

    // ----------------------------------------- Offline WebRender Templates ----

    /**
     * Pure-JVM-testable offline cinema HTML template generator for `web_render`:
     * supports `title`, `chapter`, `lower_third`, `quote`, `credit` with curated themes
     * (`dark`, `light`, `warm_film`, `editorial`, `transparent`) and zero external CDN fetches.
     */
    fun buildTemplateHtml(
        templateName: String,
        params: JSONObject,
        width: Int,
        height: Int,
    ): String {
        val name = templateName.trim().lowercase(Locale.US)
        val theme = params.optString("theme", "dark").trim().lowercase(Locale.US)
        val (defBg, defFg, defMuted, defAccent) = when (theme) {
            "light" -> arrayOf("#F7F5F0", "#161618", "#5A5854", "#C84B31")
            "warm_film" -> arrayOf("#0E0B09", "#F5ECE0", "#BFA992", "#E2A15A")
            "editorial" -> arrayOf("#121417", "#F2F4F7", "#9AA4B2", "#D4AF37")
            "transparent" -> arrayOf("transparent", "#FFFFFF", "rgba(255,255,255,0.78)", "#F5C451")
            else -> arrayOf("#0B0B0D", "#F7F7F8", "#A0A3AD", "#E5B567")
        }
        val bg = params.optString("backgroundColor").trim().ifEmpty { defBg }
        val fg = params.optString("textColor").trim().ifEmpty { defFg }
        val accent = params.optString("accentColor").trim().ifEmpty { defAccent }
        val font = params.optString("fontFamily").trim().ifEmpty {
            "'Noto Serif CJK SC','Source Han Serif SC','Songti SC',Georgia,'Noto Sans CJK SC',sans-serif"
        }
        val align = when (params.optString("align", "center").trim().lowercase(Locale.US)) {
            "left" -> "left"
            "right" -> "right"
            else -> "center"
        }
        val scaleBase = min(width, height).coerceAtLeast(360)
        val title = escapeHtml(params.optString("title", ""))
        val subtitle = escapeHtml(params.optString("subtitle", ""))
        val eyebrow = escapeHtml(params.optString("eyebrow", params.optString("date", "")))
        val number = escapeHtml(params.optString("number", ""))
        val author = escapeHtml(params.optString("author", params.optString("role", "")))

        val bodyHtml = when (name) {
            "title" -> """
                <div class="card align-$align">
                    ${if (eyebrow.isNotEmpty()) "<div class=\"eyebrow\">$eyebrow</div>" else ""}
                    <h1 class="hero-title">$title</h1>
                    <div class="rule"></div>
                    ${if (subtitle.isNotEmpty()) "<p class=\"subtitle\">$subtitle</p>" else ""}
                </div>
            """.trimIndent()
            "chapter" -> """
                <div class="card align-$align">
                    ${if (number.isNotEmpty()) "<div class=\"chapter-num\">$number</div>" else ""}
                    ${if (eyebrow.isNotEmpty()) "<div class=\"eyebrow\">$eyebrow</div>" else ""}
                    <h1 class="chapter-title">$title</h1>
                    ${if (subtitle.isNotEmpty()) "<p class=\"subtitle\">$subtitle</p>" else ""}
                </div>
            """.trimIndent()
            "lower_third" -> """
                <div class="lower-third">
                    <div class="lt-bar"></div>
                    <div class="lt-text">
                        <div class="lt-title">$title</div>
                        ${if (subtitle.isNotEmpty() || author.isNotEmpty()) "<div class=\"lt-sub\">${subtitle.ifEmpty { author }}</div>" else ""}
                    </div>
                </div>
            """.trimIndent()
            "quote" -> """
                <div class="card align-$align">
                    <div class="quote-mark">“</div>
                    <blockquote class="quote-text">$title</blockquote>
                    ${if (author.isNotEmpty() || subtitle.isNotEmpty()) "<div class=\"quote-author\">— ${author.ifEmpty { subtitle }}</div>" else ""}
                </div>
            """.trimIndent()
            "credit" -> {
                val itemsArr = params.optJSONArray("items")
                val rowsHtml = buildString {
                    if (itemsArr != null) {
                        for (i in 0 until itemsArr.length()) {
                            val it = itemsArr.optJSONObject(i)
                            if (it != null) {
                                val r = escapeHtml(it.optString("role", ""))
                                val n = escapeHtml(it.optString("name", ""))
                                append("<div class=\"credit-row\"><span class=\"credit-role\">$r</span><span class=\"credit-name\">$n</span></div>")
                            } else {
                                val line = escapeHtml(itemsArr.optString(i, ""))
                                if (line.isNotEmpty()) append("<div class=\"credit-line\">$line</div>")
                            }
                        }
                    }
                }
                """
                <div class="card align-$align">
                    ${if (eyebrow.isNotEmpty()) "<div class=\"eyebrow\">$eyebrow</div>" else ""}
                    ${if (title.isNotEmpty()) "<h2 class=\"credit-heading\">$title</h2>" else ""}
                    <div class="credit-list">$rowsHtml</div>
                    ${if (subtitle.isNotEmpty()) "<div class=\"credit-foot\">$subtitle</div>" else ""}
                </div>
                """.trimIndent()
            }
            else -> throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "web_render 不支持的 template：'$templateName'（支持 title / chapter / lower_third / quote / credit）。",
                    stage = "validation",
                ),
            )
        }

        val h1Px = (scaleBase * 0.088f).roundToInt()
        val subPx = (scaleBase * 0.036f).roundToInt()
        val eyePx = (scaleBase * 0.026f).roundToInt()
        val padPx = (scaleBase * 0.09f).roundToInt()

        return """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<style>
* { box-sizing: border-box; margin: 0; padding: 0; }
html, body {
  width: ${width}px; height: ${height}px; overflow: hidden;
  background: $bg; color: $fg; font-family: $font;
  display: flex; align-items: center; justify-content: center;
  -webkit-font-smoothing: antialiased;
}
.card { width: 100%; padding: ${padPx}px; display: flex; flex-direction: column; gap: ${(scaleBase * 0.026f).roundToInt()}px; }
.align-center { align-items: center; text-align: center; }
.align-left { align-items: flex-start; text-align: left; }
.align-right { align-items: flex-end; text-align: right; }
.eyebrow { font-size: ${eyePx}px; letter-spacing: 0.24em; text-transform: uppercase; color: $accent; font-weight: 600; }
.hero-title { font-size: ${h1Px}px; line-height: 1.24; font-weight: 700; letter-spacing: 0.06em; }
.chapter-num { font-size: ${(scaleBase * 0.12f).roundToInt()}px; font-weight: 300; color: $accent; opacity: 0.85; line-height: 1.0; letter-spacing: 0.12em; }
.chapter-title { font-size: ${(scaleBase * 0.072f).roundToInt()}px; line-height: 1.3; font-weight: 600; letter-spacing: 0.06em; }
.rule { width: ${(scaleBase * 0.14f).roundToInt()}px; height: 2px; background: $accent; opacity: 0.85; }
.subtitle { font-size: ${subPx}px; line-height: 1.55; color: $defMuted; max-width: 86%; }
.quote-mark { font-size: ${(scaleBase * 0.16f).roundToInt()}px; color: $accent; line-height: 0.6; opacity: 0.7; }
.quote-text { font-size: ${(scaleBase * 0.056f).roundToInt()}px; line-height: 1.55; font-weight: 500; max-width: 88%; }
.quote-author { font-size: ${eyePx}px; color: $defMuted; letter-spacing: 0.12em; margin-top: 8px; }
.lower-third { position: fixed; left: ${(width * 0.07f).roundToInt()}px; bottom: ${(height * 0.11f).roundToInt()}px; display: flex; align-items: stretch; gap: 18px; background: rgba(12,12,16,0.78); padding: 20px 30px; border-radius: 12px; backdrop-filter: blur(8px); }
.lt-bar { width: 6px; border-radius: 3px; background: $accent; }
.lt-title { font-size: ${(scaleBase * 0.048f).roundToInt()}px; font-weight: 700; line-height: 1.2; }
.lt-sub { font-size: ${(scaleBase * 0.028f).roundToInt()}px; color: $defMuted; margin-top: 6px; letter-spacing: 0.06em; }
.credit-heading { font-size: ${(scaleBase * 0.058f).roundToInt()}px; letter-spacing: 0.14em; margin-bottom: 12px; }
.credit-list { width: 100%; max-width: 78%; display: flex; flex-direction: column; gap: 16px; }
.credit-row { display: flex; justify-content: space-between; align-items: baseline; gap: 24px; font-size: ${subPx}px; border-bottom: 1px solid rgba(255,255,255,0.08); padding-bottom: 10px; }
.credit-role { color: $defMuted; font-size: ${eyePx}px; letter-spacing: 0.12em; }
.credit-name { font-weight: 600; }
.credit-line { font-size: ${subPx}px; text-align: center; }
.credit-foot { font-size: ${eyePx}px; color: $defMuted; margin-top: 20px; letter-spacing: 0.12em; }
</style></head><body>$bodyHtml</body></html>"""
    }

    internal fun escapeHtml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                '\n' -> append("<br/>")
                else -> append(ch)
            }
        }
    }
}
