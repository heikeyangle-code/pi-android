package app.pi.runtime

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Gate probe for [GuestEngine.Chroot] — verifies Root (`su`), `chroot`, tool execution
 * (`GuestToolProbe`), and dynamic ELF execution (`ProrootExecProbe`) inside the real rootfs.
 *
 * Uses the exact same [ProrootProbe.Verdict] and [ProrootProbeCache] format as
 * [ProrootProbe] and [TawcrootProbe] so `RuntimeSelection`, `ProrootProbeNarrative`,
 * `RuntimeEngineScreen`, and `DiagnosticsReport` render all four engines uniformly.
 */
object ChrootProbe {

    const val EXEC_TIMEOUT_MS: Long = 20_000L

    private const val MAX_OUTPUT_CHARS = 64_000
    private const val CACHE_VERSION = "c1"

    fun key(revision: String, digest: String): String =
        ProrootProbeCache.key(revision, digest, CACHE_VERSION)

    /**
     * Identity digest for chroot: encodes the detected chroot binary path and unshare capability.
     * Returns empty string when Root / `chroot` is unavailable.
     */
    fun digestOf(forceRefresh: Boolean = false): String {
        val caps = ChrootCommand.detectCapabilities(forceRefresh)
        if (!caps.ready) return ""
        val ns = if (caps.supportsUnshareMount) "ns1" else "ns0"
        return "root:${caps.chrootBinary}:$ns"
    }

    fun cached(paths: PiPaths, revision: String, digest: String): ProrootProbe.Verdict? {
        if (digest.isEmpty()) return null
        val key = key(revision, digest)
        val text = runCatching { paths.chrootProbeCache().readText() }.getOrNull()
        val parsed = ProrootProbeCache.parse(text, key) ?: return null
        return ProrootProbe.Verdict(passed = parsed.passed, key = key, detail = parsed.detail, cached = true)
    }

    /** Run root capability check + GuestToolProbe + ProrootExecProbe under Chroot, caching the verdict. */
    fun run(paths: PiPaths, storage: File?, revision: String, digest: String): ProrootProbe.Verdict {
        val key = key(revision, digest)
        val detail = mutableListOf<String>()

        val caps = ChrootCommand.detectCapabilities(forceRefresh = true)
        if (!caps.ready) {
            detail += "✗ Root/Chroot 权限检查：${caps.detail}"
            return ProrootProbe.Verdict(
                passed = false,
                key = key,
                detail = detail,
                cached = false,
            )
        }
        detail += "✓ Root/Chroot 权限检查：${caps.detail}"

        val tools = runCatching { GuestToolProbe.run(paths, storage, GuestEngine.Chroot) }.getOrElse { error ->
            GuestToolProbe.Report(
                emptyList(),
                launchError = "chroot 工具链探针抛了异常：${error::class.java.simpleName}: ${error.message}",
            )
        }
        detail += tools.describe()

        val exec = runExecStage(paths, storage)
        detail += exec.describe().map { "  $it" }

        val passed = tools.ok && exec.ok
        runCatching {
            paths.runtime.mkdirs()
            paths.chrootProbeCache().writeText(ProrootProbeCache.render(key, passed, detail))
        }
        return ProrootProbe.Verdict(
            passed = passed,
            key = key,
            detail = detail,
            cached = false,
            tools = tools,
            exec = exec,
        )
    }

    private fun runExecStage(paths: PiPaths, storage: File?): ProrootExecProbe.Report {
        val output = runCatching {
            val argv = GuestCommandLine.build(
                paths, GuestEngine.Chroot, ProrootExecProbe.guestCommand(), cwd = "/", storage = storage,
            )
            val builder = ProcessBuilder(argv)
                .directory(paths.runtime)
                .redirectErrorStream(true)
            val process = PersistentProcessSpawner.start(builder)
            val finished = runCatching { process.waitFor(EXEC_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) {
                val partial = drainProcessAvailable(process.inputStream, MAX_OUTPUT_CHARS, 300L)
                process.destroyForcibly()
                runCatching { process.inputStream.close() }
                runCatching { process.outputStream.close() }
                val tail = partial.trim().takeLast(200)
                if (tail.isBlank()) {
                    "chroot 探针 ${EXEC_TIMEOUT_MS / 1000} 秒没有返回"
                } else {
                    "chroot 探针 ${EXEC_TIMEOUT_MS / 1000} 秒没有返回；已收到的输出：$tail"
                }
            } else {
                val code = runCatching { process.exitValue() }.getOrNull()
                val text = process.inputStream.reader().use { it.readText() }.take(MAX_OUTPUT_CHARS)
                runCatching { process.outputStream.close() }
                if (ProrootExecProbe.MARKER !in text) {
                    val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                    buildString {
                        if (text.isNotBlank()) append(text).append('\n')
                        append("chroot: 探针退出码 ").append(code ?: "未知")
                        if (first != null) append("；第一行输出：").append(first.take(200))
                        append('\n')
                    }
                } else text
            }
        }.getOrElse { error -> "chroot 启动探针失败：${error::class.java.simpleName}: ${error.message}" }
        return ProrootExecProbe.parse(output)
    }
}
