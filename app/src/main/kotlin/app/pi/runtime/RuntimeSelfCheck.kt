package app.pi.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Proves, on the actual device, that the runtime can execute guest binaries.
 *
 * This exists because the whole architecture rests on one platform behaviour
 * that cannot be tested anywhere except a phone: Android 10+ refuses `execve()`
 * on files in an app's own data directory, and the pi runtime lives precisely
 * there. The two ways around it are:
 *
 *   - `targetSdk 28` — the pre-W^X sandbox Termux pins. Known good.
 *   - `targetSdk >= 29` — proot's loader is exec'd from `nativeLibraryDir` and
 *     maps the guest binaries itself. Reported to work, not proven here.
 *
 * If the second path silently fails, the symptom is a mysterious `ENOENT` or a
 * hung turn somewhere in the middle of a tool call. So instead of waiting for
 * that, the app runs this check at startup and says what actually happened.
 *
 * The check is deliberately end-to-end: it does not inspect policies or read
 * `/proc`, it simply asks proot to run something in the guest and returns the
 * result.
 */
class RuntimeSelfCheck(private val paths: PiPaths) {

    enum class Status {
        /** proot ran a guest binary and we read its output. The runtime works. */
        Ok,

        /** The runtime has not been unpacked yet. */
        NotProvisioned,

        /**
         * The tree is there but a file the guest cannot run without is missing or unusable
         * — the current `proot error: '/bin/bash' not found` class of failure.
         *
         * Why this is its own status rather than "proot failed": the old check started
         * `/bin/bash` to see whether the runtime worked, so a missing bash reported itself
         * as `proot 返回了非预期结果 (exit 1)` — a sentence that names neither the file nor
         * the cause, and that sent the first device report down the wrong path. The local
         * check below ([RuntimeTreeAudit.failures]) answers this **before** spawning proot,
         * so the card says "缺 /bin/bash" instead, and proot is only blamed for things that
         * are actually proot's.
         */
        TreeIncomplete,

        /**
         * proot itself could not start. Usually SELinux denying `ptrace` (hardened
         * ROMs), a missing loader, or the native library not extracted.
         */
        ProotFailed,

        /**
         * proot started but the guest binary could not be executed — this is the
         * W^X case, and it means this targetSdk cannot host the runtime.
         */
        GuestExecDenied,
    }

    data class Outcome(
        val status: Status,
        val detail: String,
        val exitCode: Int? = null,
        val stdout: String = "",
        val stderr: String = "",
    ) {
        val ok: Boolean get() = status == Status.Ok
    }

