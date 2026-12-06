package app.pi.runtime

import app.pi.runtime.termux.GuestSystem
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * On-demand, single-command live environment health check that works identically for BOTH
 * **Ubuntu 24.04** (via the active container engine) and **Termux Native** (direct Bionic exec).
 *
 * Replaces the legacy 60-second Ubuntu-only `GuestToolProbe` / `ProrootProbe` gates:
 *  - NEVER runs automatically during boot or engine switching.
 *  - Runs ONE lightweight shell command (`~200-800ms`) checking `node`, `pi`, `git`, `rg`, `fd`.
 *  - Reports clean per-tool status & version strings for `RuntimeEngineScreen` and `DiagnosticsReport`.
 */
object EnvironmentCheck {

    private const val TIMEOUT_MS = 12_000L
    private const val MAX_OUTPUT_BYTES = 256 * 1024
    private const val MARKER_PREFIX = "__PI_ENV_CHECK__\t"

    data class ToolItem(
        val name: String,
        val ok: Boolean,
        val version: String? = null,
        val path: String? = null,
        val required: Boolean = true,
    )

    data class Report(
        val system: GuestSystem,
        val engineLabel: String,
        val items: List<ToolItem>,
        val durationMs: Long,
        val launchError: String? = null,
    ) {
        val ok: Boolean
            get() = launchError == null && items.isNotEmpty() && items.filter { it.required }.all { it.ok }

        fun describe(): List<String> = buildList {
            if (launchError != null) {
                add("✗ $launchError")
                return@buildList
            }
            for (item in items) {
                val mark = when {
                    item.ok -> "✓"
                    item.required -> "✗"
                    else -> "·"
                }
                val ver = item.version?.takeIf { it.isNotBlank() } ?: if (item.ok) "ok" else "not found"
                val where = item.path?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                add("$mark ${item.name}: $ver$where")
            }
        }
    }

    /**
     * Execute one bounded command inside the active system (`layout`) to verify core CLI tools.
     * Must be called off the main thread (`Dispatchers.IO`).
     */
    fun run(
        paths: PiPaths,
        storage: File?,
        system: GuestSystem = paths.activeSystem,
        ubuntuEngine: GuestEngine? = null,
    ): Report {
        val startedAt = System.nanoTime()
        val layout = paths.layoutFor(system)
        val script = buildCheckScript(layout)

        val engineLabel: String
        val builder: ProcessBuilder
        try {
            val nativePlan = layout.nativeCommandPlan(
                guestCommand = script,
                cwd = layout.guestHome,
                extraEnv = mapOf("NO_COLOR" to "1"),
                fallbackWorkDir = layout.hostHome,
            )
            if (nativePlan != null) {
                engineLabel = "Termux Native"
                builder = nativePlan.builder.redirectErrorStream(true)
            } else {
                val selection = RuntimeSelection.of(paths)
                val plan = selection.plan(
                    guestCommand = script,
                    cwd = layout.guestHome,
                    storage = storage,
                    extraEnv = mapOf("NO_COLOR" to "1"),
                    engineOverride = ubuntuEngine,
                )
                engineLabel = plan.engine.name.lowercase()
                builder = ProcessBuilder(plan.argv)
                    .directory(GuestCommandLine.hostCwd(paths, plan.engine))
                    .redirectErrorStream(true)
                    .also { it.environment().putAll(plan.environment) }
            }
        } catch (err: Throwable) {
            return Report(
                system = system,
                engineLabel = if (system == GuestSystem.Termux) "Termux Native" else (ubuntuEngine?.name?.lowercase() ?: "container"),
                items = emptyList(),
                durationMs = elapsedMs(startedAt),
                launchError = "${err::class.java.simpleName}: ${err.message ?: "无法构建自检命令"}",
            )
        }

        val process = try {
            PersistentProcessSpawner.start(builder)
        } catch (err: Throwable) {
            return Report(
                system = system,
                engineLabel = engineLabel,
                items = emptyList(),
                durationMs = elapsedMs(startedAt),
                launchError = "无法启动进程：${err::class.java.simpleName}: ${err.message}",
            )
        }

        val outputRef = java.util.concurrent.atomic.AtomicReference("")
        val readerThread = Thread({
            val captured = runCatching {
                val buf = ByteArray(4096)
                val out = java.io.ByteArrayOutputStream()
                val stream = process.inputStream
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    val remaining = MAX_OUTPUT_BYTES - out.size()
                    if (remaining > 0) {
                        out.write(buf, 0, minOf(n, remaining))
                    }
                }
                out.toString(Charsets.UTF_8.name())
            }.getOrDefault("")
            outputRef.set(captured)
        }, "pi-env-check-reader").apply {
            isDaemon = true
            start()
        }
        runCatching { process.outputStream.close() }

