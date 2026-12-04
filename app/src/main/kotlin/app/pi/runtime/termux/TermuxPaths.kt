package app.pi.runtime.termux

import java.io.File

/**
 * Isolated directory layout for the built-in Termux Second System (`<files>/tmx/`).
 *
 * ## Why `<files>/tmx` is mathematically special for `app.pi`
 *
 * Official Termux bootstrap archives and `.deb` packages embed the hardcoded prefix
 * `/data/data/com.termux/files/usr` inside ELF `.rodata`, `DT_RUNPATH`, shebangs,
 * `dpkg` admin paths, and `apt` configuration.
 *
 * Exact byte-length identity:
 *   - `"com.termux/files"` -> **16 ASCII bytes**
 *   - `"app.pi/files/tmx"` -> **16 ASCII bytes**
 *
 * Consequently:
 *   - `/data/data/com.termux/files/usr`  (31 bytes) == `/data/data/app.pi/files/tmx/usr`  (31 bytes)
 *   - `/data/data/com.termux/files/home` (32 bytes) == `/data/data/app.pi/files/tmx/home` (32 bytes)
 *   - `/data/user/0/com.termux/files/usr` (33 bytes) == `/data/user/0/app.pi/files/tmx/usr` (33 bytes)
 *
 * Every ELF binary, shared library, and script in upstream Termux can therefore be relocated
 * in-place byte-for-byte without shifting a single ELF section offset AND without touching
 * `app.pi`'s `applicationId` or colliding with Ubuntu's `<files>/pi/` directory tree.
 */
