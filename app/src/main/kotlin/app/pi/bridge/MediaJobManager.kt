package app.pi.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    class JobHandle(
        val id: String,
        val kind: String,
        val createdAtMs: Long = System.currentTimeMillis(),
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
        @Volatile var updatedAtMs: Long = createdAtMs
            private set
        @Volatile var finishedAtMs: Long? = null
            private set
        private val cancelledFlag = AtomicBoolean(false)
        private var cancelHook: (() -> Unit)? = null

        val isCancelled: Boolean get() = cancelledFlag.get()

        fun setCancelHook(hook: () -> Unit) {
            val shouldInvoke = synchronized(lock) {
                cancelHook = hook
                cancelledFlag.get()
            }
            if (shouldInvoke) {
                runCatching { hook() }
            }
        }

        fun updateProgress(percent: Int, stageLabel: String? = null) {
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.RUNNING
                progress = percent.coerceIn(0, 100)
                if (stageLabel != null) stage = stageLabel
                updatedAtMs = System.currentTimeMillis()
            }
        }

        fun complete(result: JSONObject) {
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.COMPLETED
                progress = 100
                stage = "done"
                output = result
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
            }
        }

        fun fail(message: String) {
            synchronized(lock) {
                if (finishedAtMs != null || cancelledFlag.get()) return
                status = Status.FAILED
                stage = "failed"
                error = message
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
            }
        }

        fun cancel(): Boolean {
            val hookToInvoke: (() -> Unit)? = synchronized(lock) {
                if (status == Status.COMPLETED || status == Status.FAILED) return false
                if (status == Status.CANCELLED) return true
                cancelledFlag.set(true)
                status = Status.CANCELLED
                stage = "cancelled"
                val now = System.currentTimeMillis()
                updatedAtMs = now
                finishedAtMs = now
                cancelHook
            }
            if (hookToInvoke != null) {
                runCatching { hookToInvoke.invoke() }
            }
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
            }
        }
    }

    private const val MAX_RETAINED_JOBS = 40
    private val jobs = ConcurrentHashMap<String, JobHandle>()
    private val pruneLock = Any()

    fun create(kind: String): JobHandle {
        val id = "${kind}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val handle = JobHandle(id = id, kind = kind)
        synchronized(pruneLock) {
            pruneIfNeeded()
            jobs[id] = handle
        }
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

    private fun pruneIfNeeded() {
        synchronized(pruneLock) {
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
