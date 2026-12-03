package app.pi.runtime

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Native Linux `chroot(2)` container command builder (4th runtime engine, Root-only).
 *
 * ## Security & Mount Safety Design
 *
 * Unlike `proot` / `proroot` / `tawcroot`, real `chroot(2)` performs zero userspace syscall
 * translation or `ptrace`/`SIGSYS` interception. It strictly requires UID 0 (`CAP_SYS_CHROOT`
 * and `CAP_SYS_ADMIN` via `su` from Magisk / KernelSU / APatch).
 *
 * The primary hazard of naive chroot scripts on Android is leaving global bind mounts
 * (`/dev`, `/proc`, `/sys`, `/sdcard`) attached underneath `<files>/pi/runtime/rootfs`:
 * if an app wipe or uninstall later runs `rm -rf rootfs`, it would walk across the live
 * bind mount and destroy `/sdcard` or fail mid-delete.
 *
 * Two independent layers prevent that here:
 *
 *  1. **Private Linux mount namespace (`unshare -m`)**: whenever `su` provides `unshare -m`
 *     (standard in Magisk/KernelSU busybox and toybox on modern Android kernels), every
 *     virtual-FS and storage bind mount lives strictly inside that process's private mount
 *     namespace (`mount --make-rprivate /`) and is torn down automatically by the kernel the
 *     instant the process exits. Zero global mounts are ever left behind.
 *  2. **Explicit active-mount guard + [unmountAll]**: if a device's `su` environment lacks
 *     `unshare -m`, mounts are created idempotently (checked via `/proc/mounts`), tracked by
 *     [hasActiveMounts], cleaned up by [unmountAll] when switching away from Chroot, and
 *     **hard-blocked** inside `RuntimeProvisioner.wipe()` so `wipe()` refuses to delete the
 *     rootfs if any mountpoint remains active under it.
 *
 * Android-free (`java.io.File` only) so pure JVM tests pin argv quoting, mount scripts, and
 * `/proc/mounts` parsing without needing a rooted phone.
 */
object ChrootCommand {

    const val ROOT_PROBE_TIMEOUT_MS: Long = 3_000L

