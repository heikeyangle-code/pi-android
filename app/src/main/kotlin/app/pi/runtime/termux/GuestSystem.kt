package app.pi.runtime.termux

/**
 * Top-level operating environment ("Dual-System" architecture).
 *
 * Unlike [app.pi.runtime.GuestEngine] (which selects *how* the Ubuntu 24.04 glibc rootfs
 * is launched: `tawcroot` / `proot` / `proroot` / `chroot`), [GuestSystem] selects *which*
 * userspace system runs inside Pi:
 *
 *  - [Ubuntu]: Bundled Ubuntu 24.04 (`ubuntu-base 24.04.3 arm64`, glibc) rootfs under
 *    `<files>/pi/runtime/rootfs`, executed through one of the four container engines ([app.pi.runtime.GuestEngine]).
 *  - [Termux]: Built-in Android-native (Bionic) Termux environment under `<files>/tmx/`
 *    (`usr/`, `home/`, `tmp/`), relocated byte-for-byte from `com.termux/files` to
 *    `app.pi/files/tmx` (exact 16-byte match!) and executed directly by the Android kernel
 *    with zero container translation overhead.
 *
 * The two systems are strictly isolated at the filesystem, environment variable, package
 * manager (Ubuntu `apt`/glibc vs Termux `pkg`/Bionic), user Pi data (`~/.pi/agent` & `~/projects`),
 * and runtime-engine boundaries, while seamlessly sharing the Android App native Device Bridge
 * (Media, Video Edit, GPU Shaders, Headless Browser, Shizuku) and `/sdcard`.
 */
enum class GuestSystem {
    Ubuntu,
    Termux,
    ;

    companion object {
        /** Parse persisted system name; maps legacy `"Linux"` back to [Ubuntu]. */
        fun fromStoredName(raw: String?): GuestSystem? {
            if (raw.isNullOrBlank()) return null
            if (raw.equals("Linux", ignoreCase = true)) return Ubuntu
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }
    }
}

/**
 * Result of checking whether the current APK build and device can execute native Termux binaries.
 */
data class TermuxCapability(
    val supported: Boolean,
    val reason: String? = null,
) {
    companion object {
        /**
         * Android 10+ (API 29+) enforces W^X (`untrusted_app` SELinux policy blocks `execve()`
         * on files stored inside app-private `files/`). Direct native execution of relocated
         * Termux binaries under `/data/data/app.pi/files/tmx/usr/bin` therefore requires the
         * `sideload28` build (`targetSdkVersion <= 28`), matching upstream Termux and AntiGeM.
         */
        const val MAX_NATIVE_EXEC_TARGET_SDK: Int = 28

        fun check(targetSdkVersion: Int, supportedAbis: Array<String>): TermuxCapability {
            val hasArm64 = supportedAbis.any { it == "arm64-v8a" }
            if (!hasArm64) {
                return TermuxCapability(
                    supported = false,
                    reason = "内置 Termux 仅支持 arm64-v8a 架构（当前 ABI：${supportedAbis.joinToString()}）",
                )
            }
            if (targetSdkVersion > MAX_NATIVE_EXEC_TARGET_SDK) {
                return TermuxCapability(
                    supported = false,
                    reason = "当前安装包为 targetSdk $targetSdkVersion（受 Android W^X 限制无法直接执行私有目录二进制）；" +
                        "请安装 sideload28（targetSdk 28）构建以启用内置 Termux 第二系统。",
                )
            }
            return TermuxCapability(supported = true, reason = null)
        }
    }
}
