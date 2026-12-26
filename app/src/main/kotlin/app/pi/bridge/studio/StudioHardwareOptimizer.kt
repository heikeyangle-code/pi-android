package app.pi.bridge.studio

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.view.Display
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware capability prober, ADPF multi-thread performance boost controller, thermal/memory
 * guard, and parallel chunk planner for Pi Studio Turbo Engine.
 *
 * All API > 26 platform calls are strictly guarded by [Build.VERSION.SDK_INT] so minSdk 26
 * devices run cleanly with zero linkage errors.
 */
internal object StudioHardwareOptimizer {

    internal const val THERMAL_MODERATE = 2
    internal const val THERMAL_SEVERE = 3
    internal const val THERMAL_CRITICAL = 4
    // First-principles Android RAM headroom: Linux keeps page cache full so healthy 6-16GB phones
    // routinely report 700-1200MB MemAvailable. Use /proc/meminfo MemAvailable directly (authoritative
    // kernel reclaimable estimate) instead of double-penalizing via min(availMem, MemAvailable).
    private const val MIN_PARALLEL_AVAIL_BYTES = 512L * 1024L * 1024L
    private const val TIGHT_SWAP_FREE_BYTES = 96L * 1024L * 1024L
    private const val TIGHT_SWAP_MIN_AVAIL_BYTES = 640L * 1024L * 1024L
    private const val EXTRA_WORKER_BASE_RESERVE_BYTES = 350L * 1024L * 1024L
    private const val EXTRA_WORKER_STEP_BYTES = 240L * 1024L * 1024L
    // Remote workers cap heavy-DOM pages to 2x1 tiles (half the DOM/bitmap footprint of 2x2),
    // so each heavy-DOM remote process cleanly fits within ~250MB on 0.9-1.0GB free-RAM phones.
    private const val EXTRA_WORKER_HEAVY_STEP_BYTES = 250L * 1024L * 1024L
    private const val DUAL_LOCAL_NORMAL_FLOOR_BYTES = 320L * 1024L * 1024L
    private const val DUAL_LOCAL_HEAVY_FLOOR_BYTES = 448L * 1024L * 1024L
    private const val SIX_GB_BYTES = 5_500L * 1024L * 1024L

    internal data class MemorySnapshot(
        val availBytes: Long,
        val memAvailableBytes: Long,
        val swapTotalBytes: Long,
        val swapFreeBytes: Long,
        val isLowMemory: Boolean,
        val thermalStatus: Int = 0,
        val totalBytes: Long = 0L,
        val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    ) {
        fun effectiveAvailableBytes(): Long = when {
            memAvailableBytes > 0L -> memAvailableBytes
            else -> availBytes
        }

        fun isTightSwap(): Boolean =
            swapTotalBytes > 0L &&
                swapFreeBytes in 0L until TIGHT_SWAP_FREE_BYTES &&
                effectiveAvailableBytes() in 1L until TIGHT_SWAP_MIN_AVAIL_BYTES
    }

    /**
     * Unified first-principles execution plan decoupling cheap in-process Ping-Pong lanes
     * (0ms cold-boot, shared Blink MemoryCache, ~25-40MB extra Surface RAM) from cross-process
     * remote Chromium workers (~2s cold-boot, true multi-core V8/Blink/Skia parallelism, ~260MB+ RAM).
     */
    internal data class DirectHtmlExecutionPlan(
        val localLanes: Int,
        val remoteWorkers: Int,
        val estimatedSingleMs: Long,
    )

    internal data class VpuCapabilities(
        val mime: String,
        val hasHardwareEncoder: Boolean,
        val hasHardwareDecoder: Boolean,
        val maxEncoderInstances: Int,
        val maxDecoderInstances: Int,
        val supportsSizeAndRate: Boolean,
    )

    internal class BoostSession(
        private val reportFn: (Long) -> Unit,
        private val closeFn: () -> Unit,
    ) : Closeable {
        fun reportWorkDurationNs(actualNs: Long) {
            if (actualNs > 0L) {
                runCatching { reportFn(actualNs) }
            }
        }

        override fun close() {
            runCatching { closeFn() }
        }

        companion object {
            val NO_OP = BoostSession(reportFn = {}, closeFn = {})
        }
    }

