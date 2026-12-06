package app.pi.runtime

import android.content.Context
import android.util.Log
import java.io.File
import java.util.UUID

/**
 * Single decision point for launching Ubuntu 24.04 container processes.
 *
 * ## Zero-Probe, Direct-Launch Design
 *
 * There is NO 60-second pre-launch probe gate and NO 3-strike auto-ban streak:
 *  - [availability] performs an immediate local check (native `.so` presence for Proot/Tawcroot/Proroot,
 *    fast `su` + `chroot` check for Chroot).
 *  - [plan] / [planDirect] return immediately with zero blocking probes, supporting an explicit
 *    `engineOverride` so atomic engine switching can boot-verify a candidate engine BEFORE committing
 *    it to [RuntimePreferences].
 *  - If a non-Proot engine fails to spawn or handshake, the caller cleanly falls back / rolls back
 *    to `Proot` or the previous working engine and surfaces the real error.
 */
class RuntimeSelection(
    val paths: PiPaths,
    private val prefs: RuntimePreferences?,
) {
    /** Persisted Ubuntu container engine preference (default: [RuntimeChoice.DEFAULT_ENGINE]). */
    val selectedEngine: GuestEngine
        get() = prefs?.selectedEngine ?: RuntimeChoice.DEFAULT_ENGINE

    /** Immediate availability status for one Ubuntu container engine (never runs a 60s probe). */
    data class Availability(
        val engine: GuestEngine,
        val available: Boolean,
        val missingComponents: List<String> = emptyList(),
        val detail: String? = null,
    )

    /** One container launch plan: argv, env, reaper handle token, and diagnostic notes. */
    data class Plan(
        val engine: GuestEngine,
        val fallback: EngineFallback,
        val argv: List<String>,
        val environment: Map<String, String>,
        val notes: List<String>,
        val launchToken: String? = null,
        val selectedEngine: GuestEngine = RuntimeChoice.DEFAULT_ENGINE,
    ) {
        val usingProroot: Boolean get() = engine == GuestEngine.Proroot

        /** Non-Proot engine: caller may perform a one-shot retry on Proot if spawn throws. */
        val usingExperimental: Boolean get() = engine != GuestEngine.Proot

        /**
         * Launch handle used by [GuestTreeReaper] to clean up child trees on engines that do not
         * support proot's `--kill-on-exit`.
         */
        fun armHandle(paths: PiPaths): ProrootLaunchHandle? = when (engine) {
            GuestEngine.Proroot -> ProrootLaunchHandle.arm(paths.prorootTmpDir(), launchToken)
            GuestEngine.Tawcroot -> launchToken?.let { ProrootLaunchHandle.armByToken(it) }
            GuestEngine.Chroot -> launchToken?.let { ProrootLaunchHandle.armByToken(it) }
            GuestEngine.Proot -> null
        }

        val summary: String
            get() = RuntimeChoice.describeFallback(fallback, selectedEngine)
    }

    /** Persist [engine] and unmount Chroot bind trees when leaving Chroot. */
    fun setSelectedEngine(engine: GuestEngine) {
        val previous = prefs?.selectedEngine
        prefs?.setSelectedEngine(engine)
        if (previous == GuestEngine.Chroot && engine != GuestEngine.Chroot) {
            runCatching { ChrootCommand.unmountAll(paths) }
        }
        if (engine == GuestEngine.Chroot) {
            ChrootCommand.invalidateRootCache()
        }
    }

    /**
     * Immediate availability check for [engine].
     *
     * Note: for [GuestEngine.Chroot], [forceRefreshRoot] re-checks `su` + `chroot` (~100-300ms on IO).
     */
    fun availability(engine: GuestEngine, forceRefreshRoot: Boolean = false): Availability = when (engine) {
        GuestEngine.Proot -> {
            val missing = buildList {
                if (!paths.prootBinary().isFile) add(paths.prootBinary().name)
                if (!paths.prootLoader().isFile) add(paths.prootLoader().name)
            }
            Availability(
                engine = engine,
                available = missing.isEmpty(),
                missingComponents = missing,
                detail = if (missing.isEmpty()) null else "缺少组件：${missing.joinToString("、")}",
            )
        }
        GuestEngine.Tawcroot -> {
            val missing = paths.missingTawcrootComponents()
            Availability(
                engine = engine,
                available = missing.isEmpty(),
                missingComponents = missing,
                detail = if (missing.isEmpty()) null else "缺少组件：${missing.joinToString("、")}",
            )
        }
        GuestEngine.Proroot -> {
            val missing = paths.missingProrootComponents()
            Availability(
                engine = engine,
                available = missing.isEmpty(),
                missingComponents = missing,
                detail = if (missing.isEmpty()) null else "缺少组件：${missing.joinToString("、")}",
            )
        }
        GuestEngine.Chroot -> {
            val caps = ChrootCommand.detectCapabilities(forceRefresh = forceRefreshRoot)
            Availability(
                engine = engine,
                available = caps.ready,
                missingComponents = if (caps.ready) emptyList() else listOf("su (Root)"),
                detail = caps.detail,
            )
        }
    }

    fun plan(
        guestCommand: String,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        allowProroot: Boolean = true,
        engineOverride: GuestEngine? = null,
    ): Plan = planInternal(
        allowProroot = allowProroot,
        engineOverride = engineOverride,
        extraEnv = extraEnv,
        argvBuilder = { engine, launchExtraEnv ->
            GuestCommandLine.build(
                paths = paths,
                engine = engine,
                guestCommand = guestCommand,
                cwd = cwd,
                storage = storage,
                extraBinds = extraBinds,
                extraEnv = launchExtraEnv,
            )
        },
    )

    /** Direct exec plan without `/bin/bash -c` (used by sdk-host cold launch). */
    fun planDirect(
        guestArgv: List<String>,
        cwd: String,
        storage: File?,
        extraBinds: List<Pair<String, String>> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        allowProroot: Boolean = true,
        engineOverride: GuestEngine? = null,
    ): Plan = planInternal(
        allowProroot = allowProroot,
        engineOverride = engineOverride,
        extraEnv = extraEnv,
        argvBuilder = { engine, launchExtraEnv ->
            GuestCommandLine.buildDirect(
                paths = paths,
                engine = engine,
                guestArgv = guestArgv,
                cwd = cwd,
                storage = storage,
                extraBinds = extraBinds,
                extraEnv = launchExtraEnv,
            )
        },
    )

    private fun planInternal(
        allowProroot: Boolean,
        engineOverride: GuestEngine?,
        extraEnv: Map<String, String>,
        argvBuilder: (GuestEngine, Map<String, String>) -> List<String>,
    ): Plan {
        val requested = when {
            !allowProroot -> GuestEngine.Proot
            engineOverride != null -> engineOverride
            else -> selectedEngine
        }
        val avail = if (requested == GuestEngine.Proot) {
            Availability(GuestEngine.Proot, available = true)
        } else {
            availability(requested, forceRefreshRoot = engineOverride == GuestEngine.Chroot)
        }

        val decision = if (!allowProroot) {
            EngineDecision(GuestEngine.Proot, EngineFallback.InstallPath)
        } else {
            RuntimeChoice.decideFor(selected = requested, available = avail.available)
        }

        if (decision.engine == GuestEngine.Proroot) sweepProrootConfigs()

        val token = if (decision.engine != GuestEngine.Proot) UUID.randomUUID().toString() else null
        val launchExtraEnv = if (token == null) extraEnv else extraEnv + (ProrootLaunchHandle.TOKEN_ENV to token)
        val environment = GuestCommandLine.environment(
            paths = paths,
            engine = decision.engine,
            extra = launchExtraEnv,
        )

        val notes = buildList {
            add("container engine: ${decision.engine.name.lowercase()}")
            if (decision.fallback != EngineFallback.None && decision.fallback != EngineFallback.SelectedProot) {
                add(RuntimeChoice.describeFallback(decision.fallback, requested))
                avail.detail?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }

        return Plan(
            engine = decision.engine,
            fallback = decision.fallback,
            argv = argvBuilder(decision.engine, launchExtraEnv),
            environment = environment,
            notes = notes,
            launchToken = token,
            selectedEngine = requested,
        )
    }

    /** Clean up stale `.proroot-config-*` files left behind by dead proroot processes. */
    fun sweepProrootConfigs(keepPid: Int? = null): ProrootConfigSweep.Plan {
        val directory = paths.prorootTmpDir()
        val files = runCatching { directory.listFiles() }.getOrNull().orEmpty()
        val entries = files
            .filter { it.name.startsWith(ProrootConfigSweep.PREFIX) }
            .map { file ->
                ProrootConfigSweep.Entry(
                    name = file.name,
                    pid = ProrootConfigSweep.pidOf(file.name),
                    modifiedMs = file.lastModified(),
                )
            }
        if (entries.isEmpty()) return ProrootConfigSweep.Plan(emptyList(), 0, 0)

        val alive = entries.mapNotNull { it.pid }
            .filter { pid -> File("/proc/$pid").exists() }
            .toSet()
        val keep = keepPid?.let { setOf(ProrootConfigSweep.name(it)) }.orEmpty()
        val plan = ProrootConfigSweep.plan(entries = entries, alivePids = alive, keepNames = keep)
        plan.delete.forEach { name -> runCatching { File(directory, name).delete() } }
        if (plan.dead > 0) {
            Log.i(TAG, "Cleaned ${plan.dead} stale .proroot-config file(s)")
        }
        return plan
    }

    companion object {
        private const val TAG = "PiRuntimeSelection"

        fun of(context: Context, paths: PiPaths): RuntimeSelection =
            RuntimeSelection(paths, RuntimePreferences.get(context))

        fun of(paths: PiPaths): RuntimeSelection =
            RuntimeSelection(paths, RuntimePreferences.shared())
    }
}
