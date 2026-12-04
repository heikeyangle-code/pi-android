package app.pi.packages

import android.os.Environment
import app.pi.runtime.EngineRefusal
import app.pi.runtime.GuestCommandLine
import app.pi.runtime.GuestTreeReaper
import app.pi.runtime.ProrootLaunchHandle
import app.pi.runtime.RuntimeSelection
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one non-interactive command inside the guest, and reports exactly what
 * happened.
 *
 * ## Why this is not [app.pi.runtime.PtyLauncher]
 *
 * `PtyLauncher` allocates a real pty with the guest's `script(1)` so pi's TUI can
 * work. That is the wrong tool here, and specifically so:
 *
 *  - pi decides whether it may prompt for project trust with
 *    `process.stdin.isTTY && process.stdout.isTTY`
 *    (`package-manager-cli.ts:733-735` → `createProjectTrustContext({hasUI: appMode
 *    === "interactive"})`, `:779-784`). **Under a pty that is `true`**, so
 *    `resolveProjectTrusted` reaches `ctx.ui.select` and blocks on
 *    `showStartupSelector` — an unseen TUI menu waiting for a keypress that will
 *    never come (`core/project-trust.ts:86-95`). Over a pipe it is `false`, the
 *    gate returns `false` deterministically (`:86-88`), and `-l` then fails with
 *    pi's own clear message instead of hanging.
 *  - `chalk` colours its output on a pty, which would put SGR sequences in
 *    messages the app shows the user. Over a pipe chalk emits plain text; `NO_COLOR`
 *    is set anyway so the outcome cannot depend on chalk's detection.
 *  - An install is a batch job. A pty buys nothing and costs determinism.
 *
 * The one thing a pty would help with is an interactive credential prompt
 * (`git clone` over SSH asking for a passphrase). That case is **not** handled by
 * hanging: [ENV] sets `GIT_TERMINAL_PROMPT=0` and a `BatchMode` `GIT_SSH_COMMAND`,
 * which is pi's own recommendation for non-interactive runs (`docs/packages.md:89`
 * — "For non-interactive runs (for example CI), you can set `GIT_TERMINAL_PROMPT=0`
 * to disable credential prompts and set `GIT_SSH_COMMAND` … to fail fast"). A
 * package that needs an interactive prompt therefore fails with git's message, and
 * the user is pointed at the Workbench terminal tab, where the same command can be
 * run under a real pty.
 *
 * ## What is reused
 *
 * The argv and environment come from [app.pi.runtime.RuntimeSelection] — the same
 * decision point [app.pi.engine.PiEngineHost] and `PtyLauncher` use, which in turn
 * delegates the recipe to `ProotCommand`/`ProrootCommand` over the shared
 * `GuestRecipe`. There is no second invocation recipe in this file: it adds
 * environment variables for a batch run and nothing else. That matters, because a
 * divergence between how the engine is launched and how `pi install` is launched
 * would be invisible until a user installed a package that then behaved differently
 * from the same package installed by hand.
 *
 * That divergence had already happened, and this is where it was fixed: the engine
 * binds the durable agent dir over guest `/root/.pi/agent` (`PiEngineHost.kt:285-294`,
 * with `PI_CODING_AGENT_DIR` at `:302`), and this command did not — so `pi install`
 * wrote a `settings.json` the running engine never read, reported success, and
 * changed nothing. [bindList] now passes the same two binds and [agentDirEnv] the
 * same two variables, and asserts the agreement rather than restating it.
 */
class GuestCommand(private val layout: AgentLayout) {