data class TermuxPaths(
    /** Android `context.filesDir` (e.g. `/data/data/app.pi/files` or `/data/user/0/app.pi/files`). */
    val filesDir: File,
    /** Application package name (default `app.pi`). */
    val packageName: String = DEFAULT_PACKAGE_NAME,
) {
    /** Root of the completely isolated Termux system (`<files>/tmx`). */
    val root: File get() = File(filesDir, ROOT_DIR_NAME)

    /** Termux `$PREFIX` (`<files>/tmx/usr`). */
    val prefix: File get() = File(root, "usr")

    /** Termux `$HOME` (`<files>/tmx/home`). */
    val home: File get() = File(root, "home")

    /** Termux `$TMPDIR` (`<files>/tmx/usr/tmp`). */
    val tmp: File get() = File(prefix, "tmp")

    val bin: File get() = File(prefix, "bin")
    val lib: File get() = File(prefix, "lib")
    val etc: File get() = File(prefix, "etc")
    val tlsCertFile: File get() = File(etc, "tls/cert.pem")
    val aptSourcesList: File get() = File(etc, "apt/sources.list")
    val aptArchivesDir: File get() = File(prefix, "var/cache/apt/archives")

    /** Isolated Termux Pi user config & projects (`$HOME/.pi/agent` and `$HOME/projects`). */
    val piHomeDir: File get() = File(home, ".pi")
    val agentDir: File get() = File(piHomeDir, "agent")
    val projectsRoot: File get() = File(home, "projects")
    val bridgeFile: File get() = File(piHomeDir, "device-bridge.json")

    /** Native Termux Node.js binary (`$PREFIX/bin/node`). */
    val nodeBinary: File get() = File(bin, "node")

    /** Isolated Pi runtime directory inside Termux (`$PREFIX/opt/pi`), separate from Ubuntu `/opt/pi`. */
    val piOpt: File get() = File(prefix, "opt/pi")
    val sdkHostDir: File get() = File(piOpt, "sdk-host")
    val piEngineDir: File get() = File(piOpt, "node_modules/@earendil-works/pi-coding-agent")

    /** Atomic installation stamp written after bootstrap extraction + relocation succeeds. */
    val stampFile: File get() = File(root, ".termux-bootstrap-stamp")

    /** Atomic full-ready stamp written after bootstrap + Node/git/rg/fd + Pi SDK Host succeed. */
    val readyStampFile: File get() = File(root, ".termux-pi-ready-stamp")

    /** Apt pre-install hook & helper script for automatic relocation of future `pkg install` `.deb`s. */
    val aptConfDir: File get() = File(etc, "apt/apt.conf.d")
    val aptHookConf: File get() = File(aptConfDir, "99-pi-relocate")
    val debRelocateHelper: File get() = File(bin, "pi-relocate-deb")

    /** Canonical Termux-style prefix string using `/data/data/<pkg>/files/tmx/usr` when under `/data/`. */
    fun canonicalPrefixPath(): String = normalizeAndroidDataPath(prefix.path)

    /** Canonical Termux-style home string using `/data/data/<pkg>/files/tmx/home` when under `/data/`. */
    fun canonicalHomePath(): String = normalizeAndroidDataPath(home.path)

    /** Canonical Termux agent dir path (`/data/data/app.pi/files/tmx/home/.pi/agent`). */
    fun canonicalAgentDirPath(): String = "${canonicalHomePath()}/.pi/agent"

    /** Canonical Termux projects root path (`/data/data/app.pi/files/tmx/home/projects`). */
    fun canonicalProjectsRootPath(): String = "${canonicalHomePath()}/projects"

    /** Canonical Termux device-bridge token path (`/data/data/app.pi/files/tmx/home/.pi/device-bridge.json`). */
    fun canonicalBridgeFilePath(): String = "${canonicalHomePath()}/.pi/device-bridge.json"

    /** Canonical Termux Pi SDK package path. */
    fun canonicalPiDirPath(): String = "${canonicalPrefixPath()}/opt/pi/node_modules/@earendil-works/pi-coding-agent"

    /** Canonical Termux sdk-host bundle path. */
    fun canonicalSdkHostEntryPath(): String = "${canonicalPrefixPath()}/opt/pi/sdk-host/host.bundle.mjs"

    /** Canonical Termux node binary path. */
    fun canonicalNodePath(): String = "${canonicalPrefixPath()}/bin/node"

    /** Target 16-byte marker derived from [packageName] (e.g. `app.pi/files/tmx`). */
    fun targetMarker(): String = targetMarkerFor(packageName)

    /** Verify byte-length invariance before patching any ELF binary. */
    fun verifyRelocationInvariant() {
        val target = targetMarker()
        require(target.toByteArray(Charsets.US_ASCII).size == ORIGINAL_MARKER_BYTES.size) {
            "Termux in-place relocation requires exact ${ORIGINAL_MARKER_BYTES.size}-byte marker " +
                "(matching '$ORIGINAL_MARKER'), but package '$packageName' produced '$target' (${target.length} bytes)"
        }
    }

    /** Ensure minimal skeleton directories exist without disturbing Ubuntu `<files>/pi/`. */
    fun prepareSkeleton() {
        root.mkdirs()
        prefix.mkdirs()
        home.mkdirs()
        tmp.mkdirs()
        agentDir.mkdirs()
        projectsRoot.mkdirs()
    }

    companion object {
        const val DEFAULT_PACKAGE_NAME: String = "app.pi"
        const val ROOT_DIR_NAME: String = "tmx"
        const val ORIGINAL_MARKER: String = "com.termux/files"
        val ORIGINAL_MARKER_BYTES: ByteArray = ORIGINAL_MARKER.toByteArray(Charsets.US_ASCII)

        fun targetMarkerFor(packageName: String = DEFAULT_PACKAGE_NAME): String =
            "$packageName/files/$ROOT_DIR_NAME"

        /**
         * On Android multi-user `/data/user/0/<pkg>/...` is a bind mount of `/data/data/<pkg>/...`.
         * Termux binaries expect `/data/data/...` in `PREFIX`/`HOME` so relative path checks match
         * compiled-in constants identically.
         */
        internal fun normalizeAndroidDataPath(path: String): String =
            if (path.startsWith("/data/user/0/")) {
                "/data/data/" + path.removePrefix("/data/user/0/")
            } else {
                path
            }
    }
}
