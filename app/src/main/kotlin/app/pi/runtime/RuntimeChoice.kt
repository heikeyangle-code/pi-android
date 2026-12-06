package app.pi.runtime

/**
 * Ubuntu 24.04 container runtime engines (only applies when [app.pi.runtime.termux.GuestSystem.Ubuntu]
 * is active; Termux executes natively on Android Bionic without a container engine).
 */
enum class GuestEngine {
    /** Built-in ptrace userspace container; universal fallback across all devices/ROMs. */
    Proot,

    /** Optional closed-source fast launcher (`libproroot.so` + seccomp/linker hook). */
    Proroot,

    /** Open-source seccomp `RET_TRAP` in-process container (default for Ubuntu 24.04). */
    Tawcroot,

    /** Native Linux kernel `chroot(2)` via Root (`su`), zero userspace syscall translation. */
    Chroot,
}

/**
 * Why a launch used `Proot` instead of the user's selected Ubuntu container engine.
 *
 * Notice there is NO pre-launch 60-second probe gate and NO 3-strike failure counter:
 * availability is an immediate, honest fact (files present + Root check for Chroot),
 * and launching the real engine is the sole source of truth.
 */
enum class EngineFallback {
    /** The selected engine is used directly. */
    None,

    /** User explicitly chose Proot. */
    SelectedProot,

    /** Install / maintenance path explicitly pinned to Proot. */
    InstallPath,

    /** Required native `.so` binaries for the selected engine are missing from the APK. */
    BinariesMissing,

    /** Chroot selected, but Root (`su`) or `chroot` is currently unavailable. */
    RootUnavailable,
}

/** Pure launch decision for Ubuntu container execution. */
data class EngineDecision(
    val engine: GuestEngine,
    val fallback: EngineFallback,
)

/**
 * Pure container-engine selection rules (no Android imports, unit-tested on bare JVM).
 */
object RuntimeChoice {

    /** Default container runtime for Ubuntu 24.04 (`tawcroot`, falling back to `proot` only if missing). */
    val DEFAULT_ENGINE: GuestEngine = GuestEngine.Tawcroot

    /** Native library files required by [GuestEngine.Tawcroot] in `nativeLibraryDir`. */
    val TAWCROOT_REQUIRED_FILES: List<String> = listOf("libtawcroot.so")

    /** Native library files required by [GuestEngine.Proroot] in `nativeLibraryDir`, in [PiPaths.prorootComponents] order. */
    val REQUIRED_FILES: List<String> = listOf(
        "libproroot.so",
        "libproroot-runtime.so",
        "libproroot-linker.so",
        "libproroot-bridge.so",
        "libproroot-stub-loader.so",
    )

    /**
     * Decide which container engine launches an Ubuntu guest process.
     *
     * @param selected user-selected (or explicitly overridden) container engine
     * @param available whether all prerequisites for [selected] are present (binaries / Root)
     */
    fun decideFor(
        selected: GuestEngine,
        available: Boolean,
    ): EngineDecision = when {
        selected == GuestEngine.Proot -> EngineDecision(GuestEngine.Proot, EngineFallback.SelectedProot)
        !available && selected == GuestEngine.Chroot -> EngineDecision(GuestEngine.Proot, EngineFallback.RootUnavailable)
        !available -> EngineDecision(GuestEngine.Proot, EngineFallback.BinariesMissing)
        else -> EngineDecision(selected, EngineFallback.None)
    }

    /** Short localized label for an engine. */
    fun displayName(engine: GuestEngine): String = when (engine) {
        GuestEngine.Tawcroot -> "TAWCROOT"
        GuestEngine.Proot -> "PRoot"
        GuestEngine.Proroot -> "Proroot"
        GuestEngine.Chroot -> "Chroot (Root)"
    }

    /** Concise diagnostic description of [fallback]. */
    fun describeFallback(fallback: EngineFallback, selected: GuestEngine): String = when (fallback) {
        EngineFallback.None -> selected.name.lowercase()
        EngineFallback.SelectedProot -> "proot"
        EngineFallback.InstallPath -> "proot (install/maintenance path)"
        EngineFallback.BinariesMissing -> "proot (${selected.name.lowercase()} binaries missing)"
        EngineFallback.RootUnavailable -> "proot (Root / chroot unavailable)"
    }
}