    suspend fun run(
        storage: File? = null,
        preferredEngine: GuestEngine = RuntimeSelection.of(paths).selectedEngine,
    ): Outcome = withContext(Dispatchers.IO) {
        if (!paths.rootfs.isDirectory) {
            return@withContext Outcome(
                Status.NotProvisioned,
                "运行时尚未安装：缺少 ${paths.rootfs.path}",
            )
        }
        val activeEngine = resolveSelfCheckEngine(preferredEngine)
        if (activeEngine == GuestEngine.Proot) {
            if (!paths.prootBinary().exists()) {
                return@withContext Outcome(
                    Status.NotProvisioned,
                    "运行时尚未安装：缺少 proot 二进制",
                )
            }
            if (!paths.prootLoader().exists()) {
                return@withContext Outcome(
                    Status.ProotFailed,
                    "缺少 proot loader（${paths.prootLoader().name}）——jniLibs 里没有它，" +
                        "targetSdk >= 29 时 proot 无法启动",
                )
            }
        }

        // A pass at this exact unpacked revision is as good as a fresh probe.
        //
        // What this check answers is "can this device execute a guest binary", a
        // property of the payload plus the ROM — and the payload's identity *is* the
        // provisioning stamp. The probe is a whole proot process with a 60 s
        // `waitFor` budget on the critical path to the first prompt, so repeating it
        // on every boot costs 0.3–3 s to re-learn something that cannot have changed.
        //
        // The structural checks above deliberately run **before** the stamp: deleting
        // the rootfs, the proot binary or the loader must not be masked by a stale
        // pass. Nothing is written on a failure (see the end of this function), so a
        // failure is never cached, and `RuntimeProvisioner.wipe()` removes the stamp
        // together with the tree it describes.
        val revision = paths.stampRevision()
        val checkKey = selfCheckKey(revision, activeEngine)
        if (!checkKey.isNullOrEmpty() && passedAtKey(checkKey)) {
            return@withContext Outcome(
                Status.Ok,
                "运行时可用（这个解包版本上次已通过自检，本次没有重复探测）",
            )
        }

        // The tree itself, before proot is asked to run anything out of it — and **after**
        // the pass stamp, which is what keeps this off the per-boot path.
        //
        // Why that order: a pass at this revision means a proot guest really executed a
        // binary here, which is a stronger statement than "the files are there" — and the
        // provisioner already gates every unpack and records `audited` in the stamp. So the
        // local check is only worth running when we are about to pay for a proot probe
        // anyway (first boot after an update, or a tree whose pass stamp is missing). Before
        // this reordering it ran on **every** boot: four `stat`s plus the exec bit for every
        // user, forever, to re-learn what the pass stamp had already answered.
        //
        // It still runs before proot, which is the point of having it: proot's `not found`
        // cannot distinguish "this rootfs has no /bin/bash" from "proot cannot translate
        // paths on this ROM", and the first device report of this class was read as the
        // second for exactly that reason.
        val problems = RuntimeTreeAudit.failures(paths.rootfs, RuntimeTreeAudit.CRITICAL_REQUIREMENTS)
        if (problems.isNotEmpty()) {
            return@withContext Outcome(
                Status.TreeIncomplete,
                "运行时不完整（解包没有把 guest 起不来的文件写全）：\n" + problems.joinToString("\n"),
            )
        }

        // `echo` from the guest's own coreutils: if this prints, then exec of a
        // guest binary worked, which is the entire question.
        //
        // **proot, always.** This is the maintenance path, and it is one of the two
        // things `RuntimeSelection`'s division of labour keeps off the opt-in runtime
        // (`docs/proroot-research.md` §7.1/§9.2: install and maintenance stay on
        // proot; only the daily execute path may switch). The reason is not caution
        // for its own sake: this check is what tells the user whether the runtime can
        // execute a guest binary *at all*, so running it through the thing that is
        // itself optional would make a proroot problem look like a broken device.
        // The stop path stays proot's own (`--kill-on-exit`), so no reaper is needed.
        val marker = "pi-runtime-ok"
        val primaryOutcome = runProbeOnce(activeEngine, marker, storage)
        val outcome = if (primaryOutcome.ok || activeEngine == GuestEngine.Proot) {
            primaryOutcome
        } else if (paths.prootBinary().exists() && paths.prootLoader().exists()) {
            // Selected engine failed self-check (e.g. OEM seccomp restriction or revoked root):
            // verify the built-in Proot safety net so boot never bricks the device.
            val fallbackOutcome = runProbeOnce(GuestEngine.Proot, marker, storage)
            if (fallbackOutcome.ok) {
                fallbackOutcome.copy(
                    detail = "${activeEngine.name.lowercase()} 自检未通过，已验证 proot 应急回退可用",
                )
            } else {
                fallbackOutcome
            }
        } else {
            primaryOutcome
        }
        if (outcome.ok && !checkKey.isNullOrEmpty()) {
            writeStampAtomically(paths.selfCheckStamp(), checkKey + "\n")
        }
        outcome
    }

    private fun resolveSelfCheckEngine(preferred: GuestEngine): GuestEngine = when (preferred) {
        GuestEngine.Proot -> GuestEngine.Proot
        GuestEngine.Tawcroot ->
            if (paths.missingTawcrootComponents().isEmpty()) GuestEngine.Tawcroot else GuestEngine.Proot
        GuestEngine.Proroot ->
            if (paths.missingProrootComponents().isEmpty()) GuestEngine.Proroot else GuestEngine.Proot
        GuestEngine.Chroot ->
            if (ChrootCommand.isRootAvailable()) GuestEngine.Chroot else GuestEngine.Proot
    }

