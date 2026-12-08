package app.pi.domain

import android.app.Application
import android.content.res.Configuration
import app.pi.settings.PiSettingsFileStore
import app.pi.ui.settings.PiSettingsStore
import app.pi.ui.ExtensionArgsStore
import app.pi.ui.ExtensionArgsStoreDecorator
import app.pi.ui.theme.PiResolvedTheme
import app.pi.ui.theme.PiThemeEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Domain repository owning workspace-scoped `PiSettingsStore` caching,
 * app-only `ExtensionArgsStore` decoration, and resolved theme state flows.
 */
class SettingsRepository(private val app: Application) {

    @Volatile
    private var settingsStoreCache: PiSettingsStore? = null

    private val extensionArgsStore: ExtensionArgsStore by lazy { ExtensionArgsStore(app) }

    internal val _theme = MutableStateFlow(
        PiResolvedTheme.fallback(systemDark = systemDarkAtStartup(app)),
    )
    val theme: StateFlow<PiResolvedTheme> = _theme.asStateFlow()

    internal val _themeEntries = MutableStateFlow<List<PiThemeEntry>>(emptyList())
    val themeEntries: StateFlow<List<PiThemeEntry>> = _themeEntries.asStateFlow()

    private val _storeVersion = MutableStateFlow(0)
    val storeVersion: StateFlow<Int> = _storeVersion.asStateFlow()

    fun settingsStore(agentDir: File, workspace: File): PiSettingsStore =
        settingsStoreCache ?: PiSettingsFileStore.forWorkspace(
            agentDir = agentDir,
            workspace = workspace,
        ).also { settingsStoreCache = it }

    fun settingsStoreForUi(agentDir: File, workspace: File): PiSettingsStore =
        ExtensionArgsStoreDecorator(settingsStore(agentDir, workspace), extensionArgsStore)

    fun extensionArgsStore(): ExtensionArgsStore = extensionArgsStore

    fun invalidateCache() {
        settingsStoreCache = null
        _storeVersion.value = _storeVersion.value + 1
    }

    private companion object {
        fun systemDarkAtStartup(app: Application): Boolean =
            (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
    }
}
