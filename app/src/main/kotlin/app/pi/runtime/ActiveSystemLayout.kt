package app.pi.runtime

import android.content.Context
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxEnvironment
import app.pi.runtime.termux.TermuxPaths
import app.pi.runtime.termux.TermuxProvisioner
import app.pi.engine.PiEngineHost
import java.io.File

/**
 * Polymorphic layout and execution strategy for the active guest system.
 *
 * [PiPaths.layout] is the single factory that selects either [UbuntuSystemLayout]
 * or [TermuxSystemLayout]. Downstream callers (`PiPaths`, `AgentLayout`,
 * `DeviceBridgeController`, `PtyLauncher`, `GuestCommand`, `PiEngineHost`)
 * delegate through this interface instead of branching on [GuestSystem].
 */
sealed interface ActiveSystemLayout {
    val system: GuestSystem
    val paths: PiPaths

    val hostHome: File
    val hostAgentDir: File
    val hostProjectsRoot: File
    val hostBridgeFile: File
    val hostEngineDir: File

    val guestHome: String
    val guestAgentDir: String
    val guestProjectsRoot: String
    val guestBridgeFile: String
    val guestEngineCli: String
    val guestNode: String
    val guestPiDir: String
    val guestSdkHostEntry: String
    val guestNodeCompileCache: String

    fun hostToGuest(hostFile: File): String
    fun isRuntimeReady(): Boolean
    fun isEngineInstalled(): Boolean
    fun isStampCurrent(revision: String): Boolean
    fun bridgeTokenFiles(): List<File>

    fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan

    /**
     * Returns a direct native [NativeCommandPlan] when the active system executes
     * guest shell commands directly (Termux), or `null` when commands run inside
     * the Ubuntu container via [RuntimeSelection].
     */
    fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File? = null,
    ): NativeCommandPlan?

    data class NativeCommandPlan(
        val argv: List<String>,
        val builder: ProcessBuilder,
    )
}

internal class UbuntuSystemLayout(
    override val paths: PiPaths,
) : ActiveSystemLayout {
    override val system: GuestSystem = GuestSystem.Ubuntu

    override val hostHome: File get() = File(paths.rootfs, "root")
    override val hostAgentDir: File get() = paths.ubuntuAgentDir
    override val hostProjectsRoot: File get() = paths.ubuntuProjectsRoot
    override val hostBridgeFile: File get() = File(paths.rootfs, "root/.pi/device-bridge.json")
    override val hostEngineDir: File get() = File(paths.rootfs, "opt/pi/node_modules/@earendil-works/pi-coding-agent")

    override val guestHome: String = "/root"
    override val guestAgentDir: String = "/root/.pi/agent"
    override val guestProjectsRoot: String = GuestWorkspacePath.PROJECTS_ROOT_GUEST
    override val guestBridgeFile: String = "/root/.pi/device-bridge.json"
    override val guestEngineCli: String = "${PiEngineHost.ENGINE_GUEST_ROOT}/node_modules/${PiEngineHost.PI_PACKAGE}/dist/cli.js"
    override val guestNode: String = "/opt/node/bin/node"
    override val guestPiDir: String = "/opt/pi/node_modules/@earendil-works/pi-coding-agent"
    override val guestSdkHostEntry: String = "/opt/pi/sdk-host/host.bundle.mjs"
    override val guestNodeCompileCache: String = "/tmp/pi-node-compile-cache"

    override fun hostToGuest(hostFile: File): String =
        GuestWorkspacePath.hostToGuest(paths.rootfs, hostFile)

    override fun isRuntimeReady(): Boolean =
        paths.rootfs.isDirectory && paths.prootBinary().isFile && paths.prootLoader().isFile

    override fun isEngineInstalled(): Boolean =
        File(paths.rootfs, guestEngineCli.removePrefix("/")).isFile

    override fun isStampCurrent(revision: String): Boolean =
        paths.rootfs.isDirectory && paths.stampRevision() == revision

    override fun bridgeTokenFiles(): List<File> {
        if (!paths.rootfs.isDirectory) return emptyList()
        return listOf(
            File(paths.rootfs, "root/.pi/device-bridge.json"),
            File(paths.ubuntuAgentDir, "device-bridge.json"),
        )
    }

    override fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan = PtyLauncher.prepareUbuntuDirectPty(
        context = context,
        paths = paths,
        guestCwdOverride = guestCwdOverride,
        command = command,
        allowProroot = allowProroot,
    )

    override fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File?,
    ): ActiveSystemLayout.NativeCommandPlan? = null
}

