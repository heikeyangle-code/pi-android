package app.pi.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks asynchronous hardware media & GPU render jobs submitted over the local bridge.
 * Allows the Pi extension to poll progress and stream updates via `onUpdate`, or cancel
 * a running job on abort.
 */
object MediaJobManager {

    enum class Status(val wire: String) {
        QUEUED("queued"),
        RUNNING("running"),
        COMPLETED("completed"),
        FAILED("failed"),
        CANCELLED("cancelled"),
    }

    /** Lightweight summary of currently running/queued background jobs for foreground notification sync. */
    data class ActiveJobSnapshot(
        val activeCount: Int,
        val primaryJobId: String,
        val kind: String,
        val stage: String,
        val progress: Int,
    )

    class JobHandle(
        val id: String,
        val kind: String,
        val createdAtMs: Long = System.currentTimeMillis(),
        val seq: Long = nextSeq.incrementAndGet(),
    ) {
        private val lock = Any()

        @Volatile var status: Status = Status.QUEUED
            private set
        @Volatile var progress: Int = 0
            private set
        @Volatile var stage: String = "queued"
            private set
        @Volatile var output: JSONObject? = null
            private set
        @Volatile var error: String? = null
            private set
        @Volatile var errorDetails: JSONObject? = null
            private set
        @Volatile var updatedAtMs: Long = createdAtMs
            private set
        @Volatile var finishedAtMs: Long? = null
            private set
        private val cancelledFlag = AtomicBoolean(false)
        private val cancelHooks = ArrayList<() -> Unit>()
        private var lastNotifyMs: Long = 0L
        private var lastNotifyProgress: Int = -1
        private var lastNotifyStage: String = ""

        val isCancelled: Boolean get() = cancelledFlag.get()
        val isActive: Boolean get() = finishedAtMs == null && !cancelledFlag.get()

        fun setCancelHook(hook: () -> Unit) {
            val shouldInvoke = synchronized(lock) {
                if (finishedAtMs != null && !cancelledFlag.get()) return
                cancelHooks.clear()
                if (cancelledFlag.get()) {
                    true
                } else {
                    cancelHooks.add(hook)
                    false
                }
            }
            if (shouldInvoke) {
                runCatching { hook() }
            }
        }

        fun addCancelHook(hook: () -> Unit) {
            val shouldInvoke = synchronized(lock) {
                if (finishedAtMs != null && !cancelledFlag.get()) return
                if (cancelledFlag.get()) {
                    true
                } else {
                    cancelHooks.add(hook)
                    false
                }
            }
            if (shouldInvoke) {
                runCatching { hook() }
            }
        }

        fun updateProgress(percent: Int, stageLabel: String? = null) {
            var shouldNotify = false
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.RUNNING
                val clamped = percent.coerceIn(0, 100)
                progress = clamped
                if (stageLabel != null) stage = stageLabel
                val now = System.currentTimeMillis()
                updatedAtMs = now
                if (
                    stage != lastNotifyStage ||
                    kotlin.math.abs(clamped - lastNotifyProgress) >= 4 ||
                    now - lastNotifyMs >= 250L
                ) {
                    lastNotifyMs = now
                    lastNotifyProgress = clamped
                    lastNotifyStage = stage
                    shouldNotify = true
                }
            }
            if (shouldNotify) notifyObserver()
        }