    /** Standard host paths where `su` binaries live on Magisk / KernelSU / APatch / LineageOS. */
    private val KNOWN_SU_PATHS: List<String> = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/data/adb/magisk/su",
    )

    /** Capabilities discovered by probing `su` once per check cycle. */
    data class RootCapabilities(
        val hasRoot: Boolean,
        val chrootBinary: String?,
        val supportsUnshareMount: Boolean,
        val detail: String,
    ) {
        val ready: Boolean get() = hasRoot && !chrootBinary.isNullOrEmpty()
    }

    @Volatile
    private var cachedRootCapabilities: RootCapabilities? = null

    /** Drop cached root capabilities so the next probe re-checks `su` live. */
    fun invalidateRootCache() {
        cachedRootCapabilities = null
    }

    /** Fast check for whether `su` is available and grants UID 0 + `chroot`. Cached in-process. */
    fun detectCapabilities(forceRefresh: Boolean = false): RootCapabilities {
        if (!forceRefresh) {
            cachedRootCapabilities?.let { return it }
        }
        val probed = probeRootCapabilities()
        cachedRootCapabilities = probed
        return probed
    }

    fun isRootAvailable(forceRefresh: Boolean = false): Boolean =
        detectCapabilities(forceRefresh).ready

    /**
     * Interactive or shell guest invocation (`su -c <script>` ending in `chroot <rootfs> ... /bin/bash -c ...`).
     */
    fun build(
        paths: PiPaths,
        guestCommand: String,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
    ): List<String> {
        val env = environment(paths, extraEnv)
        val guestArgv = listOf("/bin/bash", "-c", guestCommand)
        val script = buildChrootScript(
            rootfs = paths.rootfs,
            shm = paths.shm,
            storage = storage,
            extraBinds = extraBinds,
            cwd = cwd,
            env = env,
            guestArgv = guestArgv,
        )
        return listOf("su", "-c", script)
    }

    /**
     * Direct exec invocation without spawning `/bin/bash -c` inside the guest.
     * Uses GNU coreutils `/usr/bin/env -i -C <cwd>` inside the chroot to set a clean
     * guest environment and working directory before directly exec'ing [guestArgv].
     */
    fun buildDirect(
        paths: PiPaths,
        guestArgv: List<String>,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
    ): List<String> {
        require(guestArgv.isNotEmpty()) { "guestArgv must not be empty" }
        val env = environment(paths, extraEnv)
        val script = buildChrootScript(
            rootfs = paths.rootfs,
            shm = paths.shm,
            storage = storage,
            extraBinds = extraBinds,
            cwd = cwd,
            env = env,
            guestArgv = guestArgv,
        )
        return listOf("su", "-c", script)
    }

    /**
     * Guest environment passed into chroot via `/usr/bin/env -i`.
     * Pure [GuestRecipe.environment] + caller extras — never mixes proot/proroot/host Android vars.
     */
    fun environment(paths: PiPaths, extra: Map<String, String> = emptyMap()): Map<String, String> =
        buildMap {
            putAll(GuestRecipe.environment(paths))
            putAll(extra)
        }

    /**
     * Parse `/proc/mounts` (or a test fixture) and return all mount targets living inside
     * [rootfs], sorted deepest-path-first so callers can unmount children before parents.
     */
    fun activeMountsUnder(
        rootfs: File,
        procMountsFile: File = File("/proc/mounts"),
    ): List<String> {
        val canonicalRoot = runCatching { rootfs.canonicalPath }.getOrDefault(rootfs.absolutePath)
            .trimEnd('/')
        if (canonicalRoot.isEmpty()) return emptyList()
        val prefix = "$canonicalRoot/"
        val lines = runCatching {
            if (procMountsFile.isFile) procMountsFile.readLines() else emptyList()
        }.getOrDefault(emptyList())
        return parseActiveMounts(lines, canonicalRoot, prefix)
    }

    /** Pure parser for `/proc/mounts` lines (unit-testable without host `/proc`). */
    internal fun parseActiveMounts(
        mountLines: List<String>,
        canonicalRoot: String,
        prefix: String = "${canonicalRoot.trimEnd('/')}/",
    ): List<String> {
        val matched = linkedSetOf<String>()
        for (line in mountLines) {
            if (line.isBlank()) continue
            val parts = line.split(' ')
            if (parts.size < 2) continue
            val mountPoint = unescapeProcMountPath(parts[1])
            if (mountPoint == canonicalRoot || mountPoint.startsWith(prefix)) {
                matched += mountPoint
            }
        }
        return matched.sortedByDescending { it.length }
    }

    fun hasActiveMounts(
        paths: PiPaths,
        procMountsFile: File = File("/proc/mounts"),
    ): Boolean = activeMountsUnder(paths.rootfs, procMountsFile).isNotEmpty()

    /**
     * Unmount every active mountpoint underneath [paths.rootfs] in deepest-first order.
     * Returns `true` when zero active mounts remain afterwards.
     */
    fun unmountAll(paths: PiPaths): Boolean {
        val mounts = activeMountsUnder(paths.rootfs)
        if (mounts.isEmpty()) return true
        val script = buildString {
            for (target in mounts) {
                val q = shellQuote(target)
                append("umount ").append(q).append(" 2>/dev/null || umount -l ").append(q).append(" 2>/dev/null || true\n")
            }
        }
        runCatching {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(5, TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
        }
        return !hasActiveMounts(paths)
    }

    /**
     * Compose the root shell script that prepares mounts (inside `unshare -m` when supported)
     * and execs `chroot <rootfs> /usr/bin/env -i -C <cwd> ... <guestArgv...>`.
     */
    internal fun buildChrootScript(
        rootfs: File,
        shm: File,
        storage: File?,
        extraBinds: List<Pair<String, String>>,
        cwd: String,
        env: Map<String, String>,
        guestArgv: List<String>,
    ): String {
        val rootPath = runCatching { rootfs.canonicalPath }.getOrDefault(rootfs.absolutePath)
        val inner = buildString {
            append("set -e\n")
            append("ROOT=").append(shellQuote(rootPath)).append('\n')
            // Locate chroot binary across stock Android, toybox, and Magisk/KSU busybox.
            append(
                "CHROOT=\"\"\n" +
                    "for cand in /system/bin/chroot /sbin/chroot /data/adb/magisk/busybox /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox; do\n" +
                    "  if [ -x \"\$cand\" ]; then\n" +
                    "    case \"\$cand\" in\n" +
                    "      *busybox) CHROOT=\"\$cand chroot\" ;;\n" +
                    "      *) CHROOT=\"\$cand\" ;;\n" +
                    "    esac\n" +
                    "    break\n" +
                    "  fi\n" +
                    "done\n" +
                    "if [ -z \"\$CHROOT\" ]; then\n" +
                    "  if command -v chroot >/dev/null 2>&1; then CHROOT=\"chroot\"\n" +
                    "  elif command -v toybox >/dev/null 2>&1; then CHROOT=\"toybox chroot\"\n" +
                    "  elif command -v busybox >/dev/null 2>&1; then CHROOT=\"busybox chroot\"\n" +
                    "  else echo 'pi-chroot: chroot binary not found' >&2; exit 127; fi\n" +
                    "fi\n",
            )
            // Idempotent mount helper: checks /proc/mounts before mounting to avoid duplicate stacks.
            append(
                "is_mounted() {\n" +
                    "  grep -qsF \" \$1 \" /proc/mounts 2>/dev/null\n" +
                    "}\n" +
                    "bind_dir() {\n" +
                    "  src=\"\$1\"; dst=\"\$ROOT\$2\"\n" +
                    "  [ -e \"\$src\" ] || return 0\n" +
                    "  mkdir -p \"\$dst\" 2>/dev/null || true\n" +
                    "  is_mounted \"\$dst\" || mount --bind \"\$src\" \"\$dst\" 2>/dev/null || mount -o bind \"\$src\" \"\$dst\"\n" +
                    "}\n",
            )
            // Core virtual filesystems matching GuestRecipe.binds semantics.
            append("mkdir -p \"\$ROOT/proc\" \"\$ROOT/sys\" \"\$ROOT/dev\" \"\$ROOT/dev/pts\" \"\$ROOT/dev/shm\" \"\$ROOT/tmp\"\n")
            append("is_mounted \"\$ROOT/proc\" || mount -t proc proc \"\$ROOT/proc\" 2>/dev/null || mount --bind /proc \"\$ROOT/proc\"\n")
            append("is_mounted \"\$ROOT/sys\" || mount -t sysfs sysfs \"\$ROOT/sys\" 2>/dev/null || mount --bind /sys \"\$ROOT/sys\"\n")
            append("bind_dir /dev /dev\n")
            append("if [ -d /dev/pts ]; then bind_dir /dev/pts /dev/pts; else is_mounted \"\$ROOT/dev/pts\" || mount -t devpts devpts \"\$ROOT/dev/pts\" 2>/dev/null || true; fi\n")
            append("bind_dir ").append(shellQuote(shm.path)).append(" /dev/shm\n")
            append("bind_dir /system /system\n")
            append("bind_dir /apex /apex\n")
            if (storage != null) {
                val st = shellQuote(storage.path)
                append("bind_dir ").append(st).append(" /sdcard\n")
                append("bind_dir ").append(st).append(" /storage/emulated/0\n")
            }
            for ((hostPath, guestPath) in extraBinds) {
                if (hostPath.isNotBlank() && guestPath.startsWith("/")) {
                    append("bind_dir ").append(shellQuote(hostPath)).append(' ').append(shellQuote(guestPath)).append('\n')
                }
            }
            // Build `exec $CHROOT "$ROOT" /usr/bin/env -i -C <cwd> K=V ... <guestArgv...>`.
            append("unset LD_PRELOAD LD_LIBRARY_PATH CLASSPATH BOOTCLASSPATH ANDROID_DATA ANDROID_ROOT\n")
            append("exec \$CHROOT \"\$ROOT\" /usr/bin/env -i -C ").append(shellQuote(cwd))
            for ((k, v) in env) {
                append(' ').append(shellQuote("$k=$v"))
            }
            for (arg in guestArgv) {
                append(' ').append(shellQuote(arg))
            }
            append('\n')
        }

        // Prefer a private Linux mount namespace (`unshare -m`) so mounts automatically vanish
        // when the chroot process exits — zero risk of leaving live binds under rootfs.
        val privateInner = "mount --make-rprivate / 2>/dev/null || true\n$inner"
        return buildString {
            append("if command -v unshare >/dev/null 2>&1 && unshare -m /system/bin/sh -c true >/dev/null 2>&1; then\n")
            append("  exec unshare -m /system/bin/sh -c ").append(shellQuote(privateInner)).append('\n')
            append("else\n")
            append(inner)
            append("fi")
        }
    }

    /** Single-quote a string safely for POSIX `/system/bin/sh`. */
    internal fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /** Decode octal escapes in `/proc/mounts` (e.g. `\040` for space). */
    private fun unescapeProcMountPath(raw: String): String =
        raw.replace("\\040", " ")
            .replace("\\011", "\t")
            .replace("\\012", "\n")
            .replace("\\134", "\\")

    private fun probeRootCapabilities(): RootCapabilities {
        val suExists = KNOWN_SU_PATHS.any { File(it).exists() } ||
            System.getenv("PATH")?.split(':')?.any { dir -> dir.isNotBlank() && File(dir, "su").exists() } == true
        if (!suExists) {
            return RootCapabilities(
                hasRoot = false,
                chrootBinary = null,
                supportsUnshareMount = false,
                detail = "未检测到 su 二进制（设备未 Root）",
            )
        }
        val probeScript = """
            echo "UID=$(id -u 2>/dev/null || echo unknown)"
            CHROOT=""
            for cand in /system/bin/chroot /sbin/chroot /data/adb/magisk/busybox /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox; do
              if [ -x "${'$'}cand" ]; then CHROOT="${'$'}cand"; break; fi
            done
            if [ -z "${'$'}CHROOT" ]; then
              CHROOT="${'$'}(command -v chroot 2>/dev/null || command -v toybox 2>/dev/null || command -v busybox 2>/dev/null || true)"
            fi
            echo "CHROOT=${'$'}CHROOT"
            if command -v unshare >/dev/null 2>&1 && unshare -m /system/bin/sh -c true >/dev/null 2>&1; then
              echo "UNSHARE=1"
            else
              echo "UNSHARE=0"
            fi
        """.trimIndent()
        return runCatching {
            val proc = ProcessBuilder("su", "-c", probeScript)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(ROOT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.outputStream.close() }
                return RootCapabilities(
                    hasRoot = false,
                    chrootBinary = null,
                    supportsUnshareMount = false,
                    detail = "su 授权检测超时（可能未授予本应用 Root 权限）",
                )
            }
            val output = proc.inputStream.bufferedReader().use { it.readText() }
            runCatching { proc.outputStream.close() }
            val lines = output.lineSequence().map { it.trim() }.toList()
            val uid = lines.firstOrNull { it.startsWith("UID=") }?.removePrefix("UID=")
            val chrootBin = lines.firstOrNull { it.startsWith("CHROOT=") }?.removePrefix("CHROOT=")?.ifBlank { null }
            val unshare = lines.firstOrNull { it.startsWith("UNSHARE=") }?.removePrefix("UNSHARE=") == "1"
            val isRoot = uid == "0"
            val detail = when {
                !isRoot -> "su 未返回 UID 0（请检查 Magisk / KernelSU / APatch 授权）"
                chrootBin == null -> "已获取 Root，但系统缺少 chroot / toybox / busybox 可执行文件"
                unshare -> "Root 就绪（chroot=$chrootBin，支持 unshare -m 私有挂载命名空间）"
                else -> "Root 就绪（chroot=$chrootBin，使用幂等挂载 + 退出前安全卸载）"
            }
            RootCapabilities(
                hasRoot = isRoot,
                chrootBinary = chrootBin,
                supportsUnshareMount = unshare,
                detail = detail,
            )
        }.getOrElse { error ->
            RootCapabilities(
                hasRoot = false,
                chrootBinary = null,
                supportsUnshareMount = false,
                detail = "无法调用 su：${error::class.java.simpleName}: ${error.message}",
            )
        }
    }
}