internal class TermuxSystemLayout(
    override val paths: PiPaths,
) : ActiveSystemLayout {
    val termux: TermuxPaths get() = paths.termux

    override val system: GuestSystem = GuestSystem.Termux

    override val hostHome: File get() = termux.home
    override val hostAgentDir: File get() = termux.agentDir
    override val hostProjectsRoot: File get() = termux.projectsRoot
    override val hostBridgeFile: File get() = termux.bridgeFile
    override val hostEngineDir: File get() = termux.piEngineDir

    override val guestHome: String get() = termux.canonicalHomePath()
    override val guestAgentDir: String get() = termux.canonicalAgentDirPath()
    override val guestProjectsRoot: String get() = termux.canonicalProjectsRootPath()
    override val guestBridgeFile: String get() = termux.canonicalBridgeFilePath()
    override val guestEngineCli: String
        get() = if (File(termux.piEngineDir, "dist/bundle/cli.js").isFile) {
            "${termux.canonicalPiDirPath()}/dist/bundle/cli.js"
        } else {
            "${termux.canonicalPiDirPath()}/dist/cli.js"
        }
    override val guestNode: String get() = termux.canonicalNodePath()
    override val guestPiDir: String get() = termux.canonicalPiDirPath()
    override val guestSdkHostEntry: String get() = termux.canonicalSdkHostEntryPath()
    override val guestNodeCompileCache: String get() = "${termux.canonicalPrefixPath()}/tmp/pi-node-compile-cache"

    override fun hostToGuest(hostFile: File): String =
        TermuxPaths.normalizeAndroidDataPath(hostFile.absolutePath)

    override fun isRuntimeReady(): Boolean =
        TermuxProvisioner.isReady(termux)

    override fun isEngineInstalled(): Boolean =
        File(termux.piEngineDir, "dist/bundle/cli.js").isFile ||
            File(termux.piEngineDir, "dist/cli.js").isFile

    override fun isStampCurrent(revision: String): Boolean =
        TermuxProvisioner.isReady(termux)

    override fun bridgeTokenFiles(): List<File> {
        if (!termux.root.isDirectory && paths.activeSystem != GuestSystem.Termux) return emptyList()
        return listOf(
            termux.bridgeFile,
            File(termux.agentDir, "device-bridge.json"),
        )
    }

    override fun prepareDirectPty(
        context: Context,
        guestCwdOverride: String?,
        command: String,
        allowProroot: Boolean,
    ): PtyLauncher.DirectPtyPlan = PtyLauncher.prepareTermuxDirectPty(
        context = context,
        paths = paths,
        guestCwdOverride = guestCwdOverride,
        command = command,
    )

    override fun nativeCommandPlan(
        guestCommand: String,
        cwd: String,
        extraEnv: Map<String, String>,
        fallbackWorkDir: File?,
    ): ActiveSystemLayout.NativeCommandPlan {
        val argv = TermuxEnvironment.buildShellCommand(termux, guestCommand)
        val workDir = File(cwd).takeIf { it.isDirectory }
            ?: fallbackWorkDir?.apply { mkdirs() }
            ?: termux.home.apply { mkdirs() }
        val builder = TermuxEnvironment.configureProcessBuilder(
            ProcessBuilder(argv),
            paths = termux,
            cwd = workDir,
            extraEnv = extraEnv,
        )
        return ActiveSystemLayout.NativeCommandPlan(argv = argv, builder = builder)
    }
}
