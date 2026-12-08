package app.pi.bridge

import android.content.Context
import android.util.Base64
import app.pi.runtime.PiPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * Lifecycle owner of the device bridge.
 *
 * **The single call the app has to make is [start].** Everything else — minting the
 * token, publishing it where the guest can read it, installing the pi extension
 * that talks to it, binding the loopback socket — hangs off that.
 *
 * ### Where the token lives, and why in two places
 *
 * The extension runs *inside* the proot guest, so it needs a file it can open as
 * `/root/...`. Two guest paths can be that file:
 *
 *  - `/root/.pi/device-bridge.json` — a plain file inside the rootfs, which proot
 *    maps 1:1. Always present, and always the *current* token because the bridge
 *    rewrites it on every start.
 *  - `/root/.pi/agent/device-bridge.json` — the host-side agent dir. This one is
 *    bound by the engine (`PiEngineHost.kt:291`, `paths.agentDir to
 *    /root/.pi/agent`), so it is the same host file the app reads and writes.
 *
 * The second path used to be a *fallback* for the case where the engine did not
 * bind the agent dir; that case is gone, but both are still written because the
 * two are only guaranteed to coincide while the bind exists. If the bind is ever
 * dropped, the rootfs copy is the one that keeps working.
 *
 * The extension itself probes a documented list of paths (plus
 * `PI_ANDROID_BRIDGE_FILE`) instead of assuming one.
 *
 * The file is owner-readable only: 0600 inside app-private storage. It never
 * touches `/sdcard`, matching design §23.4.
 */
object DeviceBridgeController {

    /** JSON published for the guest extension. */
    private const val TOKEN_FILE_NAME = "device-bridge.json"

    /** Guest-visible location inside the rootfs. */
    const val GUEST_TOKEN_FILE = "/root/.pi/device-bridge.json"

    @Volatile
    private var server: DeviceBridgeHttpServer? = null

    @Volatile
    private var token: String? = null

    @Volatile
    private var auditLog: DeviceAuditLog? = null

    @Volatile
    private var lastReport = "未启动"

    /**
     * What the previous bridge session left half-done, read from the write-ahead
     * audit trail the moment a new one starts. Published on `/app/health`, so the
     * first tool call after a crash can report "上次执行中异常终止" instead of
     * silently starting from a clean slate.
     */
    @Volatile
    private var lastUnpaired: String? = null

    fun lastUnpairedReport(): String? = lastUnpaired

    fun store(context: Context): DeviceCapabilityStore = DeviceCapabilityStore.get(context)

    fun isRunning(): Boolean = server?.isRunning() == true

    /**
     * The live bearer token. Never logged, and **currently has no caller**: the
     * diagnostics card reports `tokenPresent` instead ([diagnostics]), on purpose —
     * showing the token on screen is how it ends up in a screenshot. Kept as the
     * one accessor a support flow would need, and labelled so nobody assumes the UI
     * already uses it.
     */
    fun currentToken(): String? = token

    fun auditLogPath(): String? = auditLog?.path

    /** Raw JSON lines, for `/app/audit` and the model. */
    fun auditTail(lines: Int): List<String> = auditLog?.tail(lines) ?: emptyList()

    /** One-line-per-request rendering for the diagnostics card. */
    fun auditPrettyTail(lines: Int): List<String> = auditLog?.prettyTail(lines) ?: emptyList()

    /**
     * Start (or restart) the bridge. Idempotent; calling it again mints a new token
     * and republishes it, which is also the recovery path after the rootfs has been
     * re-extracted underneath a running session.
     *
     * @return a short human-readable status, also used by the diagnostics screen.
     */
    @Synchronized
    fun start(context: Context): String {
        val appContext = context.applicationContext
        stop()

        val paths = PiPaths(
            filesDir = appContext.filesDir,
            nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
        )
        val store = DeviceCapabilityStore.get(appContext)
        val log = DeviceAuditLog(File(paths.home, "device-bridge-audit.log"))
        auditLog = log
        // Read the trail *before* this session writes into it: a `start` line with
        // no `result` is the fingerprint of a request that killed the process.
        lastUnpaired = log.lastUnpaired()

        // The shell's write boundary is the user's workspace; re-read it on every
        // start so a workspace change is picked up without a rebuild.
        DeviceWorkspace.refresh(appContext)

        val minted = mintToken()
        token = minted

        val skillPaths = publishMediaV2Assets(appContext, paths)
        publishTokenFile(appContext, paths, minted, skillPaths)

        val router = DeviceBridgeRouter(
            context = appContext,
            port = DeviceBridgeRouter.DEFAULT_PORT,
            tokenFileLabel = paths.layout().guestBridgeFile,
            auditLog = log,
        )
        val http = DeviceBridgeHttpServer(
            port = DeviceBridgeRouter.DEFAULT_PORT,
            token = minted,
            handler = { request -> router.route(request) },
            audit = { event -> log.record(event) },
        )
        return try {
            http.start()
            server = http
            lastReport = "已监听 127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT}"
            lastReport
        } catch (error: Exception) {
            lastReport = "启动失败：${error::class.java.simpleName}: ${error.message}"
            lastReport
        }
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        runCatching { MediaJobManager.cancelAllActive() }
        runCatching { HeadlessBrowserEngine.closeAllSessions() }
        runCatching { PiFrameProducer.trimMemory(aggressive = true) }
        lastReport = "已停止"
    }

