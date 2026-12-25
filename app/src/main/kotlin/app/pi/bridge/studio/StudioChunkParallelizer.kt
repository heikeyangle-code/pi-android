package app.pi.bridge.studio

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Frame-exact multi-process parallel chunk orchestrator for Tier-2 pure-HTML renders.
 *
 * Key invariants vs naive chunk splitting:
 * - Chunk 0 runs IN-PROCESS using the foreground Activity Presentation (zero extra Chromium RAM).
 * - Remote chunks `1..W-1` run in stripped `:studio_chunk_1..3` processes and unbind IMMEDIATELY
 *   in `finally` so no background Chromium processes linger or bloat memory.
 * - Every chunk has exact integer frame ownership (`startFrame`, `frameCount`) and disables
 *   B-frames (`maxBFrames = 0`) so PTS values are strictly monotonic across chunk boundaries.
 * - Per-chunk recovery preserves completed chunk MP4 files and reruns ONLY failed chunk(s)
 *   in-process without discarding completed work.
 * - CSD (`csd-0`, `csd-1`) equality is strictly checked during lossless MP4 splicing; any mismatch
 *   automatically falls back to Media3 `Transformer` concatenation.
 */
@OptIn(UnstableApi::class)
internal object StudioChunkParallelizer {

    const val MAX_WORKERS = 4
    const val MIN_FRAMES_FOR_PARALLEL = 120

    private const val BASE_RAM_RESERVE_BYTES = 750L * 1024L * 1024L
    private const val REMOTE_WORKER_RAM_BYTES = 500L * 1024L * 1024L

    internal const val MSG_RUN_CHUNK = 1
    internal const val MSG_CANCEL = 2
    internal const val MSG_PROGRESS = 3
    internal const val MSG_DONE = 4
    internal const val MSG_ERROR = 5

    internal const val KEY_SPEC_PATH = "specPath"
    internal const val KEY_BASE_DIR_PATH = "baseDirPath"
    internal const val KEY_CAPTURED_CWD = "capturedCwd"
    internal const val KEY_OUTPUT_PATH = "outputPath"
    internal const val KEY_CHUNK_INDEX = "chunkIndex"
    internal const val KEY_START_FRAME = "startFrame"
    internal const val KEY_FRAME_COUNT = "frameCount"
    internal const val KEY_OFFSET_MS = "offsetMs"
    internal const val KEY_DURATION_MS = "durationMs"
    internal const val KEY_PREVIEW_MODE = "previewMode"
    internal const val KEY_ERROR_MESSAGE = "errorMessage"
    internal const val KEY_HW_UNAVAILABLE = "hwUnavailable"

    @Volatile
    internal var remoteHardwarePresentationSupported: Boolean = true

    private val NON_DETERMINISTIC_REGEX = Regex(
        """data-non-deterministic\s*=\s*(?:"true"|'true'|true\b)""",
        RegexOption.IGNORE_CASE,
    )

    internal data class FrameChunk(
        val index: Int,
        val startFrame: Int,
        val frameCount: Int,
        val offsetMs: Long,
        val durationMs: Long,
    )

    private val remoteServiceClasses: List<Class<out StudioChunkWorkerService>> = listOf(
        StudioChunkWorkerService1::class.java,
        StudioChunkWorkerService2::class.java,
        StudioChunkWorkerService3::class.java,
    )

    internal fun htmlHasNonDeterministicHint(html: String?): Boolean =
        !html.isNullOrBlank() && NON_DETERMINISTIC_REGEX.containsMatchIn(html)

    internal fun exactPtsUs(globalFrame: Long, fps: Int): Long {
        val safeFps = fps.coerceIn(1, 120).toLong()
        return (globalFrame * 1_000_000L + safeFps / 2L) / safeFps
    }

    internal fun partitionFrames(durationMs: Long, fps: Int, workerCount: Int): List<FrameChunk> {
        val safeFps = fps.coerceIn(1, 120)
        val totalFrames = max(1, ((durationMs.coerceAtLeast(1L) * safeFps + 500L) / 1000L).toInt())
        val count = workerCount.coerceIn(1, min(MAX_WORKERS, totalFrames))
        val base = totalFrames / count
        val rem = totalFrames % count
        val out = ArrayList<FrameChunk>(count)
        var cursor = 0
        for (i in 0 until count) {
            val frames = base + if (i < rem) 1 else 0
            val offsetMs = (cursor.toLong() * 1000L + safeFps / 2L) / safeFps
            // Ceiling duration ensures Media3 ImageAssetLoader always emits at least `frames` frames.
            val chunkDurMs = ((frames.toLong() * 1000L) + safeFps - 1L) / safeFps
            out.add(
                FrameChunk(
                    index = i,
                    startFrame = cursor,
                    frameCount = frames,
                    offsetMs = offsetMs,
                    durationMs = chunkDurMs.coerceAtLeast(100L),
                ),
            )
            cursor += frames
        }
        return out
    }

