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
        @Volatile var status: Status = Status.QUEUED
        @Volatile var progress: Int = 0
        @Volatile var stage: String = "queued"
        @Volatile var output: JSONObject? = null
        @Volatile var error: String? = null
        @Volatile var updatedAtMs: Long = createdAtMs
        @Volatile var finishedAtMs: Long? = null
        private val cancelledFlag = AtomicBoolean(false)
        @Volatile private var cancelHook: (() -> Unit)? = null

        val isCancelled: Boolean get() = cancelledFlag.get()

        fun setCancelHook(hook: () -> Unit) {
            cancelHook = hook
            if (cancelledFlag.get()) {
                runCatching { hook() }
            }
        }

        fun updateProgress(percent: Int, stageLabel: String? = null) {
            if (cancelledFlag.get()) return
            status = Status.RUNNING
            progress = percent.coerceIn(0, 100)
            if (stageLabel != null) stage = stageLabel
            updatedAtMs = System.currentTimeMillis()
        }

        fun complete(result: JSONObject) {
            if (cancelledFlag.get()) return
            status = Status.COMPLETED
            progress = 100
            stage = "done"
            output = result
            val now = System.currentTimeMillis()
            updatedAtMs = now
            finishedAtMs = now
        }

        fun fail(message: String) {
            if (cancelledFlag.get()) return
            status = Status.FAILED
            stage = "failed"
            error = message
            val now = System.currentTimeMillis()
            updatedAtMs = now
            finishedAtMs = now
        }

        fun cancel(): Boolean {
            if (status == Status.COMPLETED || status == Status.FAILED) return false
            if (!cancelledFlag.compareAndSet(false, true)) return true
            status = Status.CANCELLED
            stage = "cancelled"
            val now = System.currentTimeMillis()
            updatedAtMs = now
            finishedAtMs = now
            runCatching { cancelHook?.invoke() }
            return true
        }

        fun toJson(): JSONObject = JSONObject().apply {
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

    private const val MAX_RETAINED_JOBS = 40
    private val jobs = ConcurrentHashMap<String, JobHandle>()

    fun create(kind: String): JobHandle {
        pruneIfNeeded()
        val id = "${kind}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val handle = JobHandle(id = id, kind = kind)
        jobs[id] = handle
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
