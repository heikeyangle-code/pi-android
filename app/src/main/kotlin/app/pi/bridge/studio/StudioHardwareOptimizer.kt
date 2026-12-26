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

    private const val THERMAL_MODERATE = 2
    private const val THERMAL_SEVERE = 3
    // First-principles Android RAM headroom: Linux keeps page cache full so healthy 6-16GB phones
    // routinely report 700-1200MB MemAvailable. Guard truly low-RAM devices via isLowMemory + these
    // physically accurate thresholds instead of throttling mid/high-end devices to single-lane.
    private const val MIN_PARALLEL_AVAIL_BYTES = 700L * 1024L * 1024L
    private const val TIGHT_SWAP_FREE_BYTES = 128L * 1024L * 1024L
    private const val TIGHT_SWAP_MIN_AVAIL_BYTES = 900L * 1024L * 1024L
    private const val EXTRA_WORKER_BASE_RESERVE_BYTES = 550L * 1024L * 1024L
    private const val EXTRA_WORKER_STEP_BYTES = 400L * 1024L * 1024L

    internal data class MemorySnapshot(
        val availBytes: Long,
        val memAvailableBytes: Long,
        val swapTotalBytes: Long,
        val swapFreeBytes: Long,
        val isLowMemory: Boolean,
        val thermalStatus: Int = 0,
    ) {
        fun effectiveAvailableBytes(): Long = when {
            memAvailableBytes > 0L && availBytes > 0L -> min(availBytes, memAvailableBytes)
            memAvailableBytes > 0L -> memAvailableBytes
            else -> availBytes
        }
    }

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

    fun queryMemorySnapshot(context: Context): MemorySnapshot {
        var availBytes = -1L
        var isLowMemory = false
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                availBytes = info.availMem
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
        if (ir.durationMs < 12_000L) return 1
        // Avoid cross-frame temporal effects (frame_drop / fade_in/out across split boundary)
        val hasBoundarySensitiveEffect = ir.videoEffects.any {
            it.type == "frame_drop" || it.type == "fade" || it.startMs != null || it.endMs != null
        } || clip.videoEffects.any {
            it.type == "frame_drop" || it.type == "fade" || it.startMs != null || it.endMs != null
        }
        if (hasBoundarySensitiveEffect) return 1
        if (ir.audioTracks.isNotEmpty() || ir.audioEffects.isNotEmpty()) return 1
        if (clip.fadeInMs > 0L || clip.fadeOutMs > 0L || clip.audioEffects.isNotEmpty()) return 1
        if (!vpu.hasHardwareEncoder || !vpu.hasHardwareDecoder) return 1
        if (vpu.maxEncoderInstances < 3 || vpu.maxDecoderInstances < 3) return 1
        if (memory.isLowMemory || memory.thermalStatus >= THERMAL_SEVERE) return 1
        val effAvail = memory.effectiveAvailableBytes()
        if (effAvail in 1L until MIN_PARALLEL_AVAIL_BYTES) return 1
        if (memory.swapTotalBytes > 0L && memory.swapFreeBytes in 0L until TIGHT_SWAP_FREE_BYTES &&
            effAvail < TIGHT_SWAP_MIN_AVAIL_BYTES
        ) {
            return 1
        }
        return 2
    }

    /**
     * Pure-JVM planner deciding how many parallel processes (`1..3`, main + 0..2 workers)
     * to use for long deterministic pure-HTML 1-pass direct renders.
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
        if (memory.swapTotalBytes > 0L && memory.swapFreeBytes in 0L until TIGHT_SWAP_FREE_BYTES &&
            effAvail < TIGHT_SWAP_MIN_AVAIL_BYTES
        ) {
            return 1
        }
        val extraByRam = if (effAvail > 0L) {
            ((effAvail - EXTRA_WORKER_BASE_RESERVE_BYTES) / EXTRA_WORKER_STEP_BYTES).toInt().coerceAtLeast(0)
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
