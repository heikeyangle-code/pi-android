package app.pi.runtime.termux

import java.io.File
import java.util.TimeZone

/**
 * Isolated environment & native command builder for the built-in Termux Second System.
 *
 * ## Isolation Contract (Zero Cross-System Leakage)
 *
 * Processes launched in Termux run natively on Android Bionic (no `proot`, no `proroot`, no
 * `tawcroot`, no `chroot`, no Ubuntu glibc). This builder constructs a clean environment from
 * scratch — NEVER inheriting Ubuntu's `/opt/node`, `/usr/share/zoneinfo` (`TZDIR`),
 * `PROOT_*`, `PROROOT_*`, or `LD_LIBRARY_PATH` pointing at glibc libraries.
 */
object TermuxEnvironment {

    /** Keys explicitly stripped if a caller merges host/Ubuntu env into a Termux process. */
    val FORBIDDEN_UBUNTU_KEYS: Set<String> = setOf(
        "PROOT_TMP_DIR",
        "PROOT_LOADER",
        "PROOT_L2S_DIR",
        "PROOT_NO_SECCOMP",
        "PROROOT_TMP_DIR",
        "PROROOT_LIB_PATH",
        "PROROOT_LINKER_PATH",
        "PROROOT_STUB_LOADER",
        "PROROOT_VERBOSE",
        "TZDIR",
        "NODE_OPTIONS",
        "LD_PRELOAD",
    )

    /**
     * Build the clean Termux environment map for [paths].
     *
     * Relocated Termux binaries already carry `DT_RUNPATH=/data/data/app.pi/files/tmx/usr/lib`,
     * so host Android binaries keep working without `LD_LIBRARY_PATH` conflicts.
     */
    fun environment(
        paths: TermuxPaths,
        extra: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val prefix = paths.canonicalPrefixPath()
        val home = paths.canonicalHomePath()
        val tmp = "$prefix/tmp"
        val certFile = "$prefix/etc/tls/cert.pem"

        return buildMap {
            put("PREFIX", prefix)
            put("HOME", home)
            put("TMPDIR", tmp)
            put("PATH", "$prefix/bin:$prefix/bin/applets:/system/bin:/system/xbin")
            put("TERM", "xterm-256color")
            put("COLORTERM", "truecolor")
            put("LANG", "en_US.UTF-8")
            put("SHELL", "$prefix/bin/bash")
            put("TERMUX_VERSION", "pi-embedded-0.118")
            put("PI_GUEST_SYSTEM", "termux")
            put("SSL_CERT_FILE", certFile)
            put("CURL_CA_BUNDLE", certFile)
            put("GIT_SSL_CAINFO", certFile)
            put("APT_CONFIG", "$prefix/etc/apt/apt.conf")
            put("TZ", TimeZone.getDefault().id)
            for ((k, v) in extra) {
                if (k !in FORBIDDEN_UBUNTU_KEYS) {
                    put(k, v)
                }
            }
        }
    }

    /** Native shell command inside Termux (`$PREFIX/bin/bash -c <command>`). */
    fun buildShellCommand(
        paths: TermuxPaths,
        command: String,
    ): List<String> {
        val bash = File(paths.bin, "bash")
        val shell = if (bash.exists()) bash.path else File(paths.bin, "sh").path
        return listOf(shell, "-c", command)
    }

    /** Native interactive shell for the Termux terminal tab (`$PREFIX/bin/bash -i`). */
    fun buildInteractiveShell(paths: TermuxPaths): List<String> {
        val bash = File(paths.bin, "bash")
        return if (bash.exists()) {
            listOf(bash.path, "-i")
        } else {
            listOf(File(paths.bin, "sh").path)
        }
    }

    /** Native direct exec (e.g. `$PREFIX/bin/node $PREFIX/opt/pi/sdk-host/host.bundle.mjs ...`). */
    fun buildDirectCommand(guestArgv: List<String>): List<String> {
        require(guestArgv.isNotEmpty()) { "Termux direct argv must not be empty" }
        return guestArgv.toList()
    }

    /** Apply the isolated environment to a [ProcessBuilder], clearing inherited host/Ubuntu keys. */
    fun configureProcessBuilder(
        builder: ProcessBuilder,
        paths: TermuxPaths,
        cwd: File = paths.home,
        extraEnv: Map<String, String> = emptyMap(),
    ): ProcessBuilder {
        cwd.mkdirs()
        builder.directory(cwd)
        val env = builder.environment()
        env.clear()
        env.putAll(environment(paths, extraEnv))
        return builder
    }
}
