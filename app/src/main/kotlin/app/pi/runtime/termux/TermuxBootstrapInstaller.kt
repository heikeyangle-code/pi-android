package app.pi.runtime.termux

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Clean, atomic installer for the built-in Termux Second System (`<files>/tmx/`).
 *
 * ## Installation Pipeline
 *  1. Verify exact 16-byte relocation invariant (`com.termux/files` == `app.pi/files/tmx`).
 *  2. Stream-extract official Termux `bootstrap-aarch64.zip` into a clean `<files>/tmx/usr`
 *     directory (strict Zip-Slip guard; never touches `<files>/pi/` Debian rootfs!).
 *  3. Materialize Termux's `SYMLINKS.txt` entries (`target←linkPath`) while rewriting any
 *     embedded `com.termux/files` target to `app.pi/files/tmx`.
 *  4. Mark executables (`bin/`, `libexec/`, `lib/apt/methods/`, `lib/bash/`, `lib/git-core/`).
 *  5. Run [TermuxRelocation.relocateTree] across `$PREFIX` to patch ELF `DT_RUNPATH`/`.rodata`
 *     and text scripts in-place.
 *  6. Install the `apt` `DPkg::Pre-Install-Pkgs` hook so future `pkg install` commands
 *     automatically relocate newly downloaded `.deb` packages.
 *  7. Write atomic installation stamp `.termux-bootstrap-stamp`.
 */
object TermuxBootstrapInstaller {

    /** Official Termux bootstrap release URL (arm64-v8a). */
    const val DEFAULT_BOOTSTRAP_URL: String =
        "https://github.com/termux/termux-packages/releases/latest/download/bootstrap-aarch64.zip"

    const val VERIFY_MARKER: String = "pi-termux-ok"

    /** Directory prefixes inside `$PREFIX` whose regular files must be marked executable (`0755`). */
    private val EXECUTABLE_PREFIXES: List<String> = listOf(
        "bin/",
        "libexec/",
        "lib/apt/methods/",
        "lib/bash/",
        "lib/git-core/",
        "lib/gnupg/",
    )

    data class Progress(
        val phase: Phase,
        val fraction: Float,
        val detail: String,
    )

    enum class Phase {
        Extracting,
        Linking,
        Relocating,
        ConfiguringApt,
        Verifying,
        Done,
    }

    data class InstallResult(
        val filesExtracted: Int,
        val symlinksCreated: Int,
        val relocation: TermuxRelocation.Report,
        val sha256: String,
    )

    data class VerifyResult(
        val ok: Boolean,
        val detail: String,
        val exitCode: Int? = null,
    )

    /** True if the Termux second system has a valid installation stamp and shell binary. */
    fun isInstalled(paths: TermuxPaths): Boolean =
        paths.stampFile.isFile &&
            (File(paths.bin, "bash").exists() || File(paths.bin, "sh").exists())