    fun statusReport(): String = lastReport

    /** A snapshot for the diagnostics card: no token, only facts. */
    fun diagnostics(context: Context): JSONObject {
        val store = DeviceCapabilityStore.get(context)
        val activeTokenFile = PiPaths(
            filesDir = context.filesDir,
            nativeLibDir = File(context.applicationInfo.nativeLibraryDir),
        ).layout().guestBridgeFile
        return JSONObject().apply {
            put("running", isRunning())
            put("port", DeviceBridgeRouter.DEFAULT_PORT)
            put("status", lastReport)
            put("tokenFile", activeTokenFile)
            put("tokenPresent", token != null)
            put("auditLogPath", auditLog?.path ?: "")
            put("agslSupported", store.supportsAgsl())
            put("mediaReadGranted", store.hasMediaReadPermission())
            val caps = JSONArray()
            for (state in store.states()) {
                caps.put(
                    JSONObject()
                        .put("id", state.capability.id)
                        .put("enabled", state.enabled)
                        .put("sessionDisabled", !state.enabledForSession)
                        .put("usable", state.usable)
                        .put("reason", state.reason ?: JSONObject.NULL),
                )
            }
            put("capabilities", caps)
        }
    }

    /**
     * Re-publish `device-bridge.json` with the latest `usableCapabilities` snapshot while keeping
     * the active bearer token unchanged. Keeps `/reload` and new sessions in sync with UI toggles
     * at 0 HTTP cost without restarting the HTTP bridge.
     */
    @Synchronized
    fun refreshTokenSnapshot(context: Context) {
        val currentToken = token ?: return
        val appContext = context.applicationContext
        val paths = PiPaths(
            filesDir = appContext.filesDir,
            nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
        )
        val skillPaths = resolveGuestSkillPaths(paths)
        runCatching { publishTokenFile(appContext, paths, currentToken, skillPaths) }
    }

    // ------------------------------------------------------------- internals ----

    private fun mintToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /**
     * Publish the token JSON to every place the guest might look. Returns a short
     * description of what was written, for the status line.
     */
    private fun publishTokenFile(context: Context, paths: PiPaths, token: String, skillPaths: List<String> = emptyList()): String {
        val usableCaps = runCatching {
            DeviceCapabilityStore.get(context).states().filter { it.usable }.map { it.capability.id }
        }.getOrDefault(emptyList())
        val payload = JSONObject().apply {
            put("service", "pi-android-device-bridge")
            put("version", DeviceBridgeRouter.BRIDGE_VERSION)
            put("port", DeviceBridgeRouter.DEFAULT_PORT)
            put("token", token)
            put("packageName", context.packageName)
            put("createdAt", System.currentTimeMillis())
            put("usableCapabilities", JSONArray(usableCaps))
            put("endpoints", JSONArray(DeviceBridgeRouter.ENDPOINTS))
            if (skillPaths.isNotEmpty()) put("skillPaths", JSONArray(skillPaths))
        }.toString(2)

        val targets = buildList {
            add(File(paths.agentDir, TOKEN_FILE_NAME))
            for (sysLayout in paths.allLayouts()) {
                for (candidate in sysLayout.bridgeTokenFiles()) {
                    if (candidate !in this) add(candidate)
                }
            }
        }

        val written = mutableListOf<String>()
        for (target in targets) {
            if (app.pi.packages.PiConfigFiles.write(target, payload, mode600 = true)) {
                written.add(target.absolutePath)
            }
        }
        if (!targets.any { it.isFile }) {
            // Last resort: keep the token in process memory and say so, rather than
            // pretending the guest can read it.
            lastReport = "无法写入 token 文件（运行时尚未解包）"
        }
        return if (written.isEmpty()) "未写入" else written.joinToString(", ")
    }