    internal fun selectWorkerCount(
        tier: StudioTimelineIr.RenderTier,
        width: Int,
        height: Int,
        fps: Int,
        durationMs: Long,
        hasVideoClips: Boolean,
        container: PiMuxerFactory.OutputContainer,
        hasTargetSizeBudget: Boolean,
        hasResumeSource: Boolean,
        deterministic: Boolean = true,
        htmlHasNonDeterministicHint: Boolean = false,
        requestedWorkers: Int = 0,
        availableRamBytes: Long = -1L,
        isLowMemory: Boolean = false,
        cpuCores: Int = Runtime.getRuntime().availableProcessors(),
        apiLevel: Int = Build.VERSION.SDK_INT,
        remoteHwSupported: Boolean = remoteHardwarePresentationSupported,
    ): Int {
        if (tier != StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES) return 1
        if (hasVideoClips) return 1
        if (container != PiMuxerFactory.OutputContainer.MP4) return 1
        if (hasTargetSizeBudget || hasResumeSource) return 1
        if (!deterministic || htmlHasNonDeterministicHint) return 1
        if (apiLevel < Build.VERSION_CODES.P) return 1
        if (!remoteHwSupported || isLowMemory) return 1
        // 4K is memory-bandwidth / encoder bound; single-worker with Ultra Pipeline beats multi-process.
        if (width.toLong() * height.toLong() >= 3840L * 2160L || max(width, height) >= 3840) return 1

        val safeFps = fps.coerceIn(1, 120)
        val totalFrames = max(1, ((durationMs.coerceAtLeast(1L) * safeFps + 500L) / 1000L).toInt())
        if (totalFrames < MIN_FRAMES_FOR_PARALLEL) return 1

        val desired = if (requestedWorkers > 0) {
            requestedWorkers.coerceIn(1, MAX_WORKERS)
        } else {
            when {
                totalFrames >= 800 -> 4
                totalFrames >= 270 -> 3
                else -> 2
            }
        }
        val coreCap = (cpuCores / 2).coerceIn(1, MAX_WORKERS)
        val ramCap = if (availableRamBytes >= 0L) {
            // Worker 0 runs in-process; only remote workers 1..3 require extra Chromium RAM.
            val extra = ((availableRamBytes - BASE_RAM_RESERVE_BYTES) / REMOTE_WORKER_RAM_BYTES).toInt()
            1 + extra.coerceIn(0, MAX_WORKERS - 1)
        } else {
            MAX_WORKERS
        }
        return min(desired, min(coreCap, min(ramCap, totalFrames))).coerceIn(1, MAX_WORKERS)
    }