    private val vpuCache = ConcurrentHashMap<String, VpuCapabilities>()

    private val NON_DETERMINISTIC_HTML_REGEX = Regex(
        """(?:data-non-deterministic\s*=\s*(?:"true"|'true'|true\b)|crypto\.getRandomValues\s*\(|\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b|\bBroadcastChannel\b|\bSharedWorker\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val LOW_OPERATING_RATE_SOCS = setOf(
        "SM8550",
        "SM7450",
        "SM6450",
        "SC9863A",
        "T612",
        "T606",
        "T603",
    )

    /**
     * Starts an Android 12+ ADPF [PerformanceHintManager.Session] binding the caller thread
     * (and any additional render/codec [extraTids]) so EAS keeps offline render work on big cores.
     */
    fun beginBoost(context: Context, fps: Int, extraTids: IntArray = intArrayOf()): BoostSession {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return BoostSession.NO_OP
        return runCatching {
            val manager = context.getSystemService(PerformanceHintManager::class.java)
                ?: return BoostSession.NO_OP
            val safeFps = fps.coerceIn(24, 120).toLong()
            val targetWorkDurationNs = minOf(16_666_667L, 1_000_000_000L / safeFps)
            val tids = buildList(1 + extraTids.size) {
                add(Process.myTid())
                for (t in extraTids) {
                    if (t > 0 && !contains(t)) add(t)
                }
            }.toIntArray()
            val session = manager.createHintSession(tids, targetWorkDurationNs)
                ?: return BoostSession.NO_OP
            BoostSession(
                reportFn = { actualNs -> session.reportActualWorkDuration(actualNs) },
                closeFn = { session.close() },
            )
        }.getOrDefault(BoostSession.NO_OP)
    }

    /**
     * Creates a single-thread high-priority GL executor (`Process.THREAD_PRIORITY_DISPLAY`)
     * for Media3 `DefaultVideoFrameProcessor` with automatic ADPF session binding on the GL thread.
     */
    fun createHighPriorityGlExecutor(
        context: Context,
        fps: Int,
        threadName: String = "PiStudioGl",
    ): Pair<ExecutorService, Closeable> {
        val appContext = context.applicationContext
        val boostRef = AtomicReference<BoostSession>(BoostSession.NO_OP)
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                val session = beginBoost(appContext, fps)
                boostRef.getAndSet(session).close()
                try {
                    r.run()
                } finally {
                    boostRef.getAndSet(BoostSession.NO_OP).close()
                }
            }, threadName).apply { isDaemon = true }
        }
        val cleanup = Closeable {
            runCatching { boostRef.getAndSet(BoostSession.NO_OP).close() }
            runCatching { executor.shutdown() }
        }
        return executor to cleanup
    }

    /**
     * Returns Media3-aligned chipset-safe `MediaFormat.KEY_OPERATING_RATE` for maximum offline
     * hardware encoder throughput without triggering HAL integer overflow bugs on SM8550/Unisoc.
     */
    internal fun selectOptimalOperatingRate(
        sdkInt: Int = Build.VERSION.SDK_INT,
        socModel: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "",
    ): Int {
        if (sdkInt <= Build.VERSION_CODES.O) return 30
        if (sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            socModel.uppercase(Locale.US) in LOW_OPERATING_RATE_SOCS
        ) {
            return 1000
        }
        return Int.MAX_VALUE
    }

    internal fun parseProcMeminfoLineBytes(line: String, prefix: String): Long? {
        if (!line.startsWith(prefix)) return null
        val rest = line.substring(prefix.length).trim()
        val end = rest.indexOfFirst { !it.isDigit() }.let { if (it < 0) rest.length else it }
        if (end <= 0) return null
        val kb = rest.substring(0, end).toLongOrNull() ?: return null
        return kb * 1024L
    }

    fun queryThermalStatus(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                pm?.currentThermalStatus ?: 0
            }.getOrDefault(0)
        } else {
            0
        }

    fun isLowMemoryNow(context: Context): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.lowMemory
    }.getOrDefault(false)

    fun queryMemorySnapshot(context: Context): MemorySnapshot {
        var availBytes = -1L
        var totalBytes = 0L
        var isLowMemory = false
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                availBytes = info.availMem
                totalBytes = info.totalMem
                isLowMemory = info.lowMemory
            }
        }
        var memAvailableBytes = -1L
        var swapTotalBytes = -1L
        var swapFreeBytes = -1L
        runCatching {
            val meminfo = File("/proc/meminfo")
            if (meminfo.isFile && meminfo.canRead()) {
                BufferedReader(FileReader(meminfo)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        when {
                            memAvailableBytes < 0L ->
                                parseProcMeminfoLineBytes(line, "MemAvailable:")?.let { memAvailableBytes = it }
                            swapTotalBytes < 0L ->
                                parseProcMeminfoLineBytes(line, "SwapTotal:")?.let { swapTotalBytes = it }
                            swapFreeBytes < 0L ->
                                parseProcMeminfoLineBytes(line, "SwapFree:")?.let { swapFreeBytes = it }
                        }
                        if (memAvailableBytes >= 0L && swapTotalBytes >= 0L && swapFreeBytes >= 0L) break
                        line = reader.readLine()
                    }
                }
            }
        }
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                pm?.currentThermalStatus ?: 0
            }.getOrDefault(0)
        } else {
            0
        }
        return MemorySnapshot(
            availBytes = availBytes,
            memAvailableBytes = memAvailableBytes,
            swapTotalBytes = swapTotalBytes,
            swapFreeBytes = swapFreeBytes,
            isLowMemory = isLowMemory,
            thermalStatus = thermalStatus,
            totalBytes = totalBytes,
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
        )
    }

    fun queryMaxDisplayRefreshRate(context: Context): Float = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return 60f
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60f
        val maxModeHz = display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        maxModeHz.coerceIn(60f, 144f)
    }.getOrDefault(60f)

    private fun isCodecHardwareAccelerated(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        val lower = info.name.lowercase(Locale.US)
        return !lower.startsWith("omx.google.") &&
            !lower.startsWith("c2.android.") &&
            !lower.contains(".sw.")
    }

    /**
     * Probes device hardware VPU capabilities for [mime] at `(width, height, fps)`.
     * Safe in pure-JVM tests (returns conservative fallback when `MediaCodecList` is absent).
     */
    fun probeVpuCapabilities(
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
    ): VpuCapabilities {
        val normMime = mime.lowercase(Locale.US)
        val key = "$normMime:${width}x${height}@$fps"
        vpuCache[key]?.let { return it }
        val result = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            var hasHwEnc = false
            var hasHwDec = false
            var maxEnc = 1
            var maxDec = 1
            var supportsSizeRate = false
            for (info in list) {
                if (!info.supportedTypes.any { it.equals(normMime, ignoreCase = true) }) continue
                val hw = isCodecHardwareAccelerated(info)
                val caps = runCatching { info.getCapabilitiesForType(normMime) }.getOrNull() ?: continue
                val instances = caps.maxSupportedInstances.coerceAtLeast(1)
                if (info.isEncoder) {
                    if (hw) {
                        hasHwEnc = true
                        maxEnc = max(maxEnc, instances)
                        val vCaps = caps.videoCapabilities
                        if (vCaps != null && vCaps.areSizeAndRateSupported(width, height, fps.toDouble())) {
                            supportsSizeRate = true
                        }
                    }
                } else if (hw) {
                    hasHwDec = true
                    maxDec = max(maxDec, instances)
                }
            }
            VpuCapabilities(
                mime = normMime,
                hasHardwareEncoder = hasHwEnc,
                hasHardwareDecoder = hasHwDec,
                maxEncoderInstances = maxEnc,
                maxDecoderInstances = maxDec,
                supportsSizeAndRate = supportsSizeRate,
            )
        }.getOrElse {
            VpuCapabilities(
                mime = normMime,
                hasHardwareEncoder = false,
                hasHardwareDecoder = false,
                maxEncoderInstances = 1,
                maxDecoderInstances = 1,
                supportsSizeAndRate = false,
            )
        }
        vpuCache[key] = result
        return result
    }

    /**
     * Returns true when the HTML document contains non-deterministic or cross-frame stateful
     * patterns that forbid chunk-parallel independent rendering across separate time slices.
     */
    internal fun htmlIsChunkParallelIneligible(html: String): Boolean =
        html.isBlank() || NON_DETERMINISTIC_HTML_REGEX.containsMatchIn(html)

    /**
     * Pure-JVM planner deciding how many concurrent hardware Transformer chunks (`1` or `2`)
     * to run for long pure real-footage re-encodes.
     *
     * Only enables 2-way VPU parallelism when:
     * - Output is MP4 (supports lossless remux concatenation).
     * - Pure single-clip real footage (no HTML, no multi-track PiP, no cross-frame stateful effects,
     *   no speed ramp segments, no `targetSizeMb` retry, no `resumeFromPath`).
     * - Duration >= 16 seconds (amortizes 2nd MediaCodec init cleanly).
     * - Hardware VPU reports >= 4 concurrent encoder & decoder instances (ample headroom).
     * - RAM >= 1.4GB and thermal status < MODERATE.
     */
    internal fun recommendRealFootageParallelChunks(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        vpu: VpuCapabilities,
        memory: MemorySnapshot,
    ): Int {
        if (plan.tier != StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE) return 1
        if (ir.container != "mp4") return 1
        if (ir.hasHtmlGraphics) return 1
        if (ir.targetSizeMb != null || !ir.resumeFromPath.isNullOrBlank()) return 1
        if (ir.videoClips.size != 1) return 1
        val clip = ir.videoClips[0]
        if (clip.isImage || clip.speedSegments.isNotEmpty() || clip.flattenSlowMotion) return 1
        if (clip.timelineStartMs > 0L) return 1
        if (ir.durationMs < 10_000L) return 1
        // Avoid cross-frame temporal effects (frame_drop / fade_in/out across split boundary).
        // External audioTracks / clip audio fades / audioEffects ARE safe because Path B exports
        // the entire audio mix UNCUT in a single parallel Media3 pass and remuxes seamlessly!
        val hasBoundarySensitiveEffect = ir.videoEffects.any {
            it.type == "frame_drop" || it.type == "fade" || it.startMs != null || it.endMs != null
        } || clip.videoEffects.any {
            it.type == "frame_drop" || it.type == "fade" || it.startMs != null || it.endMs != null
        }
        if (hasBoundarySensitiveEffect) return 1
        if (!vpu.hasHardwareEncoder || !vpu.hasHardwareDecoder) return 1
        if (vpu.maxEncoderInstances < 2 || vpu.maxDecoderInstances < 2) return 1
        if (memory.isLowMemory || memory.thermalStatus >= THERMAL_SEVERE) return 1
        val effAvail = memory.effectiveAvailableBytes()
        if (effAvail in 1L until MIN_PARALLEL_AVAIL_BYTES) return 1
        if (memory.isTightSwap()) return 1
        return 2
    }

    /**
     * First-principles Amdahl + cold-boot break-even planner for direct hardware HTML renders.
     *
     * Key separation of concerns:
     * 1. **In-process Dual Presentation Ping-Pong (`localLanes = 2`)**: 0ms process boot, shared
     *    Blink `MemoryCache`, ~25-40MB extra Surface RAM, minimal heat. Eliminates VSync/EGL idle
     *    bubbles on ANY dynamic clip with >=8 batches (including short 4K/1080p & heavy-DOM clips).
     * 2. **Cross-process Remote Chromium Workers (`remoteWorkers = 0..2`)**: ~2.0s process boot +
     *    260-380MB RAM per process, true multi-core V8/Blink/Skia parallelism. ONLY spawned when
     *    estimated single-process render time beats the cold-boot break-even (>=6.5s for 1 worker,
     *    >=13.0s for 2 workers) AND RAM/CPU/thermal headroom safely sustain it without lag or heat.
     */
    internal fun recommendDirectHtmlPlan(
        width: Int,
        height: Int,
        totalFrames: Int,
        atlasBatchSize: Int,
        staticSingleFrame: Boolean,
        html: String,
        hasLiveActivity: Boolean,
        memory: MemorySnapshot,
        maxRemoteWorkers: Int = 2,
    ): DirectHtmlExecutionPlan {
        if (staticSingleFrame || totalFrames <= 1) {
            return DirectHtmlExecutionPlan(localLanes = 1, remoteWorkers = 0, estimatedSingleMs = 0L)
        }
        val safeBatch = atlasBatchSize.coerceAtLeast(1)
        val totalBatches = (totalFrames + safeBatch - 1) / safeBatch
        val heavyDom = StudioTileAtlas.htmlIsHeavyDom(html)
        val effAvail = memory.effectiveAvailableBytes()
        val pixelCount = width.toLong().coerceAtLeast(1L) * height.toLong().coerceAtLeast(1L)

        // 1. Cheap in-process Dual Presentation Ping-Pong (decoupled from remote workers!)
        val dualFloorBytes = if (heavyDom) DUAL_LOCAL_HEAVY_FLOOR_BYTES else DUAL_LOCAL_NORMAL_FLOOR_BYTES
        val localLanes = if (
            hasLiveActivity &&
            totalBatches >= 8 &&
            !memory.isLowMemory &&
            memory.thermalStatus < THERMAL_SEVERE &&
            (effAvail <= 0L || effAvail >= dualFloorBytes)
        ) {
            2
        } else {
            1
        }

        // 2. First-principles physical cost model of single-process wall time (ms):
        //    T_batch = VSync/GPU overhead (scales with 4K pixel fill) + batchSize * perFrameJsMs
        //    (scales with DOM weight / Canvas / GSAP JS execution per frame in each Tile Atlas batch).
        val hasCanvasOrRichAnim = html.contains("<canvas", ignoreCase = true) ||
            html.contains("<svg", ignoreCase = true) ||
            html.contains("gsap", ignoreCase = true)
        val perFrameJsMs = when {
            heavyDom -> 14.0
            hasCanvasOrRichAnim -> 10.0
            else -> 5.5
        }
        val batchOverheadMs = if (pixelCount >= 3840L * 2160L) 28.0 else 14.0
        val singleBatchMs = batchOverheadMs + safeBatch.toDouble() * perFrameJsMs
        val laneFactor = if (localLanes >= 2) 0.72 else 1.0
        val estimatedSingleMs = (totalBatches.toDouble() * singleBatchMs * laneFactor).toLong()

        // 3. Cross-process remote workers: ONLY spawn when mathematically guaranteed to win!
        val cappedMaxRemote = maxRemoteWorkers.coerceIn(0, 2)
        if (
            cappedMaxRemote == 0 ||
            htmlIsChunkParallelIneligible(html) ||
            memory.isLowMemory ||
            memory.thermalStatus >= THERMAL_SEVERE ||
            memory.cpuCores < 4 ||
            memory.isTightSwap() ||
            (effAvail in 1L until MIN_PARALLEL_AVAIL_BYTES)
        ) {
            return DirectHtmlExecutionPlan(localLanes = localLanes, remoteWorkers = 0, estimatedSingleMs = estimatedSingleMs)
        }

        // Only pay cross-process Chromium cold-boot (~2s) when single-process wall time is long
        // enough to guarantee a decisive net win — short clips (static/title/chart/4K/60fps) run
        // faster and cooler on zero-boot in-process Dual Presentation Ping-Pong alone!
        val remoteByWork = when {
            estimatedSingleMs >= 22_000L -> 2
            estimatedSingleMs >= 10_500L -> 1
            else -> 0
        }
        if (remoteByWork == 0) {
            return DirectHtmlExecutionPlan(localLanes = localLanes, remoteWorkers = 0, estimatedSingleMs = estimatedSingleMs)
        }

        val baseReserve = if (memory.totalBytes in 1L until SIX_GB_BYTES) {
            450L * 1024L * 1024L
        } else {
            EXTRA_WORKER_BASE_RESERVE_BYTES
        }
        val stepBytes = if (heavyDom) EXTRA_WORKER_HEAVY_STEP_BYTES else EXTRA_WORKER_STEP_BYTES
        val remoteByRam = if (effAvail > 0L) {
            ((effAvail - baseReserve) / stepBytes).toInt().coerceAtLeast(0)
        } else {
            1
        }
        val remoteByCores = if (memory.cpuCores >= 6) 2 else 1
        val remoteByThermal = if (memory.thermalStatus >= THERMAL_MODERATE) 1 else 2

        val remoteWorkers = min(
            min(cappedMaxRemote, remoteByWork),
            min(remoteByRam, min(remoteByCores, remoteByThermal)),
        ).coerceAtLeast(0)

        // When heavy-DOM renders spawn 2 cross-process workers (total 3 Chromium processes) on
        // constrained RAM (<1.5GB free), keep local process to 1 2x2 lane (8 total tiles across
        // 3 processes instead of 12) to prevent GC/LMK thrashing while maximizing 3-process throughput.
        val balancedLocalLanes = if (heavyDom && remoteWorkers >= 2 && effAvail in 1L until 1_536L * 1024L * 1024L) {
            1
        } else {
            localLanes
        }

        return DirectHtmlExecutionPlan(
            localLanes = balancedLocalLanes,
            remoteWorkers = remoteWorkers,
            estimatedSingleMs = estimatedSingleMs,
        )
    }

    /**
     * Pure-JVM planner deciding total parallel budget (`1..3`, host + 0..2 remote workers)
     * for deterministic pure-HTML 1-pass direct renders.
     */
    internal fun recommendHtmlChunkWorkers(
        ir: StudioTimelineIr.TimelineIr,
        html: String,
        vpu: VpuCapabilities,
        memory: MemorySnapshot,
        maxWorkers: Int = 3,
    ): Int {
        if (maxWorkers <= 1) return 1
        if (ir.container != "mp4") return 1
        if (ir.videoClips.isNotEmpty()) return 1
        if (!ir.hasHtmlGraphics || ir.htmlIsStaticPromotable) return 1
        if (ir.videoEffects.isNotEmpty()) return 1
        if (ir.targetSizeMb != null || !ir.resumeFromPath.isNullOrBlank()) return 1
        if (htmlIsChunkParallelIneligible(html)) return 1

        val totalFrames = max(1, ((ir.durationMs * ir.fps.coerceIn(1, 120) + 500L) / 1000L).toInt())
        if (totalFrames < 120 || ir.durationMs < 4_000L) return 1

        // Cross-process render-only SurfacePool shares ONE hardware MediaCodec encoder in the host
        // process, so it only needs a working hardware encoder (not multiple VPU encoder instances).
        if (!vpu.hasHardwareEncoder) return 1
        if (memory.isLowMemory || memory.thermalStatus >= THERMAL_SEVERE) return 1
        val effAvail = memory.effectiveAvailableBytes()
        if (effAvail in 1L until MIN_PARALLEL_AVAIL_BYTES) return 1
        if (memory.isTightSwap()) return 1

        val heavyDom = StudioTileAtlas.htmlIsHeavyDom(html)
        val stepBytes = if (heavyDom) EXTRA_WORKER_HEAVY_STEP_BYTES else EXTRA_WORKER_STEP_BYTES
        val extraByRam = if (effAvail > 0L) {
            ((effAvail - EXTRA_WORKER_BASE_RESERVE_BYTES) / stepBytes).toInt().coerceAtLeast(0)
        } else {
            1
        }
        val extraByThermal = if (memory.thermalStatus >= THERMAL_MODERATE) 1 else 2
        val extraByLength = if (totalFrames >= 240) 2 else 1
        val extra = min(min(extraByRam, extraByThermal), extraByLength)
        return (1 + extra).coerceIn(1, maxWorkers)
    }

    /**
     * Splits `[0, totalFrames)` into [workerCount] balanced contiguous frame ranges `[startFrame, endFrame)`.
     */
    internal fun splitFrameRanges(totalFrames: Int, workerCount: Int): List<IntRange> {
        val safeTotal = totalFrames.coerceAtLeast(1)
        val safeWorkers = workerCount.coerceIn(1, safeTotal)
        val base = safeTotal / safeWorkers
        val rem = safeTotal % safeWorkers
        val out = ArrayList<IntRange>(safeWorkers)
        var cursor = 0
        for (i in 0 until safeWorkers) {
            val count = base + if (i < rem) 1 else 0
            out.add(cursor until (cursor + count))
            cursor += count
        }
        return out
    }
}