        fun complete(result: JSONObject) {
            var changed = false
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.COMPLETED
                progress = 100
                stage = "done"
                output = result
                cancelHooks.clear()
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
                changed = true
            }
            if (changed) notifyObserver()
        }

        fun fail(message: String, details: JSONObject? = null) {
            var changed = false
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.FAILED
                stage = "failed"
                error = message
                errorDetails = details
                cancelHooks.clear()
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
                changed = true
            }
            if (changed) notifyObserver()
        }

        internal fun trimOutputIfExpired(nowMs: Long) {
            synchronized(lock) {
                val doneAt = finishedAtMs
                if (doneAt != null && output != null && (nowMs - doneAt) > OUTPUT_TTL_MS) {
                    output = JSONObject().put("evicted", true).put("reason", "ttl_expired")
                }
            }
        }

        fun cancel(): Boolean {
            var changed = false
            val hooksToInvoke: List<() -> Unit> = synchronized(lock) {
                if (status == Status.COMPLETED || status == Status.FAILED) return false
                if (status == Status.CANCELLED) return true
                cancelledFlag.set(true)
                status = Status.CANCELLED
                stage = "cancelled"
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
                changed = true
                val snapshot = ArrayList(cancelHooks)
                cancelHooks.clear()
                snapshot
            }
            for (hook in hooksToInvoke) {
                runCatching { hook.invoke() }
            }
            if (changed) notifyObserver()
            return true
        }

        fun toJson(): JSONObject = synchronized(lock) {
            JSONObject().apply {
                put("jobId", id)
                put("kind", kind)
                put("status", status.wire)
                put("progress", progress)
                put("stage", stage)
                put("createdAtMs", createdAtMs)
                put("updatedAtMs", updatedAtMs)
                finishedAtMs?.let { put("finishedAtMs", it) }
                output?.let { put("output", it) }
                error?.let { put("error", it) }
                errorDetails?.let { put("errorDetails", it) }
            }
        }
    }

    private const val MAX_RETAINED_JOBS = 40
    private const val OUTPUT_TTL_MS = 10L * 60L * 1000L
    private const val MAX_ACTIVE_JOBS = 12
    private val nextSeq = AtomicLong(0L)
    private val jobs = ConcurrentHashMap<String, JobHandle>()
    private val pruneLock = Any()

    @Volatile
    private var observer: ((ActiveJobSnapshot?) -> Unit)? = null

    fun setObserver(listener: ((ActiveJobSnapshot?) -> Unit)?) {
        observer = listener
    }

    fun activeSnapshot(): ActiveJobSnapshot? {
        val active = jobs.values
            .filter { it.isActive }
            .sortedBy { it.seq }
        if (active.isEmpty()) return null
        val primary = active.first()
        return ActiveJobSnapshot(
            activeCount = active.size,
            primaryJobId = primary.id,
            kind = primary.kind,
            stage = primary.stage,
            progress = primary.progress,
        )
    }

    private fun notifyObserver() {
        val cb = observer ?: return
        runCatching { cb(activeSnapshot()) }
    }

    fun create(kind: String): JobHandle {
        val id = "${kind}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val handle = JobHandle(id = id, kind = kind)
        synchronized(pruneLock) {
            val activeCount = jobs.values.count { it.isActive }
            if (activeCount >= MAX_ACTIVE_JOBS) {
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BUSY,
                        reason = "当前并发后台任务数已达上限（$MAX_ACTIVE_JOBS）。",
                        hint = "请等待部分任务完成或先取消不再需要的任务后再提交。",
                        retryable = true,
                    ),
                )
            }
            pruneIfNeeded()
            jobs[id] = handle
        }
        notifyObserver()
        return handle
    }

    fun get(id: String): JobHandle? = jobs[id]

    fun list(limit: Int = 20): JSONArray {
        val sorted = jobs.values
            .sortedByDescending { it.createdAtMs }
            .take(limit.coerceIn(1, 50))
        return JSONArray().apply {
            for (job in sorted) put(job.toJson())
        }
    }

    fun cancel(id: String): JSONObject {
        val job = jobs[id]
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "找不到任务：$id"))
        val cancelled = job.cancel()
        return job.toJson().put("cancelled", cancelled)
    }

    /** Cancels all active (queued/running) background jobs; returns the number cancelled. */
    fun cancelAllActive(): Int {
        var count = 0
        for (job in jobs.values.toList()) {
            if (job.isActive && job.cancel()) {
                count++
            }
        }
        notifyObserver()
        return count
    }

    internal fun clearForTests() {
        jobs.clear()
        observer = null
    }

    private fun pruneIfNeeded() {
        synchronized(pruneLock) {
            val now = System.currentTimeMillis()
            for (job in jobs.values) {
                job.trimOutputIfExpired(now)
            }
            if (jobs.size < MAX_RETAINED_JOBS) return
            val finished = jobs.values
                .filter { it.finishedAtMs != null }
                .sortedBy { it.finishedAtMs }
            val toDrop = (jobs.size - MAX_RETAINED_JOBS + 8).coerceAtLeast(1)
            for (job in finished.take(toDrop)) {
                jobs.remove(job.id)
            }
        }
    }
}
