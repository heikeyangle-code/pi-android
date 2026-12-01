package app.pi.bridge

import android.content.Context
import android.os.Process as AndroidProcess
import android.os.SystemClock
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService implementation running in an isolated Shizuku-spawned
 * process (uid=2000 ADB or uid=0 root).
 *
 * Provides both a no-arg constructor and a `(Context)` constructor for full
 * compatibility with Shizuku v13+ and earlier versions per RikkaApps/Shizuku-API
 * documentation.
 */
@Keep
class DeviceShizukuUserService : IShizukuExecService.Stub {

    @Keep
    constructor() : super()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    private val activeProcesses = ConcurrentHashMap<String, Process>()
    private val cancelledIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun destroy() {
        val snapshot = activeProcesses.values.toList()
        activeProcesses.clear()
        cancelledIds.clear()
        for (process in snapshot) {
            runCatching { process.destroyForcibly() }
        }
        exitProcess(0)
    }

    override fun getUid(): Int = AndroidProcess.myUid()

    override fun cancel(execId: String?): Boolean {
        if (execId.isNullOrBlank()) return false
        cancelledIds.add(execId)
        val process = activeProcesses.remove(execId) ?: return false
        runCatching { process.destroyForcibly() }
        return true
    }

    override fun exec(
        execId: String?,
        command: String?,
        cwd: String?,
        timeoutMs: Int,
        maxOutputBytes: Int,
    ): String {
        val startedAt = SystemClock.elapsedRealtime()
        val uid = AndroidProcess.myUid()
        val id = execId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val cmd = command ?: ""

        if (cmd.isBlank()) {
            return buildResultJson(
                exitCode = -1,
                timedOut = false,
                cancelled = false,
                stdout = "",
                stderr = "command 不能为空。",
                truncated = false,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
            )
        }

        val effectiveTimeoutMs = if (timeoutMs <= 0) {
            DEFAULT_TIMEOUT_MS
        } else {
            timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        }
        val effectiveMaxBytes = if (maxOutputBytes <= 0) {
            DEFAULT_MAX_OUTPUT_BYTES
        } else {
            maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)
        }

        if (cancelledIds.remove(id)) {
            return buildResultJson(
                exitCode = -1,
                timedOut = false,
                cancelled = true,
                stdout = "",
                stderr = "",
                truncated = false,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
            )
        }

        val builder = ProcessBuilder("/system/bin/sh", "-c", cmd)
        if (!cwd.isNullOrBlank()) {
            val dir = File(cwd)
            if (!dir.exists() || !dir.isDirectory) {
                return buildResultJson(
                    exitCode = -1,
                    timedOut = false,
                    cancelled = false,
                    stdout = "",
                    stderr = "工作目录不存在或不是目录：$cwd",
                    truncated = false,
                    durationMs = SystemClock.elapsedRealtime() - startedAt,
                    uid = uid,
                )
            }
            builder.directory(dir)
        }

        val process = try {
            builder.start()
        } catch (error: Throwable) {
            return buildResultJson(
                exitCode = -1,
                timedOut = false,
                cancelled = false,
                stdout = "",
                stderr = "启动 shell 进程失败：${error.message ?: error::class.java.simpleName}",
                truncated = false,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                uid = uid,
            )
        }

        activeProcesses[id] = process
        if (cancelledIds.contains(id)) {
            runCatching { process.destroyForcibly() }
        }

        var outCapture = StreamCapture(ByteArray(0), false)
        var errCapture = StreamCapture(ByteArray(0), false)
        var timedOut = false
        var cancelled = false
        var exitCode = -1

        try {
            // Close stdin immediately so commands waiting on interactive input do not hang.
            runCatching { process.outputStream.close() }

            val outThread = Thread(
                { outCapture = readCappedBytes(process.inputStream, effectiveMaxBytes) },
                "shizuku-stdout-$id",
            ).apply { isDaemon = true }
            val errThread = Thread(
                { errCapture = readCappedBytes(process.errorStream, effectiveMaxBytes) },
                "shizuku-stderr-$id",
            ).apply { isDaemon = true }

            outThread.start()
            errThread.start()

            val finished = try {
                process.waitFor(effectiveTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }

            cancelled = cancelledIds.contains(id)
            if (!finished) {
                if (!cancelled) timedOut = true
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) }
            }

            // Re-check cancellation in case cancel() arrived right as waitFor returned.
            if (cancelledIds.contains(id)) {
                cancelled = true
            }