        val finished = runCatching { process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
            runCatching { readerThread.join(500L) }
            return Report(
                system = system,
                engineLabel = engineLabel,
                items = emptyList(),
                durationMs = elapsedMs(startedAt),
                launchError = "环境自检超时（>${TIMEOUT_MS / 1000}s）",
            )
        }

        runCatching { readerThread.join(2_000L) }
        val output = outputRef.get()
        val items = parseOutput(output)
        if (items.isEmpty()) {
            val code = runCatching { process.exitValue() }.getOrNull()
            val tail = output.trim().takeLast(240).replace('\n', ' ')
            return Report(
                system = system,
                engineLabel = engineLabel,
                items = emptyList(),
                durationMs = elapsedMs(startedAt),
                launchError = buildString {
                    append("自检未返回有效结果（exit ${code ?: "?"}）")
                    if (tail.isNotBlank()) append("：$tail")
                },
            )
        }

        return Report(
            system = system,
            engineLabel = engineLabel,
            items = items,
            durationMs = elapsedMs(startedAt),
        )
    }

    internal fun buildCheckScript(layout: ActiveSystemLayout): String {
        val node = ShellQuote.quote(layout.guestNode)
        val fd = ShellQuote.quote(layout.guestFd)
        return """
            check_one() {
              name="${'$'}1"; bin="${'$'}2"; flag="${'$'}3"; req="${'$'}4"
              resolved=""
              if [ -x "${'$'}bin" ]; then
                resolved="${'$'}bin"
              elif command -v "${'$'}name" >/dev/null 2>&1; then
                resolved="$(command -v "${'$'}name")"
              fi
              if [ -n "${'$'}resolved" ]; then
                raw="$("${'$'}resolved" "${'$'}flag" 2>&1)"
                code=${'$'}?
                ver="$(printf '%s\n' "${'$'}raw" | head -n 1 | tr '\t\r\n' '   ')"
                if [ "${'$'}code" -eq 0 ]; then
                  printf '%s%s\t1\t%s\t%s\t%s\n' '$MARKER_PREFIX' "${'$'}name" "${'$'}req" "${'$'}ver" "${'$'}resolved"
                else
                  printf '%s%s\t0\t%s\texit %s: %s\t%s\n' '$MARKER_PREFIX' "${'$'}name" "${'$'}req" "${'$'}code" "${'$'}ver" "${'$'}resolved"
                fi
              else
                printf '%s%s\t0\t%s\t\t\n' '$MARKER_PREFIX' "${'$'}name" "${'$'}req"
              fi
            }
            check_one node $node --version 1
            check_one git git --version 1
            check_one rg rg --version 0
            check_one fd $fd --version 0
            if [ -x "$(command -v pi 2>/dev/null || echo '')" ]; then
              printf '%spi\t1\t1\tready\t%s\n' '$MARKER_PREFIX' "$(command -v pi)"
            else
              printf '%spi\t0\t1\t\t\n' '$MARKER_PREFIX'
            fi
        """.trimIndent()
    }

    internal fun parseOutput(stdout: String): List<ToolItem> {
        val out = mutableListOf<ToolItem>()
        for (line in stdout.lineSequence()) {
            if (!line.startsWith(MARKER_PREFIX)) continue
            val parts = line.removePrefix(MARKER_PREFIX).split('\t')
            if (parts.size < 3) continue
            val name = parts[0].trim()
            if (name.isEmpty()) continue
            val ok = parts[1].trim() == "1"
            val required = parts[2].trim() != "0"
            val version = parts.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            val path = parts.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
            out += ToolItem(
                name = name,
                ok = ok,
                version = version,
                path = path,
                required = required,
            )
        }
        return out
    }

    private fun elapsedMs(startedNs: Long): Long =
        ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
}