    /**
     * Stages the dual-system zero-dependency `pimedia` CLI into both PRoot Ubuntu
     * (`/usr/local/bin/pimedia`) and native Termux (`$PREFIX/bin/pimedia`) plus `agentDir/bin`,
     * and extracts built-in HyperFrames + Android Media skills for `resources_discover`.
     */
    private val BUILTIN_SKILL_NAMES = listOf(
        "hyperframes",
        "hyperframes-registry",
        "media-audio-sfx",
        "slideshow",
        "reverse-any-video",
        "style-sampling",
        "android-media",
    )

    private const val MEDIA_V2_ASSETS_STAMP = "pi-media-v2-skills-20261208-v3"

    private fun publishMediaV2Assets(context: Context, paths: PiPaths): List<String> {
        val appContext = context.applicationContext
        val layout = paths.layout()
        val stampFile = File(layout.hostAgentDir, ".builtin-skills/.skills-stamp")
        val alreadyStaged = runCatching { stampFile.readText().trim() == MEDIA_V2_ASSETS_STAMP }.getOrDefault(false)
        if (!alreadyStaged) {
            // Stage asynchronously on a background daemon thread so DeviceBridgeController.start()
            // never blocks Pi cold startup on APK asset I/O.
            Thread({
                stageMediaV2AssetsSync(appContext, paths)
                runCatching { refreshTokenSnapshot(appContext) }
            }, "pi-media-v2-stage").apply {
                isDaemon = true
                start()
            }
        }
        return resolveGuestSkillPaths(paths)
    }

    private fun stageMediaV2AssetsSync(context: Context, paths: PiPaths) {
        // 1. Stage pimedia CLI
        runCatching {
            val cliBytes = context.assets.open("pi-media-v2/pimedia.mjs").use { it.readBytes() }
            val binTargets = buildList {
                add(File(paths.agentDir, "bin/pimedia"))
                if (paths.rootfs.isDirectory) add(File(paths.rootfs, "usr/local/bin/pimedia"))
                if (paths.termux.bin.isDirectory) add(File(paths.termux.bin, "pimedia"))
            }
            for (target in binTargets) {
                runCatching {
                    target.parentFile?.mkdirs()
                    target.writeBytes(cliBytes)
                    target.setExecutable(true, false)
                }
            }
        }
        // 2. Recursively stage all built-in skills into every layout's agentDir/.builtin-skills/
        val agentDirs = buildList {
            add(paths.agentDir)
            for (layout in paths.allLayouts()) {
                if (layout.hostAgentDir !in this && layout.hostAgentDir.parentFile?.isDirectory == true) {
                    add(layout.hostAgentDir)
                }
            }
        }
        for (dir in agentDirs) {
            runCatching {
                val targetRoot = File(dir, ".builtin-skills")
                val stampFile = File(targetRoot, ".skills-stamp")
                val currentStamp = runCatching { stampFile.readText().trim() }.getOrNull()
                if (currentStamp != MEDIA_V2_ASSETS_STAMP) {
                    extractAssetTree(context.assets, "pi-media-v2/skills", targetRoot)
                    targetRoot.mkdirs()
                    stampFile.writeText(MEDIA_V2_ASSETS_STAMP)
                }
            }
        }
    }

    /**
     * Return explicit SKILL.md paths (7 files) instead of the root `.builtin-skills/` directory
     * so Pi 1.8.0's ResourceLoader does not recursively crawl 125+ nested preset/SFX/reference
     * files through PRoot syscalls on every cold launch.
     */
    private fun resolveGuestSkillPaths(paths: PiPaths): List<String> {
        val layout = paths.layout()
        val hostRoot = File(layout.hostAgentDir, ".builtin-skills")
        val guestRoot = "${layout.guestAgentDir}/.builtin-skills"
        return BUILTIN_SKILL_NAMES.mapNotNull { name ->
            if (File(hostRoot, "$name/SKILL.md").isFile) "$guestRoot/$name/SKILL.md" else null
        }
    }

    private fun extractAssetTree(
        assets: android.content.res.AssetManager,
        assetPath: String,
        targetDir: File,
    ) {
        val children = runCatching { assets.list(assetPath) }.getOrNull().orEmpty()
        if (children.isEmpty()) {
            // Leaf file
            runCatching {
                targetDir.parentFile?.mkdirs()
                assets.open(assetPath).use { input ->
                    targetDir.outputStream().use { output -> input.copyTo(output) }
                }
            }
            return
        }
        targetDir.mkdirs()
        for (child in children) {
            extractAssetTree(assets, "$assetPath/$child", File(targetDir, child))
        }
    }

    internal fun buildVanillaCliPiScript(guestCli: String): String =
        "#!/bin/bash\nexec /opt/node/bin/node $guestCli \"\$@\"\n"
}