    /**
     * Install the Termux second system from an official `bootstrap-aarch64.zip` [zipStream].
     *
     * Does NOT touch `<files>/pi/` (Debian rootfs or user workspaces). If [expectedSha256] is
     * provided and mismatches the stream digest, throws [IOException] and cleans up `<files>/tmx/usr`.
     */
    fun installFromZipStream(
        paths: TermuxPaths,
        zipStream: InputStream,
        expectedSha256: String? = null,
        onProgress: (Progress) -> Unit = {},
    ): InstallResult {
        paths.verifyRelocationInvariant()

        // Wipe only the volatile Termux prefix before fresh install; preserve Termux $HOME if present.
        if (paths.prefix.exists()) {
            paths.prefix.deleteRecursively()
        }
        paths.stampFile.delete()
        paths.prepareSkeleton()

        val canonicalPrefix = paths.prefix.canonicalFile
        val digest = MessageDigest.getInstance("SHA-256")
        val hashingStream = object : InputStream() {
            override fun read(): Int {
                val b = zipStream.read()
                if (b >= 0) digest.update(b.toByte())
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = zipStream.read(b, off, len)
                if (n > 0) digest.update(b, off, n)
                return n
            }

            override fun close() = zipStream.close()
        }

        val pendingSymlinks = mutableListOf<Pair<String, String>>()
        var filesExtracted = 0
        val buffer = ByteArray(32 * 1024)

        onProgress(Progress(Phase.Extracting, 0.1f, "Extracting Termux bootstrap…"))
        ZipInputStream(hashingStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.trimStart('/')
                if (name.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                if (name == "SYMLINKS.txt") {
                    val text = zis.readBytes().toString(Charsets.UTF_8)
                    for (line in text.lineSequence()) {
                        if (line.isBlank()) continue
                        val parts = line.split("←")
                        if (parts.size == 2) {
                            pendingSymlinks += parts[0] to parts[1]
                        }
                    }
                    zis.closeEntry()
                    continue
                }

                val outFile = File(canonicalPrefix, name)
                val outCanonical = outFile.canonicalFile
                // Zip-Slip guard: refuse any path escaping `<files>/tmx/usr`.
                if (outCanonical != canonicalPrefix &&
                    !outCanonical.path.startsWith(canonicalPrefix.path + File.separator)
                ) {
                    throw IOException("Refused zip entry escaping Termux prefix: $name")
                }

                if (entry.isDirectory) {
                    outCanonical.mkdirs()
                } else {
                    outCanonical.parentFile?.mkdirs()
                    FileOutputStream(outCanonical).use { fos ->
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            fos.write(buffer, 0, read)
                        }
                    }
                    if (shouldMarkExecutable(name)) {
                        outCanonical.setExecutable(true, false)
                    }
                    filesExtracted++
                }
                zis.closeEntry()
            }
        }

        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!expectedSha256.isNullOrBlank() && !actualSha256.equals(expectedSha256.trim(), ignoreCase = true)) {
            paths.prefix.deleteRecursively()
            throw IOException("Termux bootstrap SHA-256 mismatch: expected $expectedSha256, got $actualSha256")
        }

        onProgress(Progress(Phase.Linking, 0.55f, "Creating Termux symlinks…"))
        val targetMarker = paths.targetMarker()
        var symlinksCreated = 0
        for ((rawTarget, rawLink) in pendingSymlinks) {
            val cleanLink = rawLink.trimStart('/').removePrefix("./")
            if (cleanLink.isEmpty() || cleanLink.contains("..")) continue
            val linkFile = File(canonicalPrefix, cleanLink)
            val linkParent = linkFile.parentFile?.canonicalFile ?: continue
            if (linkParent != canonicalPrefix &&
                !linkParent.path.startsWith(canonicalPrefix.path + File.separator)
            ) {
                throw IOException("Refused symlink escaping Termux prefix: $rawLink")
            }
            linkParent.mkdirs()
            val linkPath = linkFile.toPath()
            if (Files.exists(linkPath) || Files.isSymbolicLink(linkPath)) {
                Files.delete(linkPath)
            }
            val relocatedTarget = rawTarget.replace(TermuxPaths.ORIGINAL_MARKER, targetMarker)
            Files.createSymbolicLink(linkPath, Paths.get(relocatedTarget))
            symlinksCreated++
        }

        onProgress(Progress(Phase.Relocating, 0.72f, "Relocating Termux ELF prefixes…"))
        val relocation = TermuxRelocation.relocateTree(
            rootDir = paths.prefix,
            targetMarker = targetMarker,
        )

        onProgress(Progress(Phase.ConfiguringApt, 0.90f, "Installing apt auto-relocation hook…"))
        TermuxRelocation.installAptRelocationHook(paths)

        paths.tmp.mkdirs()
        paths.home.mkdirs()
        val stampContent = "v1:$actualSha256:$targetMarker\n"
        val tmpStamp = File(paths.root, ".termux-bootstrap-stamp.tmp")
        tmpStamp.writeText(stampContent)
        if (!tmpStamp.renameTo(paths.stampFile)) {
            paths.stampFile.writeText(stampContent)
            tmpStamp.delete()
        }

        onProgress(Progress(Phase.Done, 1.0f, "Termux second system ready"))
        return InstallResult(
            filesExtracted = filesExtracted,
            symlinksCreated = symlinksCreated,
            relocation = relocation,
            sha256 = actualSha256,
        )
    }

    /**
     * Run a real end-to-end execution check inside the installed Termux system.
     */
    fun verify(paths: TermuxPaths, timeoutMs: Long = 10_000L): VerifyResult {
        if (!isInstalled(paths)) {
            return VerifyResult(ok = false, detail = "内置 Termux 尚未安装")
        }
        return runCatching {
            val argv = TermuxEnvironment.buildShellCommand(paths, "echo $VERIFY_MARKER")
            val builder = TermuxEnvironment.configureProcessBuilder(
                ProcessBuilder(argv).redirectErrorStream(true),
                paths,
            )
            val proc = builder.start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.outputStream.close() }
                return VerifyResult(ok = false, detail = "Termux 自检超时（${timeoutMs / 1000} 秒）")
            }
            val code = proc.exitValue()
            val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            runCatching { proc.outputStream.close() }
            if (code == 0 && VERIFY_MARKER in out) {
                VerifyResult(ok = true, detail = "Termux 第二系统可用（原生执行通过）", exitCode = code)
            } else {
                VerifyResult(
                    ok = false,
                    detail = "Termux 自检未通过（exit $code）：${out.take(200)}",
                    exitCode = code,
                )
            }
        }.getOrElse { error ->
            VerifyResult(
                ok = false,
                detail = "无法启动 Termux Shell：${error::class.java.simpleName}: ${error.message}",
            )
        }
    }

    /**
     * Uninstall ONLY the Termux second system (`<files>/tmx`).
     * Never touches Debian `<files>/pi/` rootfs, sessions, or workspaces.
     */
    fun uninstall(paths: TermuxPaths, keepHome: Boolean = false): Boolean {
        return if (keepHome) {
            paths.stampFile.delete()
            if (paths.prefix.exists()) paths.prefix.deleteRecursively() else true
        } else {
            if (paths.root.exists()) paths.root.deleteRecursively() else true
        }
    }

    private fun shouldMarkExecutable(entryName: String): Boolean =
        EXECUTABLE_PREFIXES.any { entryName.startsWith(it) } || entryName.endsWith(".sh")
}