    private fun runProbeOnce(engine: GuestEngine, marker: String, storage: File?): Outcome {
        val engineLabel = engine.name.lowercase()
        val argv = GuestCommandLine.build(
            paths = paths,
            engine = engine,
            guestCommand = "echo $marker",
            cwd = "/",
            storage = storage,
        )
        val env = GuestCommandLine.environment(paths, engine)
        val hostDir = GuestCommandLine.hostCwd(paths, engine)

        return runCatching {
            val process = ProcessBuilder(argv)
                .directory(hostDir)
                // stderr merged, and **wait before reading**. Both halves matter and both
                // were wrong here before: reading stdout to EOF first, then stderr, then
                // waiting means a guest that writes more than a pipe buffer to stderr
                // (64 KiB) blocks in `write` with stdout never closing — the parent sits
                // in the first `readText()` for ever and the wait below is never even
                // reached. A guest that produces nothing at all hangs there too, and
                // "proot 挂住" is one of the states this check exists to *report*
                // (`Status.ProotFailed`) rather than to spin on. The two paths below are
                // therefore **different on purpose**: the normal one reads to EOF, which
                // is safe because the guest has exited, and the timeout one takes only
                // what is already buffered, without ever waiting for a writer to close
                // (`drainAvailable`).
                .redirectErrorStream(true)
                .also { it.environment().putAll(env) }
                .start()

            val finished = process.waitFor(60, TimeUnit.SECONDS)
            if (!finished) {
                // **Drain before killing, and never wait for end-of-file.** `readText()`
                // on a process pipe blocks until every writer is gone, so on this path —
                // a proot that has already ignored the whole 60 s budget — it was the
                // *read* that had no bound, not the wait above it, and the
                // `destroyForcibly()` on the next line was never reached. Killing first is
                // not enough either: it stops new writes without closing a pipe a
                // surviving descendant still holds, and on this platform it closes the
                // stream outright, which loses the diagnosis instead. [drainAvailable]
                // asks only for bytes the kernel already has.
                val text = drainProcessAvailable(process.inputStream, MAX_TIMEOUT_DIAGNOSTIC_CHARS, TIMEOUT_DRAIN_MS)
                process.destroyForcibly()
                // Already closed by the kill on the platform measured here (reading it
                // afterwards answers `Stream closed`); closing it again is what keeps a
                // timeout from leaking a descriptor where the kill does not.
                runCatching { process.inputStream.close() }
                runCatching { process.outputStream.close() }
                return@runCatching Outcome(
                    Status.ProotFailed,
                    "$engineLabel 启动后 60 秒没有返回——通常是内核策略限制或 loader 无法执行",
                    stderr = text.take(2000),
                )
            }
            // Finished, so every writer is gone and this read cannot block. Byte-for-byte
            // the read this function has always done on its normal path.
            val text = process.inputStream.bufferedReader().use { it.readText() }

            // One stream, so both fields carry the same text. That is the price of not
            // being able to deadlock, and it costs nothing here: this check only looks
            // for one marker and for the exec-denial markers, and the diagnostic report
            // prints what it got.
            val stdout = text
            val stderr = text
            when {
                stdout.contains(marker) -> Outcome(
                    Status.Ok,
                    "运行时可用（$engineLabel 已执行 guest 并返回）",
                    exitCode = process.exitValue(),
                    stdout = stdout.trim(),
                    stderr = stderr.take(2000),
                )

                // proot ran, but the guest binary did not. Distinguish the two
                // causes we can recognise from the message.
                looksLikeExecDenial(stderr) -> Outcome(
                    Status.GuestExecDenied,
                    "proot 启动了，但无法执行 rootfs 内的可执行文件（Android 10+ 的 W^X 限制）。" +
                        "这个 targetSdk 无法承载运行时——需要 targetSdk 28 的构建，或确认 " +
                        "PROOT_LOADER 指向了 nativeLibraryDir。",
                    exitCode = process.exitValue(),
                    stdout = stdout.take(2000),
                    stderr = stderr.take(2000),
                )

                else -> Outcome(
                    Status.ProotFailed,
                    "$engineLabel 返回了非预期结果（exit ${process.exitValue()}）",
                    exitCode = process.exitValue(),
                    stdout = stdout.take(2000),
                    stderr = stderr.take(2000),
                )
            }
        }.getOrElse { error ->
            Outcome(
                Status.ProotFailed,
                "无法启动 $engineLabel：${error::class.java.simpleName}: ${error.message}",
            )
        }
    }