    /** One completed (or abandoned) guest command. */
    data class Outcome(
        /** The exact argv handed to the runtime; reported so the user can reproduce it. */
        val argv: List<String>,
        /** The guest command string, i.e. what `bash -c` received. */
        val guestCommand: String,
        /** Null when the process never started or was killed on timeout. */
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        /** Non-null when the runtime itself could not be started. */
        val launchError: String? = null,
        /**
         * What the runtime selection did around this command: which engine ran it,
         * and — when a proroot attempt had to be retried on proot — that sentence.
         *
         * This is the *fallback* half of the three-layer contract reaching a surface
         * that can show it (the diagnostic report and the log today; the callers that
         * render `stdout`/`stderr` are outside this change's scope). A list rather
         * than a string, because a retry has two facts: the failure, then the
         * decision to fall back.
         */
        val notes: List<String> = emptyList(),
        /**
         * True when the guest wrote more than [MAX_STREAM_CHARS] to stdout (`stdout`
         * or `stderr`). The kept text is a **prefix**, and the caller must say so: a
         * partially shown npm log that looks complete is the silent-failure shape this
         * field exists to remove.
         */
        val outputTruncated: Boolean = false,
    ) {
        val ok: Boolean get() = launchError == null && !timedOut && exitCode == 0

        /** Everything the guest said, in the order a terminal would show it. */
        val combined: String get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trimEnd())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(stderr.trimEnd())
            }
            // Last, so the sentence is not itself cut off, and only when something
            // was: the UI's whole promise here is that what it shows is what happened.
            if (outputTruncated) {
                if (isNotEmpty()) append('\n')
                append("（输出过长，已截断：只保留每个流的前 ${MAX_STREAM_CHARS / 1024} KB）")
            }
        }

        /** True when the guest produced no output at all. */
        val silent: Boolean get() = combined.isBlank()
    }

    /**
     * @param guestCommand a command string evaluated by `bash -c` **inside** the
     *        rootfs, so it may name guest paths (`/opt/node/bin/node`, `/workspace`).
     * @param cwd the guest cwd. For anything pi does with project settings this
     *        must be the workspace, because pi resolves `<cwd>/.pi/settings.json`
     *        and writes the trust key from `process.cwd()`.
     * @param timeoutMs hard cap. On expiry the process tree is stopped —
     *        `--kill-on-exit` on proot, [GuestTreeReaper] on proroot, because
     *        proroot rejects that option — and
     *        [Outcome.timedOut] is set. The app never reports a timeout as success.
     *
     * ## The runtime, and the one retry
     *
     * The argv/environment come from [RuntimeSelection], the app's single decision
     * point. Package installs and the `@` mention scan are both on the daily path, so
     * they take the opt-in proroot runtime when it is available — this is not an
     * install-path caller in the sense that matters (`RuntimeProvisioner` extracts
     * the runtime itself, in Kotlin, and never goes through here).
     *
     * If a proroot launch fails **before doing any work** — the process will not
     * start, or the launcher exits non-zero with its own diagnostic inside the start
     * grace — the failure is counted against the persistent streak and the command is
     * retried **once** on proot, so the user's install still happens. Both sentences
     * travel in [Outcome.notes].
     */
    fun run(
        guestCommand: String,
        cwd: String = layout.guestWorkspace,
        timeoutMs: Long = INSTALL_TIMEOUT_MS,
        extraEnv: Map<String, String> = emptyMap(),
        /**
         * 子进程每吐出一块 stdout/stderr 就同步回调一次（在读管道的线程上，不在调用线程）。
         *
         * 为什么需要：`pi mcp login` 在打印授权网址之后**一直等**浏览器回调，调用方要在命令
         * 还没结束时就拿到那个网址去打开浏览器；一次性的 [Outcome] 只有结束后才有。其余调用方
         * 不传，行为与之前完全一致。proroot→proot 重试时回调会再收到一遍重试进程的输出。
         */
        onOutput: ((String) -> Unit)? = null,
    ): Outcome {
        if (layout.paths.activeSystem == app.pi.runtime.termux.GuestSystem.Termux) {
            return runInTermux(guestCommand, cwd, timeoutMs, extraEnv, onOutput)
        }
        val selection = RuntimeSelection.of(layout.paths)
        val binds = bindList()
        val env = ENV + agentDirEnv() + extraEnv
        val storage = Environment.getExternalStorageDirectory()
        val plan = selection.plan(guestCommand, cwd, storage, binds, env)
        val first = execute(plan, guestCommand, timeoutMs, onOutput)
        val failure = first.failure
        if (plan.usingExperimental && failure != null) {
            // Layer ②: count it, then run the same command on proot so the user's
            // intent still happens. The retry is forced — `allowProroot = false` —
            // rather than re-decided, because a re-decision would consult the gate
            // and could pick proroot again for a command that just failed on it.
            selection.recordEngineFailure(failure)
            val retryPlan = selection.plan(guestCommand, cwd, storage, binds, env, allowProroot = false)
            val second = execute(retryPlan, guestCommand, timeoutMs, onOutput)
            // The retry plan's own notes are deliberately *not* included: it is
            // built with `allowProroot = false`, whose reason is "the install/maintenance
            // path", and that would be a lie about why this run is on proot. The
            // sentence below is the true one.
            return second.outcome.copy(
                notes = plan.notes + "${plan.engine.name.lowercase()} 启动失败（$failure），本次已用 proot 重试一次",
            )
        }
        // A command that ran at all proves the runtime works, whatever the command's
        // own exit code was: the streak counts *launch* failures, and clearing it on a
        // failed `npm install` would let a broken runtime look healthy.
        if (plan.usingExperimental && first.outcome.launchError == null) selection.recordEngineSuccess()
        return first.outcome.copy(notes = plan.notes)
    }

    private fun runInTermux(
        guestCommand: String,
        cwd: String,
        timeoutMs: Long,
        extraEnv: Map<String, String>,
        onOutput: ((String) -> Unit)?,
    ): Outcome {
        val termux = layout.paths.termux
        val argv = app.pi.runtime.termux.TermuxEnvironment.buildShellCommand(termux, guestCommand)
        val env = ENV + agentDirEnv() + extraEnv
        val workDir = java.io.File(cwd).takeIf { it.isDirectory }
            ?: layout.hostWorkspace.apply { mkdirs() }
        val process = try {
            val builder = app.pi.runtime.termux.TermuxEnvironment.configureProcessBuilder(
                ProcessBuilder(argv),
                paths = termux,
                cwd = workDir,
                extraEnv = env,
            )
            app.pi.runtime.PersistentProcessSpawner.start(builder)
        } catch (error: Throwable) {
            return Outcome(
                argv = argv,
                guestCommand = guestCommand,
                exitCode = null,
                stdout = "",
                stderr = "",
                timedOut = false,
                launchError = "${error::class.java.simpleName}: ${error.message}",
            )
        }
        val out = StringBuilder()
        val err = StringBuilder()
        val outOverflow = AtomicBoolean(false)
        val errOverflow = AtomicBoolean(false)
        val outThread = pump(process.inputStream, out, outOverflow, onOutput)
        val errThread = pump(process.errorStream, err, errOverflow, onOutput)
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        outThread.join(READER_JOIN_MS)
        errThread.join(READER_JOIN_MS)
        return Outcome(
            argv = argv,
            guestCommand = guestCommand,
            exitCode = if (finished) runCatching { process.exitValue() }.getOrNull() else null,
            stdout = synchronized(out) { out.toString() },
            stderr = synchronized(err) { err.toString() },
            timedOut = !finished,
            outputTruncated = outOverflow.get() || errOverflow.get(),
        )
    }

    /** One attempt, plus the launch handle whose pid only a proroot launch has. */
    private class Attempt(
        val outcome: Outcome,
        val handle: ProrootLaunchHandle?,
        val failure: String?,
    )

    private fun execute(
        plan: RuntimeSelection.Plan,
        guestCommand: String,
        timeoutMs: Long,
        onOutput: ((String) -> Unit)? = null,
    ): Attempt {
        // Armed **before** the process starts: the handle identifies this launch by
        // the config table that appears after this moment, which is the only pid the
        // platform will let the app learn (`ProrootLaunchHandle` says why).
        val handle = plan.armHandle(layout.paths)
        val process = try {
            val builder = ProcessBuilder(plan.argv)
                .directory(GuestCommandLine.hostCwd(layout.paths, plan.engine))
                .also { it.environment().putAll(plan.environment) }
            app.pi.runtime.PersistentProcessSpawner.start(builder)
        } catch (error: Throwable) {
            return Attempt(
                outcome = Outcome(
                    argv = plan.argv,
                    guestCommand = guestCommand,
                    exitCode = null,
                    stdout = "",
                    stderr = "",
                    timedOut = false,
                    launchError = "${error::class.java.simpleName}: ${error.message}",
                ),
                handle = handle,
                failure = if (plan.usingExperimental) {
                    "无法启动 ${plan.engine.name.lowercase()}：${error::class.java.simpleName}: ${error.message}"
                } else {
                    null
                },
            )
        }
        // Both pipes must be drained concurrently, and **before** anything waits: a
        // single-threaded read of stdout followed by stderr deadlocks as soon as the
        // guest fills the other pipe's buffer — and `npm install` on a phone prints far
        // more than one pipe buffer's worth. Resolving the pid also blocks (up to
        // `ProrootLaunchHandle.DEFAULT_RESOLVE_TIMEOUT_MS`), so it happens after the
        // readers exist rather than before them.
        val out = StringBuilder()
        val err = StringBuilder()
        // Per stream, because "stdout was cut" and "stderr was cut" are different
        // facts for whoever reads the outcome; both are reported.
        val outOverflow = AtomicBoolean(false)
        val errOverflow = AtomicBoolean(false)
        val outThread = pump(process.inputStream, out, outOverflow, onOutput)
        val errThread = pump(process.errorStream, err, errOverflow, onOutput)

        // The launcher's pid, from its own config table plus this launch's token. Null
        // when it never appeared; see [ProrootLaunchHandle] for why nothing is guessed
        // in that case.
        handle?.resolveLauncherPid(process = process)

        // proroot's launcher refuses a bad argument set **immediately** and exits with
        // its usage line. Sampling a short grace
        // window is what turns that into a fallback instead of a failed install: a
        // real command that is still running after the grace costs nothing extra,
        // because the long wait below then starts where this one left off.
        val finished = if (plan.usingExperimental) {
            process.waitFor(PROROOT_START_GRACE_MS, TimeUnit.MILLISECONDS) ||
                process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } else {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        if (!finished) {
            // **Capture before killing anything.** The tree is only visible through the
            // launcher's parent-child edges, and killing the launcher reparents its
            // children to init, after which they cannot be told apart from any other
            // process (see [GuestTreeReaper.capture]). Killing first and reaping second —
            // the obvious order, and the one this code had — leaks exactly the tree the
            // reaper exists for.
            val captured = if (plan.usingExperimental) {
                val pid = handle?.launcherPid
                if (pid == null) {
                    synchronized(err) {
                        err.append("\n超时后无法回收 guest 进程树：拿不到 launcher pid（${plan.engine.name.lowercase()} 的 launch token 没在 /proc 里出现）")
                    }
                    null
                } else {
                    runCatching {
                        GuestTreeReaper.capture(pid, expectedStartTime = handle?.launcherStartTime)
                    }.getOrNull()
                        ?: run {
                            synchronized(err) {
                                err.append("\n超时后无法回收 guest 进程树：launcher pid 已不存在或已被回收")
                            }
                            null
                        }
                }
            } else {
                null
            }
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            if (captured != null) {
                val report = runCatching { GuestTreeReaper.reap(captured) }.getOrNull()
                if (report != null && !report.clean) {
                    synchronized(err) {
                        err.append("\n停止超时命令后仍有 guest 进程存活：${report.survivors.joinToString()}")
                    }
                }
            }
        }
        outThread.join(READER_JOIN_MS)
        errThread.join(READER_JOIN_MS)
        handle?.deleteConfig()

        val stdoutSnapshot = synchronized(out) { out.toString() }
        val stderrSnapshot = synchronized(err) { err.toString() }
        val exitCode = if (finished) runCatching { process.exitValue() }.getOrNull() else null
        val failure = if (plan.usingExperimental && exitCode != null && exitCode != 0) {
            EngineRefusal.of(plan.engine, "$stdoutSnapshot\n$stderrSnapshot")
        } else {
            null
        }
        return Attempt(
            outcome = Outcome(
                argv = plan.argv,
                guestCommand = guestCommand,
                exitCode = exitCode,
                stdout = stdoutSnapshot,
                stderr = stderrSnapshot,
                timedOut = !finished,
                outputTruncated = outOverflow.get() || errOverflow.get(),
            ),
            handle = handle,
            failure = failure,
        )
    }

    /**
     * Drain one pipe into [into] forever, keeping at most [MAX_STREAM_CHARS] of it.
     *
     * The reader must never stop reading — a full pipe blocks the guest mid-command,
     * and `npm install` prints far more than one pipe buffer — but nothing bounds what
     * it *keeps*: `pi install` runs npm, whose output on a bad dependency tree (or a
     * package that prints in a loop) is unbounded, and the app process would be holding
     * every byte of it as strings until the command finished. This is the same
     * reasoning `DeviceShell.readCapped` (50 KiB) and `PiEngineSession`'s stderr drain
     * (64 KB) already apply; the cap here is generous because these strings become the
     * user-visible result of an install.
     *
     * Past the cap the bytes are still read and dropped, and [Outcome.outputTruncated]
     * says so: a silent truncation would let the UI present a partial npm log as the
     * whole one.
     */
    private fun pump(
        stream: InputStream,
        into: StringBuilder,
        overflow: AtomicBoolean,
        listener: ((String) -> Unit)? = null,
    ): Thread {
        val thread = Thread {
            runCatching {
                stream.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        if (listener != null) runCatching { listener(String(buffer, 0, read)) }
                        synchronized(into) {
                            if (into.length >= MAX_STREAM_CHARS) {
                                overflow.set(true)
                                return@synchronized
                            }
                            into.append(buffer, 0, read)
                        }
                    }
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        return thread
    }

    /**
     * The extra binds: the workspace, and **only** the workspace (2026-09-23). `-l` writes
     * `<cwd>/.pi/settings.json`, so that bind is required.
     *
     * ## Why the agent dir is no longer bound
     *
     * This is a *different process*, and proot binds are per-invocation — but the agent dir
     * no longer needs a bind to be the right directory: `PiPaths.agentDir` is
     * `<rootfs>/root/.pi/agent`, which is exactly the guest's `/root/.pi/agent`, so this
     * command and the running engine both reach it through the rootfs prefix.
     *
     * That is the structural version of what this method used to do with a bind. The bug it
     * closes is the same one: `pi install 'npm:foo'` printing `Installed npm:foo`, exiting
     * 0, and writing the `packages` entry where the engine would never look. Binding would
     * fix that too — but it would put a bind mountpoint exactly where `npm install` writes,
     * and proroot's `scandir`/`mkstemp`/`mkdtemp` fail anywhere under such a bind
     *. [PiAgentDirContract.misleadingAgentDirBinds] is
     * the replacement check: with the directory itself correct, the only thing left worth
     * asserting is that nothing redirects that guest path.
     */
    private fun bindList(): List<Pair<String, String>> {
        layout.ensureAgentMirrorDir()
        val binds = if (app.pi.runtime.GuestWorkspacePath.needsBind(layout.paths.rootfs, layout.hostWorkspace, layout.guestWorkspace)) {
            java.io.File(layout.paths.rootfs, layout.guestWorkspace.removePrefix("/")).mkdirs()
            listOf(layout.workspaceBind())
        } else {
            emptyList()
        }
        val misleading = PiAgentDirContract.misleadingAgentDirBinds(binds)
        check(misleading.isEmpty()) {
            "guest 命令把 agent 目录绑到了别处：$misleading；" +
                "这会让 pi install/list 写到一个引擎不读的目录"
        }
        return binds
    }

    /**
     * `PI_CODING_AGENT_DIR` and `PI_CODING_AGENT_SESSION_DIR`, exactly as the engine
     * sets them (`PiEngineHost.kt:302-303`).
     *
     * The bind already puts the right directory at `/root/.pi/agent`; the variables
     * make pi's own resolution explicit instead of depending on `HOME`
     * (`config.ts:528-532` falls back to `homedir()/.pi/agent`), so the two processes
     * cannot drift if that ever changes. (The *bind* is what a reader can check after
     * the fact: proot's `-b host:guest` pairs are in [Outcome.argv], which the screen
     * prints as the command it actually ran. Environment variables are not.)
     */
    private fun agentDirEnv(): Map<String, String> = mapOf(
        PiAgentDirContract.ENV_VAR to layout.guestAgentDir,
        PiAgentDirContract.SESSION_ENV_VAR to PiAgentDirContract.sessionDir(layout.guestAgentDir),
    )

    companion object {
        /**
         * npm/git over a phone network. Long enough that a slow but working install
         * is not killed, short enough that a wedged one does not hold the UI
         * forever. The app states the timeout in the failure message rather than
         * presenting it as a package error.
         */
        const val INSTALL_TIMEOUT_MS: Long = 10 * 60 * 1000L

        /**
         * `pi update`, which does the same network work as an install for **every**
         * configured source in one run (npm registry lookups plus a git reconcile for
         * each; `core/package-manager.ts:1091-1148`), so it gets the same budget
         * rather than the install timeout per package. A partial answer is not
         * available here: pi prints one result line at the end, after all sources.
         */
        const val UPDATE_TIMEOUT_MS: Long = 10 * 60 * 1000L

        /** `pi list` reads two JSON files; it should never take a minute. */
        const val LIST_TIMEOUT_MS: Long = 60 * 1000L

        /**
         * How much of each stream is kept, in characters.
         *
         * Generous, because these strings are the user-visible result of an install
         * and a real `npm install` log is tens of KB. It exists only to put a ceiling
         * on a command whose output is unbounded: past it the reader keeps draining
         * (a full pipe blocks the guest) and stops keeping, and
         * [Outcome.outputTruncated] says so.
         */
        const val MAX_STREAM_CHARS: Int = 2 * 1024 * 1024

        /**
         * How long a proroot launch gets to fail before we believe it started.
         *
         * proroot's launcher rejects an argument set immediately (`docs/proroot-
         * research.md` §4.2), so a refusal is visible within milliseconds; the grace
         * exists so that a *successful* fast command (`true`, `pi --version`) is not
         * mistaken for one, and it costs nothing when the process is still running —
         * the full timeout is then entered with the grace already elapsed.
         */
        const val PROROOT_START_GRACE_MS: Long = 1_500L

        private const val READER_JOIN_MS = 2_000L

        /**
         * Batch-mode environment. Each entry is a decision, not a default:
         *
         *  - `NO_COLOR` — chalk must not emit SGR into text the app displays.
         *  - `GIT_TERMINAL_PROMPT=0`, `GIT_SSH_COMMAND=...BatchMode=yes` —
         *    `docs/packages.md:89`, so a credential prompt fails fast instead of
         *    hanging a pipe with no reader. `ConnectTimeout=5` bounds a dead host.
         *  - `PI_SKIP_VERSION_CHECK=1` — the engine already sets this
         *    (`PiEngineHost.kt:127`); a package command must not add a surprise
         *    update check.
         *  - `CI=1` — suppresses npm's interactive-ish output formatting, which is
         *    what makes `pi list`'s and npm's stdout stable to parse.
         */
        val ENV: Map<String, String> = mapOf(
            "NO_COLOR" to "1",
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_SSH_COMMAND" to "ssh -o BatchMode=yes -o ConnectTimeout=5",
            "PI_SKIP_VERSION_CHECK" to "1",
            "CI" to "1",
        )
    }
}
