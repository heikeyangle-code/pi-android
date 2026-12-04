package app.pi.runtime

import app.pi.runtime.termux.GuestSystem
import androidx.compose.runtime.Immutable

/**
 * Atomic dual-system switching state machine (pure logic, unit-tested on bare JVM).
 *
 * ## Zero-Bricking Invariant
 *
 * Switching from [committedSystem] (e.g. Ubuntu 24.04) to [pendingSystem] (e.g. Termux)
 * NEVER overwrites the persisted system preference until [commitReady] runs after the target
 * system has finished provisioning and booted cleanly.
 *
 *  - If preparing/booting [pendingSystem] fails, [committedSystem] stays untouched on disk,
 *    [fallbackCandidate] returns [committedSystem] for one-tap recovery, and restarting the app
 *    boots directly back into the previously working system.
 *  - If [committedSystem] itself fails (including first-install Termux on an offline device),
 *    [fallbackCandidate] offers the alternative system so the user is never trapped.
 */
@Immutable
data class DualSystemSwitchState(
    /** Last system committed to `RuntimePreferences` (the safe baseline). */
    val committedSystem: GuestSystem,
    /** Uncommitted target system currently being prepared/booted, or `null` when idle/steady. */
    val pendingSystem: GuestSystem? = null,
    /** Whether the user has completed initial system onboarding. */
    val hasCommittedInitialChoice: Boolean = true,
) {
    /** System currently being booted, retried, or rebuilt. */
    val targetSystem: GuestSystem get() = pendingSystem ?: committedSystem

    /** True while transitioning to an uncommitted system different from [committedSystem]. */
    val isSwitching: Boolean get() = pendingSystem != null && pendingSystem != committedSystem

    /** Begin an uncommitted switch toward [target]. Does NOT alter [committedSystem]. */
    fun beginSwitch(target: GuestSystem): DualSystemSwitchState =
        if (target == committedSystem && hasCommittedInitialChoice) {
            copy(pendingSystem = null)
        } else {
            copy(pendingSystem = target)
        }

    /** Atomically commit [targetSystem] once boot reaches Ready. */
    fun commitReady(): DualSystemSwitchState = copy(
        committedSystem = targetSystem,
        pendingSystem = null,
        hasCommittedInitialChoice = true,
    )

    /**
     * Abandon the failed target and transition to [fallback].
     * If [fallback] equals [committedSystem], clears [pendingSystem] immediately.
     */
    fun fallbackTo(fallback: GuestSystem): DualSystemSwitchState =
        if (fallback == committedSystem && hasCommittedInitialChoice) {
            copy(pendingSystem = null)
        } else {
            copy(pendingSystem = fallback)
        }

    /**
     * Compute the escape-hatch system offered on the failure screen, if any.
     */
    fun fallbackCandidate(
        failedSystem: GuestSystem,
        ubuntuReady: Boolean,
        termuxReady: Boolean,
        termuxSupported: Boolean,
    ): FallbackOption? {
        if (isSwitching && failedSystem == pendingSystem) {
            return FallbackOption(
                system = committedSystem,
                isAlreadyReady = when (committedSystem) {
                    GuestSystem.Ubuntu -> ubuntuReady
                    GuestSystem.Termux -> termuxReady
                },
                isReturnFromSwitch = true,
            )
        }
        return when (failedSystem) {
            GuestSystem.Termux -> FallbackOption(
                system = GuestSystem.Ubuntu,
                isAlreadyReady = ubuntuReady,
                isReturnFromSwitch = false,
            )
            GuestSystem.Ubuntu -> if (termuxReady || termuxSupported) {
                FallbackOption(
                    system = GuestSystem.Termux,
                    isAlreadyReady = termuxReady,
                    isReturnFromSwitch = false,
                )
            } else {
                null
            }
        }
    }

    @Immutable
    data class FallbackOption(
        val system: GuestSystem,
        val isAlreadyReady: Boolean,
        val isReturnFromSwitch: Boolean,
    )
}
