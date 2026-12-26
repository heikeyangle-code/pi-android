package app.pi.bridge.studio

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.view.Display
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Hardware performance hint (ADPF), memory/swap safety snapshot, and dynamic display refresh rate
 * helpers for Pi Studio rendering.
 *
 * All platform APIs are strictly guarded by [Build.VERSION.SDK_INT] so minSdk 26 devices run
 * cleanly with zero runtime linkage errors.
 */
internal object StudioRenderBoost {

    private const val MIN_EFFECTIVE_AVAIL_BYTES = 1_050L * 1024L * 1024L
    private const val TIGHT_SWAP_FREE_BYTES = 256L * 1024L * 1024L
    private const val TIGHT_SWAP_MIN_AVAIL_BYTES = 1_400L * 1024L * 1024L
    private const val EXTRA_WORKER_BASE_RESERVE_BYTES = 900L * 1024L * 1024L
    private const val EXTRA_WORKER_STEP_BYTES = 600L * 1024L * 1024L
    private const val THERMAL_MODERATE = 2
    private const val THERMAL_SEVERE = 3
    private const val THERMAL_CRITICAL = 4

    internal data class MemorySnapshot(
        val availBytes: Long,
        val memAvailableBytes: Long,
        val swapTotalBytes: Long,
        val swapFreeBytes: Long,
        val isLowMemory: Boolean,
        val thermalStatus: Int = 0,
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

    fun beginBoost(context: Context, fps: Int): BoostSession {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return BoostSession.NO_OP
        return runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm != null && pm.currentThermalStatus >= THERMAL_MODERATE) {
                return BoostSession.NO_OP
            }
            val manager = context.getSystemService(PerformanceHintManager::class.java)
                ?: return BoostSession.NO_OP
            val safeFps = fps.coerceIn(24, 120).toLong()
            val targetWorkDurationNs = minOf(16_666_667L, 1_000_000_000L / safeFps)
            val session = manager.createHintSession(
                intArrayOf(Process.myTid()),
                targetWorkDurationNs,
            ) ?: return BoostSession.NO_OP
            BoostSession(
                reportFn = { actualNs -> session.reportActualWorkDuration(actualNs) },
                closeFn = { session.close() },
            )
        }.getOrDefault(BoostSession.NO_OP)
    }

    /**
     * Single-thread high-priority GL executor (`Process.THREAD_PRIORITY_DISPLAY`) with optional
     * ADPF hint session binding on the Media3 video-frame-processor thread.
     */
    fun createHighPriorityGlExecutor(
        context: Context,
        fps: Int,
        threadName: String = "PiStudioGl",
        enableAdpf: Boolean = true,
    ): Pair<ExecutorService, Closeable> {
        val appContext = context.applicationContext
        val boostRef = AtomicReference<BoostSession>(BoostSession.NO_OP)
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
                val session = if (enableAdpf) beginBoost(appContext, fps) else BoostSession.NO_OP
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

    internal fun safeExtraChromiumWorkers(
        snapshot: MemorySnapshot,
        maxAllowed: Int = 2,
    ): Int {
        if (maxAllowed <= 0 || snapshot.isLowMemory) return 0
        if (snapshot.thermalStatus >= THERMAL_CRITICAL) return 0
        val effectiveMax = if (snapshot.thermalStatus >= THERMAL_SEVERE) min(maxAllowed, 1) else maxAllowed
        val effectiveAvail = when {
            snapshot.memAvailableBytes > 0L && snapshot.availBytes > 0L ->
                min(snapshot.availBytes, snapshot.memAvailableBytes)
            snapshot.memAvailableBytes > 0L -> snapshot.memAvailableBytes
            else -> snapshot.availBytes
        }
        if (effectiveAvail < MIN_EFFECTIVE_AVAIL_BYTES) return 0
        if (
            snapshot.swapTotalBytes > 0L &&
            snapshot.swapFreeBytes >= 0L &&
            snapshot.swapFreeBytes < TIGHT_SWAP_FREE_BYTES &&
            effectiveAvail < TIGHT_SWAP_MIN_AVAIL_BYTES
        ) {
            return 0
        }
        val extra = ((effectiveAvail - EXTRA_WORKER_BASE_RESERVE_BYTES) / EXTRA_WORKER_STEP_BYTES).toInt()
        return extra.coerceIn(0, effectiveMax)
    }

    fun safeExtraChromiumWorkers(context: Context, maxAllowed: Int = 2): Int =
        safeExtraChromiumWorkers(queryMemorySnapshot(context), maxAllowed)

    fun queryMaxDisplayRefreshRate(context: Context): Float = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return 60f
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60f
        val maxModeHz = display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        maxModeHz.coerceIn(60f, 144f)
    }.getOrDefault(60f)
}