            outThread.join(STREAM_JOIN_MS)
            errThread.join(STREAM_JOIN_MS)

            exitCode = if (timedOut || cancelled) {
                -1
            } else {
                runCatching { process.exitValue() }.getOrDefault(-1)
            }
        } finally {
            activeProcesses.remove(id, process)
            cancelledIds.remove(id)
            if (runCatching { process.isAlive }.getOrDefault(false)) {
                runCatching { process.destroyForcibly() }
            }
        }

        val stdout = decodeUtf8Safely(outCapture.bytes, outCapture.truncated)
        val stderr = decodeUtf8Safely(errCapture.bytes, errCapture.truncated)
        val truncated = outCapture.truncated || errCapture.truncated

        return buildResultJson(
            exitCode = exitCode,
            timedOut = timedOut,
            cancelled = cancelled,
            stdout = stdout,
            stderr = stderr,
            truncated = truncated,
            durationMs = SystemClock.elapsedRealtime() - startedAt,
            uid = uid,
        )
    }

    private class StreamCapture(
        val bytes: ByteArray,
        val truncated: Boolean,
    )

    /**
     * Reads raw bytes from [stream] into a bounded [ByteArrayOutputStream] up to
     * [maxBytes], then drains any remaining output until EOF so the child process
     * never deadlocks on a full pipe. Decoding happens once after collection to
     * prevent multi-byte UTF-8 sequences from splitting across read chunks.
     */
    private fun readCappedBytes(stream: InputStream, maxBytes: Int): StreamCapture {
        val output = ByteArrayOutputStream(minOf(maxBytes, READ_BUFFER_BYTES))
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var written = 0
        var truncated = false
        try {
            stream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val remaining = maxBytes - written
                    if (remaining > 0) {
                        val toWrite = minOf(count, remaining)
                        output.write(buffer, 0, toWrite)
                        written += toWrite
                        if (count > remaining) {
                            truncated = true
                        }
                    } else {
                        truncated = true
                    }
                }
            }
        } catch (_: Throwable) {
            // Stream closed when the child exits or is forcibly destroyed.
        }
        return StreamCapture(output.toByteArray(), truncated)
    }

    /**
     * Decodes UTF-8 once from the full byte buffer. If the buffer was truncated
     * at [maxOutputBytes], trims any incomplete trailing UTF-8 multi-byte sequence
     * so the tail never ends with a stray U+FFFD replacement character.
     */
    private fun decodeUtf8Safely(bytes: ByteArray, truncated: Boolean): String {
        if (bytes.isEmpty()) return ""
        var end = bytes.size
        if (truncated) {
            end = trimIncompleteUtf8Tail(bytes)
        }
        if (end <= 0) return ""
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun trimIncompleteUtf8Tail(bytes: ByteArray): Int {
        val len = bytes.size
        // Walk back over up to 3 trailing continuation bytes (10xxxxxx).
        var i = len - 1
        var continuations = 0
        while (i >= 0 && continuations < 3 && (bytes[i].toInt() and 0xC0) == 0x80) {
            i--
            continuations++
        }
        if (i < 0) return len
        val lead = bytes[i].toInt() and 0xFF
        val expectedLen = when {
            (lead and 0x80) == 0 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> return len
        }
        val actualLen = len - i
        return if (actualLen < expectedLen) i else len
    }

    private fun buildResultJson(
        exitCode: Int,
        timedOut: Boolean,
        cancelled: Boolean,
        stdout: String,
        stderr: String,
        truncated: Boolean,
        durationMs: Long,
        uid: Int,
    ): String = JSONObject().apply {
        put("exitCode", exitCode)
        put("timedOut", timedOut)
        put("cancelled", cancelled)
        put("stdout", stdout)
        put("stderr", stderr)
        put("truncated", truncated)
        put("durationMs", durationMs)
        put("uid", uid)
    }.toString()

    companion object {
        private const val READ_BUFFER_BYTES = 8 * 1024
        private const val MIN_TIMEOUT_MS = 500
        private const val DEFAULT_TIMEOUT_MS = 30_000
        private const val MAX_TIMEOUT_MS = 3_600_000
        private const val MIN_OUTPUT_BYTES = 1024
        private const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        // Keep per-stream cap safely below Android's 1 MiB Binder IPC transaction limit.
        private const val MAX_OUTPUT_BYTES = 384 * 1024
        private const val DESTROY_GRACE_MS = 2_000L
        private const val STREAM_JOIN_MS = 1_000L
    }
}
