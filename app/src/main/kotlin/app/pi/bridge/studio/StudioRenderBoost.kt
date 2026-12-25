package app.pi.bridge.studio

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager

/**
 * Lightweight wrapper over Android 12+ (API 31+) ADPF [PerformanceHintManager].
 *
 * Supplies real frame work-duration feedback to PowerHAL / EAS so active studio render
 * and GL threads stay scheduled on performance cores without thermal/frequency dithering,
 * then releases the hint session cleanly on [close]. Silently returns a no-op session on
 * older Android releases or unsupported HALs.
 */
internal object StudioRenderBoost {

    interface Session : AutoCloseable {
        fun reportFrameDurationNs(durationNs: Long)
        override fun close()
    }

    private object NoOpSession : Session {
        override fun reportFrameDurationNs(durationNs: Long) = Unit
        override fun close() = Unit
    }

    fun open(
        context: Context,
        tids: IntArray,
        targetWorkDurationNs: Long = 8_000_000L,
    ): Session {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return NoOpSession
        if (targetWorkDurationNs <= 0L) return NoOpSession
        val uniqueTids = tids.filter { it > 0 }.distinct().toIntArray()
        if (uniqueTids.isEmpty()) return NoOpSession
        return runCatching {
            val manager = context.getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? PerformanceHintManager
                ?: return NoOpSession
            val raw = manager.createHintSession(uniqueTids, targetWorkDurationNs)
                ?: return NoOpSession
            Api31HintSession(raw)
        }.getOrDefault(NoOpSession)
    }

    private class Api31HintSession(
        private val raw: PerformanceHintManager.Session,
    ) : Session {
        @Volatile
        private var closed = false

        override fun reportFrameDurationNs(durationNs: Long) {
            if (closed || durationNs <= 0L) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { raw.reportActualWorkDuration(durationNs) }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { raw.close() }
            }
        }
    }
}