    internal fun queryMemorySnapshot(context: Context): Pair<Long, Boolean> = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return -1L to false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.availMem to info.lowMemory
    }.getOrElse { -1L to false }

    internal fun areCodecConfigsCompatible(ref: MediaFormat, other: MediaFormat): Boolean {
        if (ref.getString(MediaFormat.KEY_MIME) != other.getString(MediaFormat.KEY_MIME)) return false
        if (ref.containsKey(MediaFormat.KEY_WIDTH) && other.containsKey(MediaFormat.KEY_WIDTH) &&
            ref.getInteger(MediaFormat.KEY_WIDTH) != other.getInteger(MediaFormat.KEY_WIDTH)
        ) {
            return false
        }
        if (ref.containsKey(MediaFormat.KEY_HEIGHT) && other.containsKey(MediaFormat.KEY_HEIGHT) &&
            ref.getInteger(MediaFormat.KEY_HEIGHT) != other.getInteger(MediaFormat.KEY_HEIGHT)
        ) {
            return false
        }
        return csdEqual(ref, other, "csd-0") && csdEqual(ref, other, "csd-1")
    }

    private fun csdEqual(a: MediaFormat, b: MediaFormat, key: String): Boolean {
        val hasA = a.containsKey(key)
        val hasB = b.containsKey(key)
        if (hasA != hasB) return false
        if (!hasA) return true
        val bufA = a.getByteBuffer(key)?.duplicate() ?: return false
        val bufB = b.getByteBuffer(key)?.duplicate() ?: return false
        if (bufA.remaining() != bufB.remaining()) return false
        while (bufA.hasRemaining()) {
            if (bufA.get() != bufB.get()) return false
        }
        return true
    }

    internal fun renderParallel(
        context: Context,
        spec: JSONObject,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        capturedCwd: String?,
        previewMode: Boolean,
        workerCount: Int,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
        runtimeWarnings: MutableList<String>,
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        val appCtx = context.applicationContext
        val chunks = partitionFrames(ir.durationMs, ir.fps, workerCount)
        if (chunks.size <= 1) {
            PiStudioEngine.executeChunkRender(
                context = appCtx,
                ir = ir,
                plan = plan,
                baseDir = baseDir,
                outFile = outFile,
                startFrame = 0,
                frameCount = chunks.firstOrNull()?.frameCount ?: 1,
                offsetMs = 0L,
                durationMs = ir.durationMs,
                requireHardwarePresentation = false,
                job = job,
            )
            return emptyList()
        }

        val workDir = File(appCtx.cacheDir, "studio_chunks/${job.id}_${System.nanoTime()}").apply { mkdirs() }
        val specFile = File(workDir, "spec.json")
        specFile.writeText(spec.toString(), Charsets.UTF_8)
        val chunkFiles = chunks.map { c -> File(workDir, "chunk_${c.index}.mp4") }
        val chunkDone = BooleanArray(chunks.size)
        val chunkErrors = Collections.synchronizedMap(HashMap<Int, Pair<String, Boolean>>())
        val progressPerChunk = AtomicIntegerArray(chunks.size)
        val latch = CountDownLatch(chunks.size)
        val cancelled = AtomicBoolean(job.isCancelled)
        val ipcThread = HandlerThread("PiStudioChunkIpc").apply { start() }
        val activeMessengers = Collections.synchronizedList(ArrayList<Messenger>())
        val activeConnections = Collections.synchronizedList(ArrayList<ServiceConnection>())
        val localJobRef = AtomicReference<MediaJobManager.JobHandle?>(null)
        val localWorkerThreadRef = AtomicReference<Thread?>(null)

        fun updateCombinedProgress() {
            var sum = 0
            for (i in 0 until chunks.size) sum += progressPerChunk.get(i)
            val avg = sum / chunks.size
            job.updateProgress((5 + (avg * 80 / 100)).coerceIn(5, 85), "tier2_parallel_${chunks.size}w")
        }

        val marked = AtomicIntegerArray(chunks.size)
        fun markChunkFinished(idx: Int) {
            if (marked.compareAndSet(idx, 0, 1)) {
                latch.countDown()
            }
        }

        job.addCancelHook {
            cancelled.set(true)
            localJobRef.get()?.cancel()
            localWorkerThreadRef.get()?.interrupt()
            val snapshot = synchronized(activeMessengers) { ArrayList(activeMessengers) }
            snapshot.forEach { remote -> runCatching { remote.send(Message.obtain(null, MSG_CANCEL)) } }
            for (i in 0 until chunks.size) markChunkFinished(i)
        }

        val replyHandler = object : Handler(ipcThread.looper) {
            override fun handleMessage(msg: Message) {
                val idx = msg.arg1
                if (idx !in 0 until chunks.size) return
                when (msg.what) {
                    MSG_PROGRESS -> {
                        progressPerChunk.set(idx, msg.arg2.coerceIn(0, 100))
                        updateCombinedProgress()
                    }
                    MSG_DONE -> {
                        progressPerChunk.set(idx, 100)
                        synchronized(chunkDone) { chunkDone[idx] = true }
                        updateCombinedProgress()
                        markChunkFinished(idx)
                    }
                    MSG_ERROR -> {
                        val errMsg = msg.data?.getString(KEY_ERROR_MESSAGE).orEmpty().ifBlank { "Worker chunk $idx failed" }
                        val hwUnavail = msg.data?.getBoolean(KEY_HW_UNAVAILABLE, false) == true
                        chunkErrors[idx] = errMsg to hwUnavail
                        markChunkFinished(idx)
                    }
                }
            }
        }
        val replyMessenger = Messenger(replyHandler)

        try {
            // Dispatch remote chunks 1..W-1 first so secondary processes start booting immediately.
            for (c in chunks.drop(1)) {
                val svcIdx = c.index - 1
                val svcClass = remoteServiceClasses.getOrNull(svcIdx)
                if (svcClass == null) {
                    chunkErrors[c.index] = "No worker service slot for chunk ${c.index}" to false
                    markChunkFinished(c.index)
                    continue
                }
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (service == null || cancelled.get()) {
                            markChunkFinished(c.index)
                            return
                        }
                        val remote = Messenger(service)
                        activeMessengers.add(remote)
                        val startMsg = Message.obtain(null, MSG_RUN_CHUNK).apply {
                            replyTo = replyMessenger
                            data = Bundle().apply {
                                putString(KEY_SPEC_PATH, specFile.absolutePath)
                                putString(KEY_BASE_DIR_PATH, baseDir?.absolutePath.orEmpty())
                                putString(KEY_CAPTURED_CWD, capturedCwd.orEmpty())
                                putString(KEY_OUTPUT_PATH, chunkFiles[c.index].absolutePath)
                                putInt(KEY_CHUNK_INDEX, c.index)
                                putInt(KEY_START_FRAME, c.startFrame)
                                putInt(KEY_FRAME_COUNT, c.frameCount)
                                putLong(KEY_OFFSET_MS, c.offsetMs)
                                putLong(KEY_DURATION_MS, c.durationMs)
                                putBoolean(KEY_PREVIEW_MODE, previewMode)
                            }
                        }
                        runCatching { remote.send(startMsg) }.onFailure { err ->
                            chunkErrors[c.index] = "IPC send failed for chunk ${c.index}: ${err.message}" to false
                            markChunkFinished(c.index)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        val alreadyDone = synchronized(chunkDone) { chunkDone[c.index] }
                        if (!alreadyDone && !cancelled.get()) {
                            chunkErrors.putIfAbsent(c.index, "Worker ${c.index} disconnected unexpectedly" to false)
                            markChunkFinished(c.index)
                        }
                    }
                }
                activeConnections.add(conn)
                val bound = runCatching {
                    appCtx.bindService(Intent(appCtx, svcClass), conn, Context.BIND_AUTO_CREATE)
                }.getOrDefault(false)
                if (!bound) {
                    chunkErrors[c.index] = "Failed to bind ${svcClass.simpleName}" to false
                    markChunkFinished(c.index)
                }
            }

            // Run Chunk 0 IN-PROCESS concurrently using foreground Activity Presentation.
            val chunk0 = chunks[0]
            val localThread = Thread({
                val localJob = MediaJobManager.create("studio_chunk_0_local")
                localJobRef.set(localJob)
                val progressPoll = Thread({
                    while (!Thread.currentThread().isInterrupted && localJobRef.get() === localJob) {
                        val pct = runCatching { localJob.toJson().optInt("progress", 0) }.getOrDefault(0)
                        progressPerChunk.set(0, pct.coerceIn(0, 100))
                        updateCombinedProgress()
                        try {
                            Thread.sleep(250L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }, "PiChunk0Progress").apply {
                    isDaemon = true
                    start()
                }
                try {
                    PiStudioEngine.executeChunkRender(
                        context = appCtx,
                        ir = ir,
                        plan = plan,
                        baseDir = baseDir,
                        outFile = chunkFiles[0],
                        startFrame = chunk0.startFrame,
                        frameCount = chunk0.frameCount,
                        offsetMs = chunk0.offsetMs,
                        durationMs = chunk0.durationMs,
                        requireHardwarePresentation = false,
                        job = localJob,
                    )
                    progressPerChunk.set(0, 100)
                    synchronized(chunkDone) { chunkDone[0] = true }
                    updateCombinedProgress()
                } catch (t: Throwable) {
                    chunkErrors[0] = (t.message ?: t.javaClass.simpleName) to false
                } finally {
                    localJobRef.set(null)
                    progressPoll.interrupt()
                    markChunkFinished(0)
                }
            }, "PiChunkWorker0Local")
            localWorkerThreadRef.set(localThread)
            localThread.start()

            val allDone = latch.await(15, TimeUnit.MINUTES)
            if (cancelled.get() || job.isCancelled) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
            }
            if (!allDone) {
                throw IllegalStateException("Parallel chunk rendering timed out after 15 minutes")
            }
        } finally {
            // Immediately unbind every remote worker process so zero Chromium RAM lingers.
            val conns = synchronized(activeConnections) { ArrayList(activeConnections) }
            conns.forEach { conn -> runCatching { appCtx.unbindService(conn) } }
            ipcThread.quitSafely()
        }

        // Zero-waste per-chunk recovery: keep every completed chunk MP4 and rerun ONLY failed chunks in-process.
        val failedIndices = (0 until chunks.size).filter { idx ->
            val ok = synchronized(chunkDone) { chunkDone[idx] } && chunkFiles[idx].isFile && chunkFiles[idx].length() > 0L
            !ok
        }
        if (failedIndices.isNotEmpty()) {
            val anyHwUnavailable = failedIndices.any { chunkErrors[it]?.second == true }
            if (anyHwUnavailable) {
                remoteHardwarePresentationSupported = false
            }
            val reasons = failedIndices.joinToString("; ") { idx ->
                "chunk#$idx: ${chunkErrors[idx]?.first ?: "missing output"}"
            }
            runtimeWarnings.add("部分并行分片异常，已保留已完成分片并主进程补渲失败分片（$reasons）。")
            for (idx in failedIndices) {
                if (cancelled.get() || job.isCancelled) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
                }
                val chunk = chunks[idx]
                val retryJob = MediaJobManager.create("studio_chunk_${idx}_retry")
                PiStudioEngine.executeChunkRender(
                    context = appCtx,
                    ir = ir,
                    plan = plan,
                    baseDir = baseDir,
                    outFile = chunkFiles[idx],
                    startFrame = chunk.startFrame,
                    frameCount = chunk.frameCount,
                    offsetMs = chunk.offsetMs,
                    durationMs = chunk.durationMs,
                    requireHardwarePresentation = false,
                    job = retryJob,
                )
            }
        }

        try {
            job.updateProgress(88, "splicing_chunks")
            val splicedFile = File(workDir, "spliced.mp4")
            val splicedLossless = runCatching {
                spliceExactChunks(chunks, chunkFiles, ir.fps, splicedFile)
            }.getOrDefault(false)
            if (!splicedLossless) {
                runtimeWarnings.add("分片编码参数存在差异，已自动使用 Media3 无缝拼接。")
                concatChunksViaMedia3(appCtx, chunkFiles, ir, plan, splicedFile, job)
            }

            if (ir.audioTracks.isEmpty()) {
                if (outFile.exists()) outFile.delete()
                if (!splicedFile.renameTo(outFile)) {
                    splicedFile.copyTo(outFile, overwrite = true)
                }
            } else {
                job.updateProgress(92, "muxing_audio")
                muxVideoWithContinuousAudio(appCtx, splicedFile, ir, plan, baseDir, outFile, job)
            }

            return extractVerifyFrames(appCtx, outFile, verifyTimesMs, job)
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    /**
     * Losslessly splices video-only chunk MP4s writing EXACTLY `chunk.frameCount` samples per chunk
     * with strictly monotonic `exactPtsUs(chunk.startFrame + k, fps)` timestamps.
     * Returns `false` if any chunk's codec config (`csd-0` / `csd-1` / mime / size) differs.
     */
    internal fun spliceExactChunks(
        chunks: List<FrameChunk>,
        chunkFiles: List<File>,
        fps: Int,
        outFile: File,
    ): Boolean {
        if (chunks.size != chunkFiles.size || chunks.isEmpty()) return false
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var outTrack = -1
        var refFormat: MediaFormat? = null
        var buffer = ByteBuffer.allocateDirect(1024 * 1024)
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        try {
            if (outFile.exists()) outFile.delete()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            for (i in chunks.indices) {
                val chunk = chunks[i]
                val file = chunkFiles[i]
                if (!file.isFile || file.length() <= 0L) return false
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    var videoTrackIdx = -1
                    var videoFormat: MediaFormat? = null
                    for (t in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(t)
                        if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                            videoTrackIdx = t
                            videoFormat = fmt
                            break
                        }
                    }
                    if (videoTrackIdx < 0 || videoFormat == null) return false

                    if (refFormat == null) {
                        refFormat = videoFormat
                        if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                            runCatching { muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION)) }
                        }
                        outTrack = muxer.addTrack(videoFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (!areCodecConfigsCompatible(refFormat, videoFormat)) {
                        return false
                    }

                    val maxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                    } else {
                        0
                    }
                    if (maxInput > buffer.capacity()) {
                        buffer = ByteBuffer.allocateDirect(maxInput)
                    }

                    extractor.selectTrack(videoTrackIdx)
                    var written = 0
                    while (written < chunk.frameCount) {
                        buffer.clear()
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val flags = extractor.sampleFlags
                        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            var ptsUs = exactPtsUs(chunk.startFrame.toLong() + written.toLong(), fps)
                            if (ptsUs <= lastPtsUs) {
                                ptsUs = lastPtsUs + 1L
                            }
                            lastPtsUs = ptsUs
                            val muxFlags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else {
                                0
                            }
                            info.set(0, sampleSize, ptsUs, muxFlags)
                            muxer.writeSampleData(outTrack, buffer, info)
                            written++
                        }
                        extractor.advance()
                    }
                    if (written == 0) return false
                } finally {
                    runCatching { extractor.release() }
                }
            }
            return true
        } catch (_: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            return false
        } finally {
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }

    private fun concatChunksViaMedia3(
        context: Context,
        chunkFiles: List<File>,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ) {
        val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        for (file in chunkFiles) {
            seqBuilder.addItem(
                EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(file)))
                    .setRemoveAudio(true)
                    .build(),
            )
        }
        val concatPlan = plan.copy(tier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE)
        StudioMedia3Pipeline.runTransformerSync(
            context = context,
            composition = Composition.Builder(listOf(seqBuilder.build())).build(),
            ir = ir,
            plan = concatPlan,
            container = PiMuxerFactory.OutputContainer.MP4,
            outFile = outFile,
            job = job,
            progressMin = 88,
            progressMax = 92,
        )
    }

    private fun muxVideoWithContinuousAudio(
        context: Context,
        splicedVideoFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        outFile: File,
        job: MediaJobManager.JobHandle,
    ) {
        val sequences = ArrayList<EditedMediaItemSequence>()
        sequences.add(
            EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                .addItem(
                    EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(splicedVideoFile)))
                        .setRemoveAudio(true)
                        .build(),
                )
                .build(),
        )
        StudioMedia3Pipeline.appendAudioTrackSequences(context, ir, baseDir, sequences)

        val compBuilder = Composition.Builder(sequences)
        val audioProcs = if (ir.audioEffects.isNotEmpty()) {
            StudioMedia3Effects.buildAudioProcessors(ir.audioEffects)
        } else {
            emptyList()
        }
        if (audioProcs.isNotEmpty()) {
            compBuilder.setEffects(Effects(audioProcs, emptyList()))
        }

        val passthroughPlan = plan.copy(
            tier = StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH,
            passthrough = StudioSmartPlanner.PassthroughDecision(
                canTransmuxVideo = true,
                canTransmuxAudio = false,
                canSmartTrim = false,
                reason = "parallel_video_transmux_continuous_audio",
            ),
        )
        StudioMedia3Pipeline.runTransformerSync(
            context = context,
            composition = compBuilder.build(),
            ir = ir,
            plan = passthroughPlan,
            container = PiMuxerFactory.OutputContainer.MP4,
            outFile = outFile,
            job = job,
            progressMin = 92,
            progressMax = 96,
        )
    }

    private fun extractVerifyFrames(
        context: Context,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        if (verifyTimesMs.isEmpty() || !outFile.isFile) return emptyList()
        val tapDir = File(context.cacheDir, "studio_verify/${job.id}").apply { mkdirs() }
        val targets = verifyTimesMs.distinct().sorted()
        val extracted = StudioStillAndPdfRenderer.extractVerifyFramesBatch(context, outFile, targets, maxWidth = 480)
        val out = ArrayList<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>(targets.size)
        for ((idx, reqMs) in targets.withIndex()) {
            val bmp = extracted[reqMs] ?: continue
            try {
                val targetW = min(bmp.width, 480).coerceAtLeast(64)
                val targetH = ((bmp.height.toDouble() * targetW) / bmp.width.coerceAtLeast(1).toDouble())
                    .roundToInt().coerceAtLeast(64)
                val scaled = if (bmp.width == targetW && bmp.height == targetH) {
                    bmp
                } else {
                    android.graphics.Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                }
                val f = File(tapDir, "verify_${idx}_${reqMs}ms.jpg")
                java.io.FileOutputStream(f).use { fos ->
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos)
                }
                if (scaled !== bmp) scaled.recycle()
                out.add(
                    StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame(
                        requestedMs = reqMs,
                        actualMs = reqMs,
                        file = f,
                        width = targetW,
                        height = targetH,
                    ),
                )
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }
        return out
    }
}