    /**
     * Key `.selfcheck` by active engine + `ubuntu-base` digest + engine binary metadata,
     * falling back to `revision`. Upgrading only `pi-engine.tgz` or `rg`/`fd` therefore does
     * not pay 0.3–3 s to re-verify container execution.
     */
    private fun selfCheckKey(revision: String?, engine: GuestEngine): String? {
        val ubuntuDigest = runCatching {
            File(paths.payloadStateDir(), "ubuntu-base.digest").takeIf { it.isFile }?.readText()?.trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (ubuntuDigest == null) return revision?.let { "${engine.name}:$it" }
        val binMeta = when (engine) {
            GuestEngine.Proot -> {
                val proot = paths.prootBinary()
                val loader = paths.prootLoader()
                "${proot.length()}:${proot.lastModified()}:${loader.length()}:${loader.lastModified()}"
            }
            GuestEngine.Tawcroot -> {
                val bin = paths.tawcrootBinary()
                "${bin.length()}:${bin.lastModified()}"
            }
            GuestEngine.Proroot -> {
                val bin = paths.prorootLauncher()
                "${bin.length()}:${bin.lastModified()}"
            }
            GuestEngine.Chroot -> {
                val caps = ChrootCommand.detectCapabilities()
                if (caps.ready) "root:${caps.chrootBinary}:${if (caps.supportsUnshareMount) "ns1" else "ns0"}" else ""
            }
        }
        return "v3:${engine.name}:$ubuntuDigest:$binMeta"
    }

    /** Has a probe already passed at this key? */
    private fun passedAtKey(key: String): Boolean = runCatching {
        val stamp = paths.selfCheckStamp()
        if (!stamp.isFile) return@runCatching false
        stamp.readText().trim() == key
    }.getOrDefault(false)

    private fun looksLikeExecDenial(stderr: String): Boolean {
        val markers = listOf(
            "Permission denied",
            "EACCES",
            "cannot execute",
            "Exec format error",
            "No such file or directory",
        )
        return markers.any { stderr.contains(it, ignoreCase = true) }
    }

    /**
     * One outcome as the text a boot failure shows: a `✓`/`·`/`✗` marker, the
     * sentence that names the cause, and up to 12 lines of what the probe wrote.
     *
     * The caller is `PiEngineHost.bootLocked`, which puts it in `Boot.Failed.detail`
     * (the body of the boot failure card, under the headline). It is a method rather
     * than a `String` field on [Outcome] because the marker depends on the *status*
     * and the stderr tail is trimmed here — and it exists at all so the three
     * causes that are easy to confuse (proot would not start / the guest binary was
     * refused / the runtime is not unpacked) read differently on screen instead of
     * all arriving as "proot 返回了非预期结果".
     */
    fun summarize(result: Outcome): String = buildString {
        append(
            when (result.status) {
                Status.Ok -> "✓ "
                Status.NotProvisioned -> "· "
                else -> "✗ "
            },
        )
        append(result.detail)
        if (result.stderr.isNotBlank()) {
            append("\n\n")
            append(result.stderr.lineSequence().take(12).joinToString("\n"))
        }
    }

    private companion object {
        /**
         * How long the timeout branch keeps collecting what the guest already wrote.
         *
         * The guest has been silent for 60 s by then and its output, if any, is sitting in
         * the pipe buffer; this bounds how much longer a boot failure takes to report.
         */
        const val TIMEOUT_DRAIN_MS: Long = 500L

        /** Poll interval of [drainAvailable]; the drain is not on any successful path. */
        const val TIMEOUT_DRAIN_POLL_MS: Long = 25L

        /**
         * Ceiling on the drained text. The value that reaches the screen and the report is
         * cut to 2000 characters (and to 12 lines by [summarize]); this only stops a guest
         * that streams megabytes from growing the heap on the way there.
         */
        const val MAX_TIMEOUT_DIAGNOSTIC_CHARS: Int = 64 * 1024
    }
}

/**
 * Non-blocking bounded drain of bytes already buffered in a process stdout/stderr stream.
 * Safe to call on timeout before `destroyForcibly()` — unlike `readText()`, never hangs forever
 * if a surviving grandchild keeps the pipe write-end open.
 */
internal fun drainProcessAvailable(
    stream: InputStream,
    maxBytes: Int = 64 * 1024,
    waitMs: Long = 500L,
): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    val deadline = System.nanoTime() + waitMs * 1_000_000L
    while (bytes.size() < maxBytes) {
        val ready = try {
            stream.available()
        } catch (_: IOException) {
            break
        }
        if (ready <= 0) {
            if (System.nanoTime() >= deadline) break
            runCatching { Thread.sleep(25L) }
            continue
        }
        val want = minOf(ready, buffer.size, maxBytes - bytes.size())
        val read = try {
            stream.read(buffer, 0, want)
        } catch (_: IOException) {
            break
        }
        if (read < 0) break
        bytes.write(buffer, 0, read)
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}
