package app.pi.bridge.studio

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process

/**
 * Zero-side-effect wrapper around Android 12+ (API 31+) ADPF [PerformanceHintManager].
 *
 * Tells PowerHAL / EAS that the active render and GL threads are executing a deadline-driven
 * workload so the SoC promotes them to big/prime cores (e.g. X1/A78 on Snapdragon 888) and
 * reduces frame-time jitter, then releases the hint immediately on [close].
 *
 * Silently no-ops on API < 31 or devices whose HAL does not support hint sessions.
 */
internal object StudioPerfHint {

    interface Session : AutoCloseable {
        fun reportWorkDurationNs(actualDurationNs: Long)
        override fun close()
    }

    private object NoOpSession : Session {
        override fun reportWorkDurationNs(actualDurationNs: Long) = Unit
        override fun close() = Unit
    }

    /**
     * Starts an ADPF hint session for the given in-process thread IDs (`tids`).
     *
     * Note: Android requires all TIDs to belong to the calling process.
     */
    fun startSession(
        context: Context,
        tids: IntArray = intArrayOf(Process.myTid()),
        targetWorkDurationNanos: Long = 8_000_000L,
    ): Session {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return NoOpSession
        val validTids = tids.filter { it > 0 }.distinct().toIntArray()
        if (validTids.isEmpty() || targetWorkDurationNanos <= 0L) return NoOpSession
        return runCatching {
            val mgr = context.getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? PerformanceHintManager
                ?: return NoOpSession
            val session = mgr.createHintSession(validTids, targetWorkDurationNanos)
                ?: return NoOpSession
            Api31Session(session)
        }.getOrDefault(NoOpSession)
    }

    private class Api31Session(
        private val raw: PerformanceHintManager.Session,
    ) : Session {
        @Volatile
        private var closed = false

        override fun reportWorkDurationNs(actualDurationNs: Long) {
            if (closed || actualDurationNs <= 0L) return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    raw.reportActualWorkDuration(actualDurationNs)
                }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    raw.close()
                }
            }
        }
    }
}
