package app.pi.engine

/**
 * Policy for truly **unexpected** mid-session engine exits (e.g., Android LMK killing the guest
 * Node process under memory pressure).
 *
 * Intentional teardowns (dual-system switching, container runtime switching, manual restart,
 * Termux uninstall, notification "Stop", Activity close) are marked `StopCause.Intentional` on
 * [PiEngineSession] and NEVER enter this recovery path.
 */
internal object EngineCrashRecovery {

    /**
     * At most one silent automatic recovery attempt per consecutive unexpected crash.
     * Eliminates repetitive "第 1 次 / 第 2 次自动重启" toast spam while still healing single LMK kills.
     */
    const val MAX_AUTO_RESTARTS: Int = 1

    /** Brief settle pause before respawning so Android finishes reclaiming the killed process tree. */
    const val RESTART_DELAY_MS: Long = 800L

    enum class Decision {
        /** Quietly respawn the active system's engine once. */
        Restart,

        /** Hand control to the user via the failure recovery card (Retry / Switch System). */
        GiveUp,
    }

    fun decide(attempts: Int, exitCode: Int?, stderr: String?): Decision {
        if (attempts >= MAX_AUTO_RESTARTS) return Decision.GiveUp
        if (exitCode == 126 || exitCode == 127) return Decision.GiveUp
        if (isConfigurationFailure(stderr)) return Decision.GiveUp
        return Decision.Restart
    }

    fun isConfigurationFailure(stderr: String?): Boolean {
        if (stderr.isNullOrBlank()) return false
        return CONFIGURATION_FAILURES.any { stderr.contains(it) }
    }

    fun causeLabel(exitCode: Int?, stderr: String?): String = when {
        !stderr.isNullOrBlank() -> "退出码 ${exitCode ?: "未知"}"
        exitCode == null -> "没有退出码（进程被系统结束）"
        else -> "退出码 $exitCode"
    }

    private val CONFIGURATION_FAILURES = listOf(
        "Unknown option",
        "Failed to load extension",
        "@file arguments are not supported",
        "Model not found",
        "Cannot find module",
    )
}
