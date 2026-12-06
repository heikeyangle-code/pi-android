package app.pi.runtime

import android.content.Context
import app.pi.PiApplication
import app.pi.runtime.termux.GuestSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide persisted & reactive runtime preferences:
 *  - [selectedSystem] / [selectedSystemFlow]: Ubuntu 24.04 container vs native Termux Second System
 *  - [selectedEngine] / [selectedEngineFlow]: Ubuntu container engine (Tawcroot / Proot / Proroot / Chroot)
 *
 * Stored in `SharedPreferences` (app-only state outside Pi's `settings.json`, because it decides
 * how to launch the guest before Pi exists). Exposing [StateFlow]s ensures every Compose screen
 * (`RuntimeEngineScreen`, `ProjectScreen`, `PiSettingsStack`, `PiRoot`) stays instantaneously in sync
 * after an atomic switch with zero stale reads.
 */
class RuntimePreferences private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _selectedSystem = MutableStateFlow(readSystem())
    val selectedSystemFlow: StateFlow<GuestSystem> = _selectedSystem.asStateFlow()

    private val _selectedEngine = MutableStateFlow(readEngine())
    val selectedEngineFlow: StateFlow<GuestEngine> = _selectedEngine.asStateFlow()

    /** Active top-level system environment: Ubuntu 24.04 container or built-in Termux native. */
    val selectedSystem: GuestSystem
        get() = _selectedSystem.value

    /** User-selected Ubuntu container runtime (default: [RuntimeChoice.DEFAULT_ENGINE]). */
    val selectedEngine: GuestEngine
        get() = _selectedEngine.value

    /** Whether the user has completed initial dual-system selection (or explicitly switched). */
    val hasChosenSystem: Boolean
        get() = prefs.getBoolean(KEY_SYSTEM_CHOSEN, false) || prefs.contains(KEY_SYSTEM)

    fun setSelectedSystem(system: GuestSystem) {
        prefs.edit()
            .putString(KEY_SYSTEM, system.name)
            .putBoolean(KEY_SYSTEM_CHOSEN, true)
            .apply()
        _selectedSystem.value = system
    }

    fun markSystemChosen() {
        prefs.edit().putBoolean(KEY_SYSTEM_CHOSEN, true).apply()
    }

    fun setSelectedEngine(engine: GuestEngine) {
        prefs.edit()
            .putString(KEY_ENGINE, engine.name)
            .apply()
        _selectedEngine.value = engine
    }

    private fun readSystem(): GuestSystem =
        GuestSystem.fromStoredName(prefs.getString(KEY_SYSTEM, null)) ?: GuestSystem.Ubuntu

    private fun readEngine(): GuestEngine {
        val stored = prefs.getString(KEY_ENGINE, null)
            ?.let { name -> GuestEngine.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
        return stored ?: RuntimeChoice.DEFAULT_ENGINE
    }

    companion object {
        const val PREFS_NAME = "pi-runtime-choice"
        const val KEY_ENGINE = "runtime.engine"
        const val KEY_SYSTEM = "runtime.system"
        const val KEY_SYSTEM_CHOSEN = "runtime.systemChosen"

        @Volatile
        private var instance: RuntimePreferences? = null

        fun get(context: Context): RuntimePreferences {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: RuntimePreferences(context).also { instance = it }
            }
        }

        /** Process-wide instance, or null before `Application.onCreate` runs. */
        fun shared(): RuntimePreferences? = runCatching { get(PiApplication.context) }.getOrNull()
    }
}
